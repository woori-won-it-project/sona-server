package com.sona.api.document.application.analysis;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sona.api.document.application.analysis.AnalysisPdf.Window;
import com.sona.api.document.application.analysis.ClauseCandidates.Candidate;
import com.sona.api.global.error.BusinessException;
import java.util.List;
import org.junit.jupiter.api.Test;

class PdfClauseVerifierTest {
    @Test
    void reconstructsVerbatimSourceAcrossPagesAndConfirmsExactHeading() {
        var verifier = new PdfClauseVerifier(List.of("표지", "제 1 조(보험금 지급)\n 첫 조건", "", "둘째 조건"));
        var window = new Window(2, 4);
        var span = verifier.verify(new Candidate("제1조", "보험금 지급", "제1조(보험금 지급) 첫 조건 둘째 조건", 1, 3), window);
        assertThat(span.text()).isEqualTo("제 1 조(보험금 지급)\n 첫 조건\n\n둘째 조건");
        assertThat(span.firstPage()).isEqualTo(2);
        assertThat(span.lastPage()).isEqualTo(4);
        assertThatThrownBy(
                        () -> verifier.verify(new Candidate("제1조", "보험금 지급", "제1조(보험금 지급) 첫 조건 둘째 조건", 1, 2), window))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> verifier.verify(new Candidate("제1조", "보험금", "제1조(보험금 지급) 첫 조건 둘째 조건", 1, 3), window))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(
                        () -> verifier.verify(new Candidate("제1조", "보험금 지급", "제1조(보험금 지급) 첫 조건 셋째 조건", 1, 3), window))
                .isInstanceOf(BusinessException.class);
    }

    @Test
    void refusesAmbiguousOccurrencesAndInlineReferences() {
        String text = "제1조(목적)\n원문";
        var candidate = new Candidate("제1조", "목적", text, 1, 1);
        assertThatThrownBy(() -> new PdfClauseVerifier(List.of(text + "\n" + text)).verify(candidate, new Window(1, 1)))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> new PdfClauseVerifier(List.of("이 문서는 " + text)).verify(candidate, new Window(1, 1)))
                .isInstanceOf(BusinessException.class);
    }

    @Test
    void rejectsTruncatedQuotesEvenWhenTheRestOfTheArticleIsOnTheSamePage() {
        String body = "제1조(목적)\n첫 문장. 둘째 문장.";
        var verifier = new PdfClauseVerifier(List.of(body + "\n제2조(정의)\n다른 내용."));
        var window = new Window(1, 1);
        assertThatThrownBy(() -> verifier.verify(new Candidate("제1조", "목적", "제1조(목적)\n첫 문장.", 1, 1), window))
                .isInstanceOf(BusinessException.class);
        assertThat(verifier.verify(new Candidate("제1조", "목적", body, 1, 1), window)
                        .complete())
                .isTrue();
    }

    @Test
    void marksAQuoteAsPartialOnlyWhenItReachesTheActualWindowEdge() {
        String firstPage = "제1조(목적)\n첫 문장. 같은 페이지의 뒷문장.";
        var verifier = new PdfClauseVerifier(List.of(firstPage, "다음 페이지의 문장."));
        var window = new Window(1, 1);
        assertThatThrownBy(() -> verifier.verify(new Candidate("제1조", "목적", "제1조(목적)\n첫 문장.", 1, 1), window))
                .isInstanceOf(BusinessException.class);
        assertThat(verifier.verify(new Candidate("제1조", "목적", firstPage, 1, 1), window)
                        .complete())
                .isFalse();
    }

    @Test
    void aReferenceAtTheStartOfALineDoesNotEndTheCurrentArticle() {
        String prefix = "제1조(보험금)\n첫 문장.";
        String full = prefix + "\n제2조에 따라 지급합니다.";
        var verifier = new PdfClauseVerifier(List.of(full + "\n제2조(지급사유)\n다른 설명."));
        var window = new Window(1, 1);
        assertThatThrownBy(() -> verifier.verify(new Candidate("제1조", "보험금", prefix, 1, 1), window))
                .isInstanceOf(BusinessException.class);
        assertThat(verifier.verify(new Candidate("제1조", "보험금", full, 1, 1), window)
                        .text())
                .isEqualTo(full);
    }

    @Test
    void rejectsExplicitContentsEntriesEvenIfTheModelQuotesThemExactly() {
        String contents = "제1조(목적) ..... 2";
        var verifier = new PdfClauseVerifier(List.of(contents, "제1조(목적)\n실제 본문."));
        assertThatThrownBy(() -> verifier.verify(new Candidate("제1조", "목적", contents, 1, 1), new Window(1, 2)))
                .isInstanceOf(BusinessException.class);
    }
}
