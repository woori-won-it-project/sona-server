package com.sona.api.question.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.sona.api.document.domain.Clause;
import com.sona.api.document.domain.Document;
import com.sona.api.document.domain.DocumentRepository;
import com.sona.api.global.error.BusinessException;
import com.sona.api.global.error.ErrorCode;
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
import java.sql.Date;
import java.sql.ResultSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.ResultSetExtractor;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

class QuestionQueryServiceTest {
    private final ReviewFinder reviews = mock(ReviewFinder.class);
    private final QuestionRepository questions = mock(QuestionRepository.class);
    private final QuestionEvidenceRepository evidences = mock(QuestionEvidenceRepository.class);
    private final DocumentRepository documents = mock(DocumentRepository.class);
    private final QuestionOptionRepository options = mock(QuestionOptionRepository.class);
    private final NamedParameterJdbcTemplate jdbc = mock(NamedParameterJdbcTemplate.class);
    private final Environment environment = mock(Environment.class);
    private final QuestionQueryService service =
            new QuestionQueryService(reviews, questions, evidences, documents, options, jdbc, environment);

    @Test
    void listGroupsOptionsUnderTheirQuestionAndPreservesQuestionsWithoutOptions() {
        var first = question(11L);
        var second = question(12L);
        var option = QuestionOption.builder()
                .question(second)
                .optionKey("B")
                .optionText("Only after approval")
                .correct(true)
                .build();
        when(questions.findByReviewIdOrderByIdAsc(4L)).thenReturn(List.of(first, second));
        when(options.findByQuestionIdInOrderByQuestionIdAscOptionKeyAsc(List.of(11L, 12L)))
                .thenReturn(List.of(option));
        when(options.findByQuestionIdOrderByOptionKeyAsc(12L)).thenReturn(List.of(option));

        var items = service.list(7L, 4L);

        assertThat(items).extracting(QuestionQueryService.Item::questionId).containsExactly(11L, 12L);
        assertThat(items.getFirst().options()).isEmpty();
        assertThat(items.getLast().options())
                .containsExactly(new QuestionQueryService.Option("B", "Only after approval", true, false));
        assertThat(service.item(7L, second)).isEqualTo(items.getLast());
    }

    @Test
    void detailSortsEvidenceAndReturnsClauseAndDisputeMetadata() throws Exception {
        var question = question(11L);
        when(questions.findById(11L)).thenReturn(Optional.of(question));
        var legal = evidence(1L, "Coverage starts after the waiting period.");
        var dispute = evidence(2L, "The claimant misunderstood the start date.");
        when(dispute.getCaseChunkId()).thenReturn(21L);
        var clause = mock(Clause.class);
        var document = mock(Document.class);
        when(legal.getClause()).thenReturn(clause);
        when(legal.getCaseChunkId()).thenReturn(null);
        when(legal.getSourcePage()).thenReturn(8);
        when(clause.getId()).thenReturn(17L);
        when(clause.getClauseNumber()).thenReturn("Article 3");
        when(clause.getTitle()).thenReturn("Waiting period");
        when(clause.getDocument()).thenReturn(document);
        when(document.getId()).thenReturn(19L);
        when(document.getOriginalFilename()).thenReturn("terms.pdf");
        when(evidences.findByQuestionIdIn(List.of(11L))).thenReturn(List.of(dispute, legal));
        var row = mock(ResultSet.class);
        when(row.next()).thenReturn(true, false);
        when(row.getLong("id")).thenReturn(21L);
        when(row.getLong("case_id")).thenReturn(23L);
        when(row.getString("title")).thenReturn("Waiting period dispute");
        when(row.getString("doc_kind")).thenReturn("DECISION");
        when(row.getDate("registered_at")).thenReturn(Date.valueOf("2026-03-12"));
        when(jdbc.query(anyString(), anyMap(), ArgumentMatchers.<ResultSetExtractor<Map<?, ?>>>any()))
                .thenAnswer(call -> {
                    assertThat(call.<Map<String, Object>>getArgument(1)).containsEntry("ids", List.of(21L));
                    return call.<ResultSetExtractor<Map<?, ?>>>getArgument(2).extractData(row);
                });

        var detail = service.detail(7L, 11L);

        assertThat(detail.status()).isEqualTo(QuestionStatus.DRAFT);
        assertThat(detail.evidences())
                .extracting(QuestionQueryService.Evidence::evidenceId)
                .containsExactly(1L, 2L);
        assertThat(detail.evidences().getFirst()).satisfies(item -> {
            assertThat(item.documentId()).isEqualTo(19L);
            assertThat(item.filename()).isEqualTo("terms.pdf");
            assertThat(item.clauseId()).isEqualTo(17L);
            assertThat(item.sourcePage()).isEqualTo(8);
        });
        assertThat(detail.evidences().getLast()).satisfies(item -> {
            assertThat(item.caseChunkId()).isEqualTo(21L);
            assertThat(item.disputeCaseId()).isEqualTo(23L);
            assertThat(item.caseTitle()).isEqualTo("Waiting period dispute");
            assertThat(item.docKind()).isEqualTo("DECISION");
            assertThat(item.registeredAt()).isEqualTo("2026-03-12");
        });
    }

    @Test
    void mockProfileUsesStoredQuoteWithoutQueryingDisputeTables() {
        var question = question(11L);
        when(questions.findById(11L)).thenReturn(Optional.of(question));
        when(environment.matchesProfiles("mock")).thenReturn(true);
        var quote = evidence(2L, "Stored dispute quote");
        when(quote.getCaseChunkId()).thenReturn(21L);
        when(evidences.findByQuestionIdIn(List.of(11L))).thenReturn(List.of(quote));

        assertThat(service.detail(7L, 11L).evidences()).singleElement().satisfies(item -> {
            assertThat(item.evidenceText()).isEqualTo("Stored dispute quote");
            assertThat(item.disputeCaseId()).isNull();
        });
        verifyNoInteractions(jdbc, documents);
    }

    @Test
    void missingQuestionReturnsNotFoundWithoutLoadingEvidence() {
        assertThatThrownBy(() -> service.detail(7L, 11L))
                .isInstanceOfSatisfying(
                        BusinessException.class,
                        error -> assertThat(error.getErrorCode()).isEqualTo(ErrorCode.NOT_FOUND));
        verifyNoInteractions(reviews, evidences, jdbc);
    }

    private Question question(Long id) {
        var question = mock(Question.class);
        var review = mock(Review.class);
        when(review.getId()).thenReturn(4L);
        when(question.getId()).thenReturn(id);
        when(question.getReview()).thenReturn(review);
        when(question.getStatus()).thenReturn(QuestionStatus.DRAFT);
        when(question.getSourceType()).thenReturn(QuestionSourceType.CASE_BASED);
        return question;
    }

    private QuestionEvidence evidence(Long id, String text) {
        var evidence = mock(QuestionEvidence.class);
        when(evidence.getId()).thenReturn(id);
        when(evidence.getEvidenceText()).thenReturn(text);
        return evidence;
    }
}
