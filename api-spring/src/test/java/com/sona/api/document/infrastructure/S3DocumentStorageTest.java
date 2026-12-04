package com.sona.api.document.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.sona.api.document.application.DocumentStorage.FailureReason;
import com.sona.api.document.application.DocumentStorage.StorageException;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.awscore.exception.AwsErrorDetails;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.http.AbortableInputStream;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.PutObjectResponse;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

class S3DocumentStorageTest {

    private static final String BUCKET = "configured-test-bucket";
    private static final String PREFIX = "isolated/";
    private static final String KEY = PREFIX + "review-documents/request/terms.pdf";
    private final S3Client client = mock(S3Client.class);
    private final S3DocumentStorage storage = new S3DocumentStorage(client, BUCKET, PREFIX);

    @Test
    void appliesTheProvidedTimeoutToTheHeadRequest() throws IOException {
        var timeout = Duration.ofMillis(450);
        when(client.headObject(any(HeadObjectRequest.class)))
                .thenReturn(HeadObjectResponse.builder().contentLength(12L).build());

        assertThat(storage.head(KEY, timeout).orElseThrow().contentLength()).isEqualTo(12);

        var request = ArgumentCaptor.forClass(HeadObjectRequest.class);
        verify(client).headObject(request.capture());
        var configuration = request.getValue().overrideConfiguration().orElseThrow();
        assertThat(configuration.apiCallTimeout()).contains(timeout);
        assertThat(configuration.apiCallAttemptTimeout()).contains(timeout);
    }

    @Test
    void 조건부_Put은_정확한_길이와_표식을_보내고_재개방한_스트림을_닫는다() throws IOException {
        var first = mock(InputStream.class);
        var trackedLast = spy(new ByteArrayInputStream(new byte[] {1, 2}));
        var sources = List.of(first, trackedLast).iterator();
        when(client.putObject(any(PutObjectRequest.class), any(RequestBody.class)))
                .thenAnswer(invocation -> {
                    PutObjectRequest request = invocation.getArgument(0);
                    RequestBody body = invocation.getArgument(1);
                    assertThat(request.bucket()).isEqualTo(BUCKET);
                    assertThat(request.key()).isEqualTo(KEY);
                    assertThat(request.metadata()).containsEntry("upload-marker", "attempt-id");
                    assertThat(request.ifNoneMatch()).isEqualTo("*");
                    assertThat(request.contentType()).isEqualTo("application/pdf");
                    assertThat(request.contentLength()).isEqualTo(2L);
                    assertThat(body.contentStreamProvider().newStream()).isSameAs(first);
                    assertThat(body.contentStreamProvider().newStream().readAllBytes())
                            .containsExactly(new byte[] {1, 2});
                    verify(first).close();
                    return PutObjectResponse.builder().build();
                });

        storage.put(KEY, 2L, "attempt-id", sources::next);

        verify(trackedLast).close();
    }

    @ParameterizedTest
    @CsvSource({"412, ALREADY_EXISTS", "403, ACCESS_DENIED", "409, FAILED", "503, OUTCOME_UNKNOWN"})
    void Put_실패_결과를_구분한다(int status, FailureReason reason) {
        when(client.putObject(any(PutObjectRequest.class), any(RequestBody.class)))
                .thenThrow(error(status, null));

        assertThatThrownBy(() -> storage.put(KEY, 0, "marker", InputStream::nullInputStream))
                .isInstanceOfSatisfying(
                        StorageException.class,
                        failure -> assertThat(failure.reason()).isEqualTo(reason));
    }

    @Test
    void Head는_바이트_길이와_소유_표식을_그대로_반환하며_길이_누락을_거절한다() throws IOException {
        when(client.headObject(any(HeadObjectRequest.class)))
                .thenReturn(
                        HeadObjectResponse.builder()
                                .contentLength(0L)
                                .metadata(Map.of("upload-marker", "m"))
                                .build(),
                        HeadObjectResponse.builder().contentLength(1L << 32).build(),
                        HeadObjectResponse.builder().build());

        var empty = storage.head(KEY).orElseThrow();
        assertThat(empty.contentLength()).isZero();
        assertThat(empty.uploadMarker()).contains("m");
        var older = storage.head(KEY).orElseThrow();
        assertThat(older.contentLength()).isEqualTo(1L << 32);
        assertThat(older.uploadMarker()).isEmpty();
        assertThatThrownBy(() -> storage.head(KEY)).isInstanceOf(StorageException.class);
    }

