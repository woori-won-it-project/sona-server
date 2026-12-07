package com.sona.api.question.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.sona.api.document.domain.Document;
import com.sona.api.document.domain.DocumentRepository;
import com.sona.api.document.domain.DocumentType;
import com.sona.api.experiment.domain.ExperimentRepository;
import com.sona.api.experiment.domain.ExperimentStatus;
import com.sona.api.global.error.BusinessException;
import com.sona.api.global.error.ErrorCode;
import com.sona.api.question.application.ManualQuestionOptionGenerator.GeneratedOption;
import com.sona.api.question.application.ManualQuestionOptionGenerator.GeneratedQuestion;
import com.sona.api.question.domain.Answer;
import com.sona.api.question.domain.Question;
import com.sona.api.question.domain.QuestionEvidence;
import com.sona.api.question.domain.QuestionEvidenceRepository;
import com.sona.api.question.domain.QuestionOption;
import com.sona.api.question.domain.QuestionOptionRepository;
import com.sona.api.question.domain.QuestionRepository;
import com.sona.api.question.domain.QuestionSourceType;
import com.sona.api.question.domain.QuestionStatus;
import com.sona.api.review.application.ReviewFinder;
import com.sona.api.review.domain.Review;
import com.sona.api.review.domain.ReviewStep;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;

class ManualQuestionServiceTest {
    private static final String OLD_TEXT = "Does coverage apply overseas?";
    private static final String NEW_TEXT = "When does the waiting period end?";
    private static final String REVIEW_LOCK = "select id from reviews where id = ? and member_id = ? for update";
    private static final String QUESTION_LOCK = "select id from questions where id = ? and review_id = ? for update";
    private static final String TOUCH = "update reviews set updated_at = ? where id = ?";
    private final QuestionRepository questions = mock(QuestionRepository.class);
    private final QuestionEvidenceRepository evidence = mock(QuestionEvidenceRepository.class);
    private final QuestionOptionRepository options = mock(QuestionOptionRepository.class);
    private final ReviewFinder reviews = mock(ReviewFinder.class);
    private final ExperimentRepository experiments = mock(ExperimentRepository.class);
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final DocumentRepository documents = mock(DocumentRepository.class);
    private final ManualQuestionValidator validator = mock(ManualQuestionValidator.class);
    private final ManualQuestionOptionGenerator generator = mock(ManualQuestionOptionGenerator.class);
    private final ManualQuestionService service = new ManualQuestionService(
            questions,
            evidence,
            reviews,
            experiments,
            jdbc,
            documents,
            options,
            validator,
            generator,
            mock(PlatformTransactionManager.class));

    @Test
    void createsDraftWithGeneratedOptionsAndEvidence() {
        editableReview();
        terms();
        generatedOptions();
        when(questions.save(any(Question.class))).thenAnswer(call -> {
            var question = call.<Question>getArgument(0);
            ReflectionTestUtils.setField(question, "id", 30L);
            return question;
        });

        var result = service.create(7L, 3L, NEW_TEXT);

        assertThat(result.getStatus()).isEqualTo(QuestionStatus.DRAFT);
        assertThat(result.getSourceType()).isEqualTo(QuestionSourceType.MANUAL);
        assertThat(result.getQuestionText()).isEqualTo(NEW_TEXT);
        assertThat(result.getReferenceAnswer()).isNull();
        assertThat(result.getKeyPhrases()).isEqualTo("90 days");
        var captured = ArgumentCaptor.forClass(QuestionOption.class);
        verify(options, times(3)).save(captured.capture());
        assertThat(captured.getAllValues())
                .filteredOn(QuestionOption::isCorrect)
                .extracting(QuestionOption::getOptionText)
                .containsExactly("After 90 days");
        var quote = ArgumentCaptor.forClass(QuestionEvidence.class);
        verify(evidence).save(quote.capture());
        assertThat(quote.getValue().getSourcePage()).isEqualTo(8);
        assertThat(quote.getValue().getEvidenceText()).endsWith("Coverage begins after 90 days.");
        verify(jdbc).update(eq(TOUCH), any(LocalDateTime.class), eq(3L));
    }

    @Test
    void editingSelectedQuestionRetainsSelectionAndReplacesAnswerEvidence() {
        var question = existingQuestion();
        question.select();
        ReflectionTestUtils.setField(question, "referenceAnswer", Answer.YES);
        ReflectionTestUtils.setField(question, "referenceAnswerReason", "Old explanation");
        terms();
        generatedOptions();
        var oldQuote = QuestionEvidence.builder()
                .question(question)
                .evidenceText("Old quote")
                .build();
        when(evidence.findByQuestionIdIn(List.of(30L))).thenReturn(List.of(oldQuote));

        var result = service.update(7L, 30L, NEW_TEXT);

        assertThat(result).isSameAs(question);
        assertThat(result.getQuestionText()).isEqualTo(NEW_TEXT);
        assertThat(result.getStatus()).isEqualTo(QuestionStatus.SELECTED);
        assertThat(result.getReferenceAnswer()).isNull();
        assertThat(result.getReferenceAnswerReason()).isNull();
        verify(evidence).deleteAll(List.of(oldQuote));
        verify(options).deleteByQuestionId(30L);
        verify(options).flush();
        verify(jdbc).update(eq(TOUCH), any(LocalDateTime.class), eq(3L));
    }

