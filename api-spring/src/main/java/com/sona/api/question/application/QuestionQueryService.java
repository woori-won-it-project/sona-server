package com.sona.api.question.application;

import com.sona.api.document.domain.Document;
import com.sona.api.document.domain.DocumentRepository;
import com.sona.api.document.domain.DocumentType;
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
import java.sql.Date;
import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class QuestionQueryService {
    private final ReviewFinder reviews;
    private final QuestionRepository questions;
    private final QuestionEvidenceRepository evidences;
    private final DocumentRepository documents;
    private final QuestionOptionRepository options;
    private final NamedParameterJdbcTemplate jdbc;
    private final Environment environment;

    public List<Item> list(Long memberId, Long reviewId) {
        reviews.getOwned(memberId, reviewId);
        var rows = questions.findByReviewIdOrderByIdAsc(reviewId);
        var byQuestion = options
                .findByQuestionIdInOrderByQuestionIdAscOptionKeyAsc(
                        rows.stream().map(Question::getId).toList())
                .stream()
                .collect(java.util.stream.Collectors.groupingBy(
                        row -> row.getQuestion().getId(),
                        java.util.LinkedHashMap::new,
                        java.util.stream.Collectors.toList()));
        return rows.stream()
                .map(question -> Item.from(question, byQuestion.getOrDefault(question.getId(), List.of())))
                .toList();
    }

    public Item item(Long memberId, Question question) {
        reviews.getOwned(memberId, question.getReview().getId());
        return Item.from(question, options.findByQuestionIdOrderByOptionKeyAsc(question.getId()));
    }

    public Detail detail(Long memberId, Long questionId) {
        Question question =
                questions.findById(questionId).orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
        reviews.getOwned(memberId, question.getReview().getId());
        List<QuestionEvidence> rows = evidences.findByQuestionIdIn(List.of(questionId));
        List<Option> questionOptions = options.findByQuestionIdOrderByOptionKeyAsc(questionId).stream()
                .map(Option::from)
                .toList();
        Map<Long, CaseSource> sources = readCaseSources(rows);
        Map<DocumentType, List<Document>> evidenceDocuments = readDocumentsForEvidence(question, rows);
        List<Evidence> mapped = rows.stream()
                .sorted(Comparator.comparing(QuestionEvidence::getId))
                .map(row -> Evidence.from(row, sources, evidenceDocuments))
                .toList();
        return new Detail(
                question.getId(),
                question.getSourceType(),
                question.getQuestionText(),
                question.getStatus(),
                question.getGenerationReason(),
                question.getReferenceAnswer(),
                question.getReferenceAnswerReason(),
                question.getApprovedAt(),
                questionOptions,
                mapped);
    }

    private Map<DocumentType, List<Document>> readDocumentsForEvidence(Question question, List<QuestionEvidence> rows) {
        if (question.getSourceType() == QuestionSourceType.MANUAL
                || rows.stream().noneMatch(row -> unlinkedDocumentType(row) != null)) {
            return Map.of();
        }
        return documents
                .findByReviewIdOrderByDocumentTypeAscVersionAsc(
                        question.getReview().getId())
                .stream()
                .collect(Collectors.groupingBy(Document::getDocumentType));
    }

    private static DocumentType unlinkedDocumentType(QuestionEvidence row) {
        if (row.getClause() != null || row.getCaseChunkId() != null) {
            return null;
        }
        String text = row.getEvidenceText();
        if (text.startsWith("[약관 근거]")) {
            return DocumentType.TERMS;
        }
        if (text.startsWith("[상품설명서 근거]")) {
            return DocumentType.PRODUCT_GUIDE;
        }
        return null;
    }

    private Map<Long, CaseSource> readCaseSources(List<QuestionEvidence> rows) {
        List<Long> ids = rows.stream()
                .map(QuestionEvidence::getCaseChunkId)
                .filter(java.util.Objects::nonNull)
                .distinct()
                .toList();
        if (ids.isEmpty() || environment.matchesProfiles("mock")) {
            return Map.of();
        }
        return jdbc.query("""
                select c.id, d.id as case_id, d.title, d.source_url, d.doc_kind, d.source_key, d.registered_at
                from case_chunk c join dispute_case d on d.id = c.dispute_case_id
                where c.id in (:ids)
                """, Map.of("ids", ids), result -> {
            Map<Long, CaseSource> sources = new java.util.HashMap<>();
            while (result.next()) {
                Date registeredAt = result.getDate("registered_at");
                sources.put(
                        result.getLong("id"),
                        new CaseSource(
                                result.getLong("case_id"),
                                result.getString("title"),
                                result.getString("source_url"),
                                result.getString("doc_kind"),
                                result.getString("source_key"),
                                // 게시일만 쓴다 (meta 의 decision_date 는 비어 있는 문서가 있다). yyyy-MM-dd
                                registeredAt == null
                                        ? null
                                        : registeredAt.toLocalDate().toString()));
            }
            return sources;
        });
    }

    public record Item(
            Long questionId,
            QuestionSourceType sourceType,
            String questionText,
            QuestionStatus status,
            List<Option> options) {
        public static Item from(Question question, List<QuestionOption> options) {
            return new Item(
                    question.getId(),
                    question.getSourceType(),
                    question.getQuestionText(),
                    question.getStatus(),
                    options.stream().map(Option::from).toList());
        }
    }

    public record Option(String optionKey, String optionText, boolean correct, boolean critical) {
        private static Option from(QuestionOption option) {
            return new Option(option.getOptionKey(), option.getOptionText(), option.isCorrect(), option.isCritical());
        }
    }

    public record Detail(
            Long questionId,
            QuestionSourceType sourceType,
            String questionText,
            QuestionStatus status,
            String generationReason,
            Answer referenceAnswer,
            String referenceAnswerReason,
            LocalDateTime approvedAt,
            List<Option> options,
            List<Evidence> evidences) {}

    public record Evidence(
            Long evidenceId,
            Long clauseId,
            Long documentId,
            String filename,
            String clauseNumber,
            String clauseTitle,
            Integer sourcePage,
            String evidenceText,
            Long caseChunkId,
            Long disputeCaseId,
            String caseTitle,
            String sourceUrl,
            // 분쟁 자료 출처: CASE / DECISION / STANDARD, 금감원 게시물 번호, 게시일(yyyy-MM-dd). 원문 chunk 가 없으면 모두 null
            String docKind,
            String sourceKey,
            String registeredAt) {
        private static Evidence from(
                QuestionEvidence row,
                Map<Long, CaseSource> sources,
                Map<DocumentType, List<Document>> evidenceDocuments) {
            var clause = row.getClause();
            var document = clause == null ? null : clause.getDocument();
            String filename = document == null ? null : document.getOriginalFilename();
            DocumentType type = unlinkedDocumentType(row);
            if (type != null) {
                var candidates = evidenceDocuments.getOrDefault(type, List.of());
                if (candidates.size() == 1) {
                    filename = candidates.getFirst().getOriginalFilename();
                }
            }
            Long chunkId = row.getCaseChunkId();
            CaseSource source = chunkId == null ? null : sources.get(chunkId);
            return new Evidence(
                    row.getId(),
                    clause == null ? null : clause.getId(),
                    document == null ? null : document.getId(),
                    filename,
                    clause == null ? null : clause.getClauseNumber(),
                    clause == null ? null : clause.getTitle(),
                    row.getSourcePage(),
                    row.getEvidenceText(),
                    chunkId,
                    source == null ? null : source.id(),
                    source == null ? null : source.title(),
                    source == null ? null : source.url(),
                    source == null ? null : source.docKind(),
                    source == null ? null : source.sourceKey(),
                    source == null ? null : source.registeredAt());
        }
    }

    private record CaseSource(
            Long id, String title, String url, String docKind, String sourceKey, String registeredAt) {}
}
