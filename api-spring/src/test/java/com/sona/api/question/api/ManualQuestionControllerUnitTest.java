package com.sona.api.question.api;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.node.IntNode;
import com.fasterxml.jackson.databind.node.TextNode;
import com.sona.api.global.error.*;
import com.sona.api.question.application.*;
import com.sona.api.question.domain.Question;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

class ManualQuestionControllerUnitTest {
    private final ManualQuestionService questions = mock(ManualQuestionService.class);
    private final ManualQuestionJobService jobs = mock(ManualQuestionJobService.class);
    private final QuestionQueryService query = mock(QuestionQueryService.class);
    private final ManualQuestionController controller = new ManualQuestionController(questions, jobs, query);
    private final UUID id = UUID.randomUUID();
    private final ManualQuestionController.Input input =
            new ManualQuestionController.Input(TextNode.valueOf("  How many days?  "));

    @Test
    void asyncCreateAndEditUseCorrectTargetsAndReturnJobLocation() {
        var pending = new ManualQuestionJobService.Status(id, "PENDING", null, null, null);
        when(jobs.submit(7L, 12L, null, "How many days?")).thenReturn(pending);
        when(jobs.submit(7L, null, 23L, "How many days?")).thenReturn(pending);

        for (var response :
                java.util.List.of(controller.createAsync(7L, 12L, input), controller.updateAsync(7L, 23L, input))) {
            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
            assertThat(response.getHeaders().getLocation()).hasToString("/api/v1/questions/jobs/" + id);
            assertThat(response.getHeaders().getFirst("Preference-Applied")).isEqualTo("respond-async");
            assertThat(response.getBody().data())
                    .isEqualTo(new ManualQuestionController.JobResponse(id, "PENDING", null, null));
        }
    }

    @Test
    void statusAndBusinessErrorPreserveFailureDetailsAndUseContextualMessage() {
        var details = Map.<String, Object>of("reason", "QUESTION_TOO_LONG");
        when(jobs.status(7L, id))
                .thenReturn(new ManualQuestionJobService.Status(
                        id, "FAILED", null, ErrorCode.QUESTION_VALIDATION_FAILED, details));
        var failed = controller.job(7L, id).data();
        var error = controller.businessError(new BusinessException(ErrorCode.QUESTION_VALIDATION_FAILED, details));

        assertThat(failed.status()).isEqualTo("FAILED");
        assertThat(failed.failure()).isEqualTo(error.getBody());
        assertThat(error.getStatusCode()).isEqualTo(ErrorCode.QUESTION_VALIDATION_FAILED.getStatus());
        assertThat(failed.failure().message()).contains("150");
        assertThat(failed.failure().details()).isEqualTo(details);
        assertThat(controller.invalidQuestionStatus().code()).isEqualTo("INVALID_QUESTION_STATUS");
    }

    @Test
    void synchronousOperationsTrimInputAndRejectNonTextBeforeCallingService() {
        var saved = mock(Question.class);
        when(saved.getId()).thenReturn(23L);
        when(questions.create(7L, 12L, "How many days?")).thenReturn(saved);
        when(questions.update(7L, 23L, "How many days?")).thenReturn(saved);

        assertThat(controller.create(7L, 12L, input).data().questionId()).isEqualTo(23L);
        controller.update(7L, 23L, input);
        verify(query).item(7L, saved);
        assertThat(controller.delete(7L, 23L)).isNotNull();
        verify(questions).delete(7L, 23L);

        for (var bad : java.util.List.of(
                new ManualQuestionController.Input(null),
                new ManualQuestionController.Input(IntNode.valueOf(12)),
                new ManualQuestionController.Input(TextNode.valueOf("  ")))) {
            assertThatThrownBy(() -> controller.createAsync(7L, 12L, bad))
                    .isInstanceOfSatisfying(
                            BusinessException.class,
                            e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.INVALID_INPUT));
        }
        verifyNoInteractions(jobs);
    }
}