    @Test
    void resavingIdenticalTextDoesNotReplaceOptionsOrEvidence() {
        var question = existingQuestion();
        assertThat(service.update(7L, 30L, OLD_TEXT)).isSameAs(question);
        verifyNoInteractions(documents, validator, generator, options, evidence);
        verify(jdbc, never()).update(eq(TOUCH), any(LocalDateTime.class), eq(3L));
    }

    @Test
    void changedTermsDuringValidationPreventSaving() {
        editableReview();
        var terms = terms();
        when(documents.findTopByReviewIdAndDocumentTypeOrderByVersionDesc(3L, DocumentType.TERMS))
                .thenReturn(Optional.of(terms), Optional.empty());
        generatedOptions();

        assertThatThrownBy(() -> service.create(7L, 3L, NEW_TEXT))
                .isInstanceOfSatisfying(BusinessException.class, error -> {
                    assertThat(error.getErrorCode()).isEqualTo(ErrorCode.QUESTION_VALIDATION_CONFLICT);
                    assertThat(error.getDetails()).containsEntry("reason", "TERMS_CHANGED");
                });
        verify(questions, never()).save(any());
        verifyNoInteractions(options, evidence);
    }

    @Test
    void runningExperimentPreventsManualQuestionCreation() {
        editableReview();
        when(experiments.existsByReviewIdAndStatus(3L, ExperimentStatus.RUNNING))
                .thenReturn(true);
        assertThatThrownBy(() -> service.create(7L, 3L, NEW_TEXT))
                .isInstanceOfSatisfying(
                        BusinessException.class,
                        error -> assertThat(error.getErrorCode()).isEqualTo(ErrorCode.REVIEW_PROCESSING));
        verifyNoInteractions(questions, generator, options, evidence);
    }

    @Test
    void approvedQuestionCannotBeDeleted() {
        var question = existingQuestion();
        question.approve(LocalDateTime.of(2026, 12, 1, 10, 0));
        assertThatThrownBy(() -> service.delete(7L, 30L))
                .isInstanceOf(ManualQuestionService.InvalidQuestionStatus.class);
        verify(questions, never()).delete(any());
    }

    @Test
    void deletesOwnedDraftAndTouchesReview() {
        var question = existingQuestion();
        service.delete(7L, 30L);
        verify(questions).delete(question);
        verify(jdbc).update(eq(TOUCH), any(LocalDateTime.class), eq(3L));
    }

    private Review editableReview() {
        var review = Review.builder().title("Insurance review").build();
        review.moveTo(ReviewStep.QUESTION_SELECT);
        when(reviews.getOwned(7L, 3L)).thenReturn(review);
        when(jdbc.queryForList(REVIEW_LOCK, Long.class, 3L, 7L)).thenReturn(List.of(3L));
        return review;
    }

    private Question existingQuestion() {
        var review = editableReview();
        var question = Question.builder()
                .review(review)
                .sourceType(QuestionSourceType.MANUAL)
                .questionText(OLD_TEXT)
                .build();
        ReflectionTestUtils.setField(question, "id", 30L);
        when(questions.findById(30L)).thenReturn(Optional.of(question));
        when(jdbc.queryForList(anyString(), eq(Long.class), eq(30L), eq(7L))).thenReturn(List.of(3L));
        when(jdbc.queryForList(QUESTION_LOCK, Long.class, 30L, 3L)).thenReturn(List.of(30L));
        return question;
    }

    private Document terms() {
        var terms = mock(Document.class);
        when(terms.getId()).thenReturn(5L);
        when(terms.getVersion()).thenReturn(1L);
        when(terms.getS3Path()).thenReturn("terms.pdf");
        when(documents.findTopByReviewIdAndDocumentTypeOrderByVersionDesc(3L, DocumentType.TERMS))
                .thenReturn(Optional.of(terms));
        return terms;
    }

    private void generatedOptions() {
        when(generator.generate(NEW_TEXT, "terms.pdf", null))
                .thenReturn(new GeneratedQuestion(
                        List.of(
                                new GeneratedOption("After 90 days", true, false),
                                new GeneratedOption("Immediately", false, true),
                                new GeneratedOption("After a year", false, false)),
                        DocumentType.TERMS,
                        8,
                        "Coverage begins after 90 days.",
                        List.of("90 days")));
    }
}
