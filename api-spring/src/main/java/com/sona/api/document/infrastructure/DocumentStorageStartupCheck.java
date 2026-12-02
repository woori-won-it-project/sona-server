package com.sona.api.document.infrastructure;

import com.sona.api.document.application.DocumentStorage;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.annotation.Profile;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * 문서 저장소(S3) 설정이 없어도 앱은 뜬다 (이슈 #82). 그럴 때 시작 로그에 경고를 한 번만 남긴다.
 * 업로드·분석·실험처럼 저장소가 필요한 요청은 각자 STORAGE_UNAVAILABLE(503)로 거절한다.
 */
@Slf4j
@Component
@Profile("!mock & !test")
class DocumentStorageStartupCheck {

    static final String WARNING =
            "문서 저장소 비활성: SONA_DOCUMENT_S3_BUCKET 이 비어 있어 업로드·분석·실험 등 문서가 필요한 요청은" + " STORAGE_UNAVAILABLE(503)로 거절합니다.";

    private final ObjectProvider<DocumentStorage> storages;

    DocumentStorageStartupCheck(ObjectProvider<DocumentStorage> storages) {
        this.storages = storages;
    }

    @EventListener(ApplicationReadyEvent.class)
    void warnIfDisabled() {
        if (!isEnabled()) {
            log.warn(WARNING);
        }
    }

    boolean isEnabled() {
        return storages.getIfAvailable() != null;
    }
}
