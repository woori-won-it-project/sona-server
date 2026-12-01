package com.sona.api.dispute.search;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sona.api.global.error.BusinessException;
import com.sona.api.global.error.ErrorCode;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.dao.DataAccessResourceFailureException;

class DisputeSearchServiceTest {
    @Test
    void passesTheExactQueryAndDoesNotAlterEvidence() {
        var seen = new AtomicReference<String>();
        var fixture = new DisputeHit(
                23L,
                "S20",
                DocKind.STANDARD,
                "제목",
                "https://example.invalid/",
                0.9,
                12L,
                "근거 원문\n두 번째 행",
                "요지",
                null,
                null,
                null,
                null);
        DisputeSearchService service = new DefaultDisputeSearchService(query -> {
            seen.set(query);
            return List.of(fixture);
        });
        assertThat(service.search("  보험 지급 조건  ")).containsExactly(fixture);
        assertThat(seen.get()).isEqualTo("  보험 지급 조건  ");
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" ", "\t\r\n", "\u00a0"})
    void rejectsMissingQueryBeforeCallingAnyBackend(String query) {
        DisputeSearchService service = new DefaultDisputeSearchService(ignored -> {
            throw new AssertionError("Invalid input reached a backend");
        });
        assertThatThrownBy(() -> service.search(query))
                .isInstanceOfSatisfying(
                        BusinessException.class,
                        failure -> assertThat(failure.getErrorCode()).isEqualTo(ErrorCode.INVALID_INPUT));
    }

    @Test
    void mapsDatabaseErrorsWithoutReturningEmptyResultsOrLeakingSqlDetails() {
        DisputeSearchService service = new DefaultDisputeSearchService(query -> {
            throw new DataAccessResourceFailureException("private DB details");
        });
        assertThatThrownBy(() -> service.search("query")).isInstanceOfSatisfying(BusinessException.class, failure -> {
            assertThat(failure.getErrorCode()).isEqualTo(ErrorCode.INTERNAL_ERROR);
            assertThat(failure).hasMessageNotContaining("private DB details");
        });
    }

    @Test
    void mockProfileHasSearchWithoutJdbcOrAnHttpBuilder() {
        new ApplicationContextRunner()
                .withUserConfiguration(DisputeSearchConfiguration.class)
                .withPropertyValues(
                        "spring.profiles.active=mock",
                        "sona.dispute-search.base-candidate-chunks=50",
                        "sona.dispute-search.decision-candidate-chunks=50",
                        "sona.dispute-search.vector-weight=0.7",
                        "sona.dispute-search.keyword-weight=0.3",
                        "sona.dispute-search.base-limit=14",
                        "sona.dispute-search.decision-limit=6")
                .run(context -> {
                    assertThat(context).hasSingleBean(DisputeSearchService.class);
                    assertThat(context.getBean(DisputeSearchService.class).search("보험"))
                            .hasSize(1);
                });
    }
}
