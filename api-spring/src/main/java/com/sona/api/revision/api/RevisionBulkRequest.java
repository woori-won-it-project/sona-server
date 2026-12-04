package com.sona.api.revision.api;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import java.util.List;
import java.util.UUID;

public record RevisionBulkRequest(@NotEmpty List<@NotNull @Valid Item> items) {
    public record Item(@NotNull @Positive Long questionId, UUID failedJobId) {}
}
