package com.sona.api.document.application.analysis;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sona.api.document.application.analysis.QuestionDraftOutput.Kind;
import com.sona.api.document.application.analysis.QuestionDraftOutput.Quote;
import com.sona.api.document.application.analysis.QuestionDraftOutput.TermsEvidence;
import com.sona.api.global.error.BusinessException;
import java.util.List;
import org.junit.jupiter.api.Test;

class PolicyEvidenceVerifierTest {
    private final PolicyEvidenceVerifier verifier = new PolicyEvidenceVerifier(List.of(
            "표지\n제1조(보험금) ...... 2",
            "제1조(보험금)\n① 적용합니다.\n1. 청구 서류가 필요합니다.",
            "제2조에 따라 심사합니다.\n② 예외 상황입니다.",
            "제2조(심사)\n별도 확인이 필요합니다.\n[별표 1] 지급표\n등급별 비율"));

    @Test
    void returnsOnlyTheSelectedRawExcerptAndAllowsCrossPageConditions() {
        var verified = verifier.verify(new TermsEvidence(
                "제1조", "보험금", "①", "1.", Kind.MAIN, new Quote("1. 청구 서류가 필요합니다. 제2조에 따라 심사합니다.", 2, 3, null)));
        assertThat(verified.quote().text()).isEqualTo("1. 청구 서류가 필요합니다.\n제2조에 따라 심사합니다.");
        assertThat(verified.quote().startPage()).isEqualTo(2);
        assertThat(verified.quote().endPage()).isEqualTo(3);
    }

    @Test
    void verifiesExceptionReferencedArticleAndAppendixInTheirOwnScope() {
        assertThat(verifier.verify(new TermsEvidence(
                                "제1조", "보험금", "②", null, Kind.EXCEPTION, new Quote("② 예외 상황입니다.", 3, 3, null)))
                        .kind())
                .isEqualTo(Kind.EXCEPTION);
        assertThat(verifier.verify(new TermsEvidence(
                                "제2조", "심사", null, null, Kind.REFERENCE, new Quote("별도 확인이 필요합니다.", 4, 4, null)))
                        .kind())
                .isEqualTo(Kind.REFERENCE);
        assertThat(verifier.verify(new TermsEvidence(
                                "별표 1", "지급표", null, null, Kind.APPENDIX, new Quote("등급별 비율", 4, 4, null)))
                        .kind())
                .isEqualTo(Kind.APPENDIX);
    }

    @Test
    void rejectsTheWrongArticleMarkersOrTruncatedLine() {
        var quote = new Quote("1. 청구 서류가 필요합니다.", 2, 2, null);
        assertThatThrownBy(() -> verifier.verify(new TermsEvidence("제2조", "심사", null, null, Kind.MAIN, quote)))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> verifier.verify(new TermsEvidence("제1조", "보험금", "②", "1.", Kind.MAIN, quote)))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> verifier.verify(new TermsEvidence("제1조", "보험금", "①", "2.", Kind.MAIN, quote)))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> verifier.verify(
                        new TermsEvidence("제1조", "보험금", null, null, Kind.MAIN, new Quote("1. 청구 서류가", 2, 2, null))))
                .isInstanceOf(BusinessException.class);
    }
}
