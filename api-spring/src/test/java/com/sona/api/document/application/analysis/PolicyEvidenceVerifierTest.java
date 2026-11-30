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
                "제1조", "보험금", "①", "1.", Kind.MAIN, new Quote("1. 청구 서류가 필요합니다. 제2조에 따라 심사합니다.", 2, 3)));
        assertThat(verified.quote().text()).isEqualTo("1. 청구 서류가 필요합니다.\n제2조에 따라 심사합니다.");
        assertThat(verified.quote().startPage()).isEqualTo(2);
        assertThat(verified.quote().endPage()).isEqualTo(3);
    }

    @Test
    void verifiesExceptionReferencedArticleAndAppendixInTheirOwnScope() {
        assertThat(verifier.verify(new TermsEvidence(
                                "제1조", "보험금", "②", null, Kind.EXCEPTION, new Quote("② 예외 상황입니다.", 3, 3)))
                        .kind())
                .isEqualTo(Kind.EXCEPTION);
        assertThat(verifier.verify(new TermsEvidence(
                                "제2조", "심사", null, null, Kind.REFERENCE, new Quote("별도 확인이 필요합니다.", 4, 4)))
                        .kind())
                .isEqualTo(Kind.REFERENCE);
        assertThat(verifier.verify(new TermsEvidence(
                                "별표 1", "지급표", null, null, Kind.APPENDIX, new Quote("등급별 비율", 4, 4)))
                        .kind())
                .isEqualTo(Kind.APPENDIX);
    }

    @Test
    void takesClauseAndMarkersFromThePdf() {
        var quote = new Quote("1. 청구 서류가 필요합니다.", 2, 2);
        var result = verifier.verify(new TermsEvidence("제2조", "심사", "②", "2.", Kind.MAIN, quote));
        assertThat(result.number()).isEqualTo("제1조");
        assertThat(result.title()).isEqualTo("보험금");
        assertThat(result.paragraph()).isEqualTo("①");
        assertThat(result.subparagraph()).isEqualTo("1.");
        assertThat(result.quote().startPage()).isEqualTo(2);
    }

    @Test
    void usesPhysicalPage42EvenWhenTheFooterSays38() {
        var pages = new java.util.ArrayList<>(java.util.Collections.nCopies(41, ""));
        pages.add("제1조 【보험금】\n가입자는 서류를 제출합니다.\n- 38 -");
        var verifier = new PolicyEvidenceVerifier(pages);
        var evidence = new TermsEvidence(
                "제1조", "보험금", null, null, Kind.MAIN, new Quote("가입자는 서류를 제출합니다.", 42, 42));
        var verified = verifier.verify(evidence);
        assertThat(verified.quote().startPage()).isEqualTo(42);
        assertThat(verified.quote().endPage()).isEqualTo(42);
    }

    @Test
    void rejectsTruncatedOrInventedText() {
        for (String text : List.of("1. 청구 서류가", "청구할 때에는 서류가 전혀 필요하지 않습니다.")) {
            var quote = new Quote(text, 2, 2);
            assertThatThrownBy(() -> verifier.verify(new TermsEvidence("제1조", "보험금", null, null, Kind.MAIN, quote)))
                    .isInstanceOf(BusinessException.class);
        }
    }

    @Test
    void rejectsAmbiguousTextWhenTheReportedClauseDoesNotDisambiguate() {
        String statement = "계약자가 실제로 납입한 보험료를 모두 돌려드립니다.";
        var verifier =
                new PolicyEvidenceVerifier(List.of("제1조 【제1특약】\n" + statement, "제1조 【제2특약】\n" + statement, "표지"));
        var quote = new Quote(statement, 3, 3);
        assertThatThrownBy(() -> verifier.verify(new TermsEvidence("제1조", null, null, null, Kind.MAIN, quote)))
                .isInstanceOf(BusinessException.class);
    }

    @Test
    void handlesKoreanHeadingAndReferenceWithoutInventingClauseBoundary() {
        var verifier = new PolicyEvidenceVerifier(List.of("제 24 조 【청약의 철회】\n① 청약을 철회할 수 있습니다.\n"
                + "제34조(보험료 납입최고(독촉)와 계약 해지)에서 정한 경우는 제외합니다.\n"
                + "회사는 계약자가 이미 낸 보험료를 관련 법령에 따라 반환합니다."));
        var quote = new Quote("계약자가 이미 낸 보험료를 관련 법령에 따라 반환합니다.", 1, 1);
        var verified = verifier.verify(new TermsEvidence("제24조", "【청약의 철회】", "①", null, Kind.MAIN, quote));
        assertThat(verified.quote().text()).startsWith("회사는 계약자가");
        assertThat(verified.number()).isEqualTo("제24조");
        assertThat(verified.title()).isEqualTo("청약의 철회");
    }
}
