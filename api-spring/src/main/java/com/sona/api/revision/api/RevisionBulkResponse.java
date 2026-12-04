package com.sona.api.revision.api;

import com.sona.api.global.error.ErrorCode;
import com.sona.api.revision.domain.RevisionJobState;
import java.util.List;
import java.util.UUID;

public record RevisionBulkResponse(List<Item> items) {
    public record Item(Long questionId, Outcome outcome, UUID jobId, RevisionJobState status, ErrorCode errorCode) {}

    public enum Outcome {
        ACCEPTED,
        ALREADY_SUGGESTED,
        ALREADY_RUNNING,
        NO_SOURCE,
        RETRY_REQUIRED,
        STALE_RETRY,
        ALREADY_PROCESSED,
        ERROR
    }
}