    @Test
    void Head에서_403과_잘못된_버킷은_객체_부재와_구분한다() throws IOException {
        when(client.headObject(any(HeadObjectRequest.class)))
                .thenThrow(error(404, null), error(404, "Not Found"), error(403, null), error(404, "NoSuchBucket"));

        assertThat(storage.head(KEY)).isEmpty();
        assertThat(storage.head(KEY)).isEmpty();
        assertThatThrownBy(() -> storage.head(KEY))
                .isInstanceOfSatisfying(
                        StorageException.class,
                        failure -> assertThat(failure.reason()).isEqualTo(FailureReason.ACCESS_DENIED));
        assertThatThrownBy(() -> storage.head(KEY))
                .isInstanceOfSatisfying(
                        StorageException.class,
                        failure -> assertThat(failure.reason()).isEqualTo(FailureReason.FAILED));
    }

    @Test
    void Get은_호출자가_닫는_원본_스트림과_확인된_부재를_반환한다() throws IOException {
        var body = mock(InputStream.class);
        var response =
                new ResponseInputStream<>(GetObjectResponse.builder().build(), AbortableInputStream.create(body));
        when(client.getObject(any(GetObjectRequest.class))).thenReturn(response).thenThrow(missingKey());

        try (InputStream returned = storage.get(KEY).orElseThrow()) {
            assertThat(returned).isSameAs(response);
            verifyNoInteractions(body);
        }
        verify(body).close();
        assertThat(storage.get(KEY)).isEmpty();
    }

    @Test
    void Delete는_부재를_허용하되_응답_유실이나_버킷_부재는_보고한다() throws IOException {
        when(client.deleteObject(any(DeleteObjectRequest.class)))
                .thenThrow(missingKey(), SdkClientException.create("timeout"), error(404, "NoSuchBucket"));

        storage.delete(KEY);
        assertThatThrownBy(() -> storage.delete(KEY))
                .isInstanceOfSatisfying(
                        StorageException.class,
                        failure -> assertThat(failure.reason()).isEqualTo(FailureReason.OUTCOME_UNKNOWN));
        assertThatThrownBy(() -> storage.delete(KEY))
                .isInstanceOfSatisfying(
                        StorageException.class,
                        failure -> assertThat(failure.reason()).isEqualTo(FailureReason.FAILED));
    }

    @Test
    void 선택한_접두사_밖의_객체는_요청_전에_거절한다() {
        assertThatThrownBy(() -> storage.delete("other/review-documents/request/terms.pdf"))
                .isInstanceOf(StorageException.class);
        verifyNoInteractions(client);
    }

    private S3Exception error(int status, String code) {
        var details = AwsErrorDetails.builder().errorCode(code).build();
        return (S3Exception) S3Exception.builder()
                .statusCode(status)
                .awsErrorDetails(details)
                .build();
    }

    private NoSuchKeyException missingKey() {
        return (NoSuchKeyException) NoSuchKeyException.builder().statusCode(404).build();
    }

    @Test
    void presignsAOneHourGetUrlForAManagedKeyWithoutCallingS3() throws IOException {
        try (var presigner = S3Presigner.builder()
                .region(Region.AP_NORTHEAST_2)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("AKIDTEST", "test")))
                .build()) {
            var withPresigner = new S3DocumentStorage(client, presigner, BUCKET, PREFIX);

            var url = withPresigner
                    .presignGet(PREFIX + "profiles/profile-01.png", Duration.ofHours(1))
                    .orElseThrow()
                    .toString();

            assertThat(url)
                    .startsWith(
                            "https://" + BUCKET + ".s3.ap-northeast-2.amazonaws.com/isolated/profiles/profile-01.png?");
            assertThat(url).contains("X-Amz-Expires=3600").contains("X-Amz-Signature=");
            verifyNoInteractions(client);
            assertThatThrownBy(() -> withPresigner.presignGet("other/profiles/profile-01.png", Duration.ofHours(1)))
                    .isInstanceOf(StorageException.class);
        }
    }

    @Test
    void returnsNoUrlWithoutAPresigner() throws IOException {
        assertThat(storage.presignGet(PREFIX + "profiles/profile-01.png", Duration.ofHours(1)))
                .isEmpty();
    }
}
