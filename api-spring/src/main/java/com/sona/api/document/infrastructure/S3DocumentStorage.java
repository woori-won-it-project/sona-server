package com.sona.api.document.infrastructure;

import com.sona.api.document.application.DocumentStorage;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.http.ContentStreamProvider;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

class S3DocumentStorage implements DocumentStorage {

    private static final String UPLOAD_MARKER = "upload-marker";
    private static final String PDF = "application/pdf";

    private final S3Client client;
    private final S3Presigner presigner;
    private final String bucket;
    private final String prefix;

    S3DocumentStorage(S3Client client, String bucket, String prefix) {
        this(client, null, bucket, prefix);
    }

    /** presigner 는 client 와 같은 리전·자격증명으로 만든다. null 이면 서명 URL 을 만들지 않는다. */
    S3DocumentStorage(S3Client client, S3Presigner presigner, String bucket, String prefix) {
        if (bucket.isBlank() || prefix.isBlank() || prefix.startsWith("/") || !prefix.endsWith("/")) {
            throw new IllegalArgumentException("문서 S3 버킷과 슬래시로 끝나는 상대 접두사를 지정해야 합니다.");
        }
        this.client = client;
        this.presigner = presigner;
        this.bucket = bucket;
        this.prefix = prefix;
    }

    @Override
    public void put(String key, long contentLength, String uploadMarker, UploadSource source) throws StorageException {
        requireManagedKey(key);
        var request = PutObjectRequest.builder()
                .bucket(bucket)
                .key(key)
                .contentType(PDF)
                .contentLength(contentLength)
                .ifNoneMatch("*")
                .metadata(Map.of(UPLOAD_MARKER, uploadMarker))
                .build();
        try (var streams = new UploadStreams(source)) {
            client.putObject(request, RequestBody.fromContentProvider(streams, contentLength, PDF));
        } catch (S3Exception failure) {
            if (failure.statusCode() == 412) {
                throw new StorageException(FailureReason.ALREADY_EXISTS, failure);
            }
            throw mapServiceError(failure, true);
        } catch (SdkClientException | IOException | UncheckedIOException failure) {
            throw new StorageException(FailureReason.OUTCOME_UNKNOWN, failure);
        }
    }

    @Override
    public Optional<InputStream> get(String key) throws StorageException {
        requireManagedKey(key);
        try {
            return Optional.of(client.getObject(
                    GetObjectRequest.builder().bucket(bucket).key(key).build()));
        } catch (S3Exception failure) {
            if (isMissingKey(failure)) {
                return Optional.empty();
            }
            throw mapServiceError(failure, false);
        } catch (SdkClientException failure) {
            throw new StorageException(FailureReason.FAILED, failure);
        }
    }

    @Override
    public Optional<Metadata> head(String key) throws StorageException {
        return head(key, null);
    }

    @Override
    public Optional<Metadata> head(String key, Duration timeout) throws StorageException {
        requireManagedKey(key);
        var request = HeadObjectRequest.builder().bucket(bucket).key(key);
        if (timeout != null) {
            request.overrideConfiguration(
                    config -> config.apiCallTimeout(timeout).apiCallAttemptTimeout(timeout));
        }
        try {
            var response = client.headObject(request.build());
            Long length = response.contentLength();
            if (length == null || length < 0) {
                throw new StorageException(FailureReason.FAILED, null);
            }
            return Optional.of(
                    new Metadata(length, Optional.ofNullable(response.metadata().get(UPLOAD_MARKER))));
        } catch (S3Exception failure) {
            String code = errorCode(failure);
            if (isMissingKey(failure)
                    || (failure.statusCode() == 404
                            && (code == null
                                    || code.isBlank()
                                    || code.equals("NotFound")
                                    || code.equals("Not Found")))) {
                return Optional.empty();
            }
            throw mapServiceError(failure, false);
        } catch (SdkClientException failure) {
            throw new StorageException(FailureReason.FAILED, failure);
        }
    }

    @Override
    public void delete(String key) throws StorageException {
        requireManagedKey(key);
        try {
            client.deleteObject(
                    DeleteObjectRequest.builder().bucket(bucket).key(key).build());
        } catch (S3Exception failure) {
            if (!isMissingKey(failure)) {
                throw mapServiceError(failure, true);
            }
        } catch (SdkClientException failure) {
            throw new StorageException(FailureReason.OUTCOME_UNKNOWN, failure);
        }
    }

    @Override
    public Optional<URI> presignGet(String key, Duration validFor) throws StorageException {
        requireManagedKey(key);
        if (presigner == null) {
            return Optional.empty();
        }
        try {
            var presigned = presigner.presignGetObject(request -> request.signatureDuration(validFor)
                    .getObjectRequest(get -> get.bucket(bucket).key(key)));
            return Optional.of(presigned.url().toURI());
        } catch (SdkClientException | URISyntaxException failure) {
            throw new StorageException(FailureReason.FAILED, failure);
        }
    }

    private void requireManagedKey(String key) throws StorageException {
        if (key == null || !key.startsWith(prefix) || key.length() == prefix.length()) {
            throw new StorageException(FailureReason.FAILED, null);
        }
    }

    private boolean isMissingKey(S3Exception failure) {
        return failure.statusCode() == 404
                && (failure instanceof NoSuchKeyException || "NoSuchKey".equals(errorCode(failure)));
    }

    private String errorCode(S3Exception failure) {
        var details = failure.awsErrorDetails();
        return details == null ? null : details.errorCode();
    }

    private StorageException mapServiceError(S3Exception failure, boolean mutation) {
        int code = failure.statusCode();
        if (code == 403) {
            return new StorageException(FailureReason.ACCESS_DENIED, failure);
        }
        if (mutation && (code == 408 || code >= 500)) {
            return new StorageException(FailureReason.OUTCOME_UNKNOWN, failure);
        }
        return new StorageException(FailureReason.FAILED, failure);
    }

    private static final class UploadStreams implements ContentStreamProvider, AutoCloseable {
        private final UploadSource source;
        private InputStream current;

        private UploadStreams(UploadSource source) {
            this.source = source;
        }

        @Override
        public InputStream newStream() {
            try {
                close();
                current = source.open();
                return current;
            } catch (IOException failure) {
                throw new UncheckedIOException(failure);
            }
        }

        @Override
        public void close() throws IOException {
            if (current != null) {
                InputStream opened = current;
                current = null;
                opened.close();
            }
        }
    }
}
