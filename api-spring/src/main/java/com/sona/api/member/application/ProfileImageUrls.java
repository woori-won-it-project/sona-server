package com.sona.api.member.application;

import com.sona.api.document.application.DocumentStorage;
import java.time.Duration;
import java.util.Optional;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 회원 프로필 이미지 키(문서 저장소 접두사 아래 상대 경로)를 presigned GET URL 로 바꾼다.
 * 문서 저장소(S3)가 없거나(mock·test, 버킷 미설정) 키가 없거나 서명에 실패하면 빈 값 = 화면 기본 이미지.
 */
@Slf4j
@Component
public class ProfileImageUrls {

    static final Duration TTL = Duration.ofHours(1);

    private final ObjectProvider<DocumentStorage> storages;
    private final String keyPrefix;

    ProfileImageUrls(ObjectProvider<DocumentStorage> storages, @Value("${SONA_DOCUMENT_S3_PREFIX:}") String keyPrefix) {
        this.storages = storages;
        this.keyPrefix = keyPrefix;
    }

    public Optional<String> find(String profileImageKey) {
        if (!isRelativeKey(profileImageKey)) {
            return Optional.empty();
        }
        DocumentStorage storage = storages.getIfAvailable();
        if (storage == null) {
            return Optional.empty();
        }
        try {
            return storage.presignGet(keyPrefix + profileImageKey, TTL).map(Object::toString);
        } catch (DocumentStorage.StorageException | RuntimeException failure) {
            log.warn("프로필 이미지 URL 서명 실패 key={}", profileImageKey, failure);
            return Optional.empty();
        }
    }

    private static boolean isRelativeKey(String key) {
        return key != null && !key.isBlank() && !key.startsWith("/") && !key.contains("..") && !key.contains("\\");
    }
}
