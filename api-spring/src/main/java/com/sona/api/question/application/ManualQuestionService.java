package com.sona.api.question.application;

import com.sona.api.document.domain.DocumentRepository;
import com.sona.api.document.domain.DocumentType;
import com.sona.api.experiment.domain.ExperimentRepository;
import com.sona.api.experiment.domain.ExperimentStatus;
import com.sona.api.global.error.BusinessException;
import com.sona.api.global.error.ErrorCode;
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
import com.sona.api.review.domain.ReviewStatus;
import com.sona.api.review.domain.ReviewStep;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class ManualQuestionService {
    private final QuestionRepository questions;
    private final QuestionEvidenceRepository evidences;
    private final QuestionOptionRepository options;
    private final ReviewFinder reviews;
    private final ExperimentRepository experiments;
    private final JdbcTemplate jdbc;
    private final DocumentRepository documents;
    private final ManualQuestionValidator validator;
    private final ManualQuestionOptionGenerator optionGenerator;
    private final TransactionTemplate read;
    private final TransactionTemplate write;

    public ManualQuestionService(
            QuestionRepository questions,
            QuestionEvidenceRepository evidences,
            ReviewFinder reviews,
            ExperimentRepository experiments,
            JdbcTemplate jdbc,
            DocumentRepository documents,
            QuestionOptionRepository options,
            ManualQuestionValidator validator,
            ManualQuestionOptionGenerator optionGenerator,
            PlatformTransactionManager transactionManager) {
        this.questions = questions;
        this.evidences = evidences;
        this.options = options;
        this.reviews = reviews;
        this.experiments = experiments;
        this.jdbc = jdbc;
        this.documents = documents;
        this.validator = validator;
        this.optionGenerator = optionGenerator;
        this.read = new TransactionTemplate(transactionManager);
        read.setReadOnly(true);
        read.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        this.write = new TransactionTemplate(transactionManager);
    }

    public Question create(Long memberId, Long reviewId, String text) {
        return create(memberId, reviewId, text, null, question -> {});
    }

    void executeJob(ManualQuestionJobs.Job job, Consumer<Question> onSaved) {
        if (job.questionId() == null) {
            create(job.memberId(), job.reviewId(), job.text(), job.reviewUpdatedAt(), onSaved);
        } else {
            update(job.memberId(), job.questionId(), job.text(), job.reviewUpdatedAt(), onSaved);
        }
    }

    private Question create(
            Long memberId,
            Long reviewId,
            String text,
            LocalDateTime expectedReviewUpdatedAt,
            Consumer<Question> onSaved) {
        requireOutsideTransaction();
        var snapshot = read.execute(status -> {
            var review = editableReview(memberId, reviewId);
            requireJobContext(review, expectedReviewUpdatedAt, null);
            var existingQuestionTexts = questions.findByReviewIdOrderByIdAsc(reviewId).stream()
                    .map(Question::getQuestionText)
                    .toList();
            return new Snapshot(reviewId, review.getUpdatedAt(), null, terms(reviewId), existingQuestionTexts);
        });
        var decision = validate(text, snapshot.terms(), null, snapshot.existingQuestionTexts());
        var generated = decision == null
                ? optionGenerator.generate(
                        text, snapshot.terms().key(), snapshot.terms().productGuideKey())
                : null;
        return write.execute(status -> {
            var review = lockEditableReview(memberId, reviewId);
            requireFreshContext(snapshot, review);
            if (decision != null) {
                throw decision;
            }
            var question = questions.save(Question.builder()
                    .review(review)
                    .sourceType(QuestionSourceType.MANUAL)
                    .questionText(text)
                    .build());
            saveGenerated(question, generated);
            touchReview(reviewId);
            onSaved.accept(question);
            return question;
        });
    }

    public Question update(Long memberId, Long questionId, String text) {
        return update(memberId, questionId, text, null, question -> {});
    }

    private Question update(
            Long memberId,
            Long questionId,
            String text,
            LocalDateTime expectedReviewUpdatedAt,
            Consumer<Question> onSaved) {
        requireOutsideTransaction();
        var snapshot = read.execute(status -> {
            var reviewId = ownedReviewId(memberId, questionId);
            var review = editableReview(memberId, reviewId);
            requireJobContext(review, expectedReviewUpdatedAt, questionId);
            var current = editableQuestion(questionId);
            var terms = current.getQuestionText().equals(text) ? null : terms(reviewId);
            var existingQuestionTexts = questions.findByReviewIdOrderByIdAsc(reviewId).stream()
                    .filter(question -> !question.getId().equals(questionId))
                    .map(Question::getQuestionText)
                    .toList();
            return new Snapshot(
                    reviewId, review.getUpdatedAt(), QuestionState.from(current), terms, existingQuestionTexts);
        });
        if (snapshot.question().text().equals(text)) {
            return write.execute(status -> {
                var review = lockEditableReview(memberId, snapshot.reviewId());
                requireJobContext(review, expectedReviewUpdatedAt, questionId);
                var current = lockQuestion(snapshot.reviewId(), questionId);
                if (!current.getQuestionText().equals(text)) {
                    throw conflict("QUESTION_CHANGED", questionId);
                }
                onSaved.accept(current);
                return current;
            });
        }
        var decision = validate(text, snapshot.terms(), questionId, snapshot.existingQuestionTexts());
        var generated = decision == null
                ? optionGenerator.generate(
                        text, snapshot.terms().key(), snapshot.terms().productGuideKey())
                : null;
        return write.execute(status -> {
            var review = lockEditableReview(memberId, snapshot.reviewId());
            var question = lockQuestion(snapshot.reviewId(), questionId);
            if (!snapshot.question().equals(QuestionState.from(question))) {
                throw conflict("QUESTION_CHANGED", questionId);
            }
            requireFreshContext(snapshot, review);
            if (decision != null) {
                throw decision;
            }
            question.changeManualText(text);
            evidences.deleteAll(evidences.findByQuestionIdIn(List.of(questionId)));
            options.deleteByQuestionId(questionId);
            options.flush();
            saveGenerated(question, generated);
            touchReview(snapshot.reviewId());
            onSaved.accept(question);
            return question;
        });
    }

    @Transactional
    public void delete(Long memberId, Long questionId) {
        var reviewId = ownedReviewId(memberId, questionId);
        lockEditableReview(memberId, reviewId);
        questions.delete(lockQuestion(reviewId, questionId));
        touchReview(reviewId);
    }

    Long ownedReviewId(Long memberId, Long questionId) {
        return jdbc.queryForList("""
                select q.review_id from questions q join reviews r on r.id = q.review_id
                where q.id = ? and r.member_id = ?
                """, Long.class, questionId, memberId).stream()
                .findFirst()
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
    }

    Question lockQuestion(Long reviewId, Long questionId) {
        if (jdbc.queryForList(
                        "select id from questions where id = ? and review_id = ? for update",
                        Long.class,
                        questionId,
                        reviewId)
                .isEmpty()) {
            throw new BusinessException(ErrorCode.NOT_FOUND);
        }
        return editableQuestion(questionId);
    }

    private Question editableQuestion(Long questionId) {
        Question question =
                questions.findById(questionId).orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
        if (question.getSourceType() != QuestionSourceType.MANUAL
                || (question.getStatus() != QuestionStatus.DRAFT && question.getStatus() != QuestionStatus.SELECTED)) {
            throw new InvalidQuestionStatus();
        }
        return question;
    }

    Review lockEditableReview(Long memberId, Long reviewId) {
        // Use the same review row lock as review deletion before checking the mutable stage.
        if (jdbc.queryForList(
                        "select id from reviews where id = ? and member_id = ? for update",
                        Long.class,
                        reviewId,
                        memberId)
                .isEmpty()) {
            throw new BusinessException(ErrorCode.NOT_FOUND);
        }
        return editableReview(memberId, reviewId);
    }

    private Review editableReview(Long memberId, Long reviewId) {
        var review = reviews.getOwned(memberId, reviewId);
        if (review.isAnalyzing() || experiments.existsByReviewIdAndStatus(reviewId, ExperimentStatus.RUNNING)) {
            throw new BusinessException(ErrorCode.REVIEW_PROCESSING);
        }
        if (experiments.existsByReviewIdAndStatusNot(reviewId, ExperimentStatus.FAILED)) {
            throw new BusinessException(ErrorCode.REVIEW_LOCKED);
        }
        if (review.getStatus() != ReviewStatus.IN_PROGRESS || review.getCurrentStep() != ReviewStep.QUESTION_SELECT) {
            throw new BusinessException(ErrorCode.INVALID_REVIEW_STATUS);
        }
        return review;
    }

    private void touchReview(Long reviewId) {
        jdbc.update("update reviews set updated_at = ? where id = ?", LocalDateTime.now(), reviewId);
    }

    private Terms terms(Long reviewId) {
        var terms = documents
                .findTopByReviewIdAndDocumentTypeOrderByVersionDesc(reviewId, DocumentType.TERMS)
                .filter(document -> !document.getS3Path().isBlank())
                .orElse(null);
        if (terms == null) {
            return null;
        }
        var productGuideKey = documents
                .findTopByReviewIdAndDocumentTypeOrderByVersionDesc(reviewId, DocumentType.PRODUCT_GUIDE)
                .filter(document -> !document.getS3Path().isBlank())
                .map(document -> document.getS3Path())
                .orElse(null);
        return new Terms(terms.getId(), terms.getVersion(), terms.getS3Path(), productGuideKey);
    }

    private BusinessException validate(String text, Terms terms, Long questionId, List<String> existingQuestionTexts) {
        if (terms == null) {
            throw new BusinessException(
                    ErrorCode.QUESTION_VALIDATION_CONTEXT_UNAVAILABLE, details("TERMS_DOCUMENT_MISSING", questionId));
        }
        try {
            validator.validate(text, terms.key());
            var warnings = RuleBasedManualQuestionValidator.warnings(text, existingQuestionTexts);
            if (!warnings.isEmpty()) {
                var details = new LinkedHashMap<String, Object>();
                details.put("status", "WARNING");
                details.put(
                        "warnings",
                        warnings.stream()
                                .map(warning -> Map.of(
                                        "code", warning.code(),
                                        "similarity", warning.similarity(),
                                        "message", warning.message()))
                                .toList());
                throw new BusinessException(ErrorCode.QUESTION_VALIDATION_WARNING, details);
            }
            return null;
        } catch (BusinessException decision) {
            if (decision.getErrorCode() != ErrorCode.QUESTION_VALIDATION_FAILED
                    && decision.getErrorCode() != ErrorCode.QUESTION_VALIDATION_CONTEXT_UNAVAILABLE
                    && decision.getErrorCode() != ErrorCode.QUESTION_VALIDATION_WARNING) {
                throw decision;
            }
            if (questionId == null) {
                return decision;
            }
            var details = new LinkedHashMap<String, Object>();
            if (decision.getDetails() != null) {
                details.putAll(decision.getDetails());
            }
            details.put("questionId", questionId);
            return new BusinessException(decision.getErrorCode(), details);
        }
    }

    private void saveGenerated(Question question, ManualQuestionOptionGenerator.GeneratedQuestion generated) {
        question.assignKeyPhrases(String.join("\n", generated.keyPhrases()));
        var rows = new java.util.ArrayList<>(generated.options());
        java.util.Collections.shuffle(rows, new java.util.Random(question.getId()));
        var keys = List.of("A", "B", "C");
        for (int index = 0; index < rows.size(); index++) {
            var option = rows.get(index);
            options.save(QuestionOption.builder()
                    .question(question)
                    .optionKey(keys.get(index))
                    .optionText(option.value())
                    .correct(option.correct())
                    .critical(option.critical())
                    .build());
        }
        evidences.save(QuestionEvidence.builder()
                .question(question)
                .sourcePage(generated.sourcePage())
                .evidenceText((generated.evidenceDocument() == DocumentType.TERMS ? "[약관 근거]" : "[상품설명서 근거]") + "\n"
                        + generated.evidenceText())
                .build());
    }

    private void requireJobContext(Review review, LocalDateTime expectedUpdatedAt, Long questionId) {
        if (expectedUpdatedAt != null && !expectedUpdatedAt.equals(review.getUpdatedAt())) {
            throw conflict("REVIEW_CHANGED", questionId);
        }
    }

    private void requireFreshContext(Snapshot snapshot, Review review) {
        var questionId =
                snapshot.question() == null ? null : snapshot.question().id();
        if (!Objects.equals(snapshot.terms(), terms(snapshot.reviewId()))) {
            throw conflict("TERMS_CHANGED", questionId);
        }
        if (!Objects.equals(snapshot.reviewUpdatedAt(), review.getUpdatedAt())) {
            throw conflict("REVIEW_CHANGED", questionId);
        }
    }

    private BusinessException conflict(String reason, Long questionId) {
        return new BusinessException(ErrorCode.QUESTION_VALIDATION_CONFLICT, details(reason, questionId));
    }

    private Map<String, Object> details(String reason, Long questionId) {
        return questionId == null ? Map.of("reason", reason) : Map.of("reason", reason, "questionId", questionId);
    }

    private void requireOutsideTransaction() {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Manual question validation must run outside a transaction");
        }
    }

    private record Terms(Long id, Long version, String key, String productGuideKey) {}

    private record Snapshot(
            Long reviewId,
            LocalDateTime reviewUpdatedAt,
            QuestionState question,
            Terms terms,
            List<String> existingQuestionTexts) {}

    private record QuestionState(
            Long id,
            String text,
            QuestionSourceType source,
            QuestionStatus status,
            LocalDateTime updatedAt,
            LocalDateTime approvedAt,
            Answer answer,
            String explanation) {
        static QuestionState from(Question question) {
            return new QuestionState(
                    question.getId(),
                    question.getQuestionText(),
                    question.getSourceType(),
                    question.getStatus(),
                    question.getUpdatedAt(),
                    question.getApprovedAt(),
                    question.getReferenceAnswer(),
                    question.getReferenceAnswerReason());
        }
    }

    public static final class InvalidQuestionStatus extends RuntimeException {}
}
