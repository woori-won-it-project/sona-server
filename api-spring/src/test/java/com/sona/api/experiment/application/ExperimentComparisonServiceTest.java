package com.sona.api.experiment.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.sona.api.document.domain.Clause;
import com.sona.api.document.domain.Document;
import com.sona.api.experiment.domain.Experiment;
import com.sona.api.experiment.domain.ExperimentRepository;
import com.sona.api.experiment.domain.ExperimentResponse;
import com.sona.api.experiment.domain.ExperimentResponseRepository;
import com.sona.api.experiment.domain.ExperimentStatus;
import com.sona.api.experiment.domain.GradingResult;
import com.sona.api.global.error.BusinessException;
import com.sona.api.global.error.ErrorCode;
import com.sona.api.question.domain.Question;
import com.sona.api.question.domain.QuestionOption;
import com.sona.api.question.domain.QuestionOptionRepository;
import com.sona.api.review.application.ReviewFinder;
import com.sona.api.review.domain.Review;
import com.sona.api.revision.domain.RevisionSuggestion;
import com.sona.api.revision.domain.RevisionSuggestionRepository;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class ExperimentComparisonServiceTest {
    private final ReviewFinder reviews = mock(ReviewFinder.class);
    private final ExperimentRepository experiments = mock(ExperimentRepository.class);
    private final ExperimentResponseRepository responses = mock(ExperimentResponseRepository.class);
    private final QuestionOptionRepository options = mock(QuestionOptionRepository.class);
    private final RevisionSuggestionRepository suggestions = mock(RevisionSuggestionRepository.class);
    private final GuideTextReader guides = mock(GuideTextReader.class);
    private final ExperimentComparisonService service =
            new ExperimentComparisonService(reviews, experiments, responses, options, suggestions, guides);

    @Test
    void comparisonUsesDocumentQuotesAndCountsCriticalAnswersSeparately() {
        experiment(10L, 3L, 1, ExperimentStatus.COMPLETED);
        experiment(20L, 3L, 2, ExperimentStatus.COMPLETED);
        var question = mock(Question.class);
        when(question.getId()).thenReturn(30L);
        when(question.getQuestionText()).thenReturn("When is the benefit payable?");
        String before = "A benefit is paid after 90 days.";
        String after = "Wait 90 days before claiming the benefit.";
        guide(10L, 1L, before);
        guide(20L, 2L, after);
        var suggestion = mock(RevisionSuggestion.class);
        when(suggestion.getQuestion()).thenReturn(question);
        when(suggestion.getOriginalText()).thenReturn(before);
        when(suggestion.getSuggestedText()).thenReturn(after);
        when(suggestion.getSourcePage()).thenReturn(4);
        when(suggestions.findByExperimentId(10L)).thenReturn(List.of(suggestion));
        var critical = QuestionOption.builder()
                .question(question)
                .optionKey("C")
                .optionText("Immediately")
                .critical(true)
                .build();
        var correct = QuestionOption.builder()
                .question(question)
                .optionKey("A")
                .optionText("After 90 days")
                .correct(true)
                .build();
        when(options.findByQuestionIdInOrderByQuestionIdAscOptionKeyAsc(List.of(30L)))
                .thenReturn(List.of(correct, critical));
        var right = response(question, GradingResult.CORRECT, "A");
        var beforeResponses = List.of(
                right,
                response(question, GradingResult.INCORRECT, "B"),
                response(question, GradingResult.INCORRECT, "C"),
                response(question, GradingResult.UNDETERMINED, null));
        when(responses.findByExperimentId(10L)).thenReturn(beforeResponses);
        when(responses.findByExperimentId(20L)).thenReturn(List.of(right));

        var result = service.compare(7L, 3L, 10L, 20L);

        assertThat(result.baseline().responseCount()).isEqualTo(4);
        assertThat(result.baseline().incorrectCount()).isEqualTo(1);
        assertThat(result.baseline().criticalCount()).isEqualTo(1);
        assertThat(result.baseline().undeterminedCount()).isEqualTo(1);
        assertThat(result.baseline().rates().criticalCount()).isEqualTo(25.0);
        assertThat(result.target().documentVersion()).isEqualTo(2L);
        assertThat(result.target().rates().correctCount()).isEqualTo(100.0);
        assertThat(result.rows()).singleElement().satisfies(row -> {
            assertThat(row.questionId()).isEqualTo(30L);
            assertThat(row.before()).isEqualTo(before);
            assertThat(row.after()).isEqualTo(after);
            assertThat(row.page()).isEqualTo(4);
            assertThat(row.result().before()).isEqualTo(75.0);
            assertThat(row.result().after()).isZero();
        });
        verify(reviews).getOwned(7L, 3L);
    }

    /** 수정 제안을 받지 않은 문항은 근거가 바뀌어도 비교하지 않는다 (검수 115 의 Q1, 이슈 #213) */
    @Test
    void skipsQuestionWithoutSuggestion() {
        experiment(10L, 3L, 1, ExperimentStatus.COMPLETED);
        experiment(20L, 3L, 2, ExperimentStatus.COMPLETED);
        var question = question(30L, "(1회 입원당 지급일수 60일 한도)");
        guide(10L, 1L, "■ 급부명: 암중환자실입원급여금\n지급금액: 입원 1일당특약 보험가입금액 (1회 입원당 지급일수 60일 한도)\n주)");
        guide(
                20L,
                2L,
                "■ 급부명: 암중환자실입원급여금\n지급금액: 입원 1일당특약 보험가입금액\n한 번 입원하면 최대 60일까지 지급됩니다.\n" + "(1회 입원당 지급일수 60일 한도)\n주)");
        answers(question, "60일");

        var result = service.compare(7L, 3L, 10L, 20L);

        assertThat(result.rows()).isEmpty();
        assertThat(result.baseline().responseCount()).isZero();
    }

    /** 제안 문항의 근거가 수정본에서 그대로면 빼지 않고 "바뀌지 않음"으로 보인다. 오답률 비교는 그대로 준다 */
    @Test
    void keepsSuggestedQuestionLeftUnchanged() {
        experiment(10L, 3L, 1, ExperimentStatus.COMPLETED);
        experiment(20L, 3L, 2, ExperimentStatus.COMPLETED);
        var question = question(30L, "보험금은 90일이 지난 뒤 지급합니다.");
        guide(10L, 1L, "이 약관은 보험금 지급을 정합니다.\n보험금은 90일이 지난 뒤 지급합니다.\n제2조 정의");
        guide(20L, 2L, "이 약관은 보험금 지급을 정합니다.\n보험금은 90일이  지난 뒤 지급합니다.\n제2조 정의");
        suggest(question, "보험금은 90일이 지난 뒤 지급합니다.");
        answers(question, "90일");

        var result = service.compare(7L, 3L, 10L, 20L);

        assertThat(result.rows()).singleElement().satisfies(row -> {
            assertThat(row.revised()).isFalse();
            assertThat(row.before()).isEqualTo("보험금은 90일이 지난 뒤 지급합니다.");
            assertThat(row.result().before()).isEqualTo(50.0);
            assertThat(row.result().after()).isZero();
        });
        assertThat(result.baseline().responseCount()).isEqualTo(2);
    }

    /** 제안 원문을 수정 전 문서에서도 못 찾으면 제안 원문을 보이고 수정본 글은 비운다 */
    @Test
    void keepsSuggestedQuestionWhoseEvidenceIsMissing() {
        experiment(10L, 3L, 1, ExperimentStatus.COMPLETED);
        experiment(20L, 3L, 2, ExperimentStatus.COMPLETED);
        var question = question(30L, null);
        guide(10L, 1L, "이 약관은 보험금 지급을 정합니다.\n제2조 정의");
        guide(20L, 2L, "이 약관은 보험금 지급을 정합니다.\n제2조 정의");
        suggest(question, "문서에 없는 문장입니다.");
        answers(question, "90일");

        var result = service.compare(7L, 3L, 10L, 20L);

        assertThat(result.rows()).singleElement().satisfies(row -> {
            assertThat(row.revised()).isFalse();
            assertThat(row.before()).isEqualTo("문서에 없는 문장입니다.");
            assertThat(row.after()).isNull();
            assertThat(row.result().before()).isEqualTo(50.0);
        });
    }

    /** 제안과 다른 글로 고쳐도 근거가 바뀌었으면 비교한다 */
    @Test
    void comparesQuestionEditedDifferentlyFromSuggestion() {
        experiment(10L, 3L, 1, ExperimentStatus.COMPLETED);
        experiment(20L, 3L, 2, ExperimentStatus.COMPLETED);
        var question = question(30L, "보험금은 90일이 지난 뒤 지급합니다.");
        guide(10L, 1L, "이 약관은 보험금 지급을 정합니다.\n보험금은 90일이 지난 뒤 지급합니다.\n제2조 정의");
        guide(20L, 2L, "이 약관은 보험금 지급을 정합니다.\n가입 후 90일이 지나야 보험금을 받을 수 있습니다.\n제2조 정의");
        var suggestion = mock(RevisionSuggestion.class);
        when(suggestion.getQuestion()).thenReturn(question);
        when(suggestion.getOriginalText()).thenReturn("보험금은 90일이 지난 뒤 지급합니다.");
        when(suggestion.getSuggestedText()).thenReturn("⚠️ 꼭 확인하세요: 90일이 지나야 받습니다.");
        when(suggestions.findByExperimentId(10L)).thenReturn(List.of(suggestion));
        answers(question, "90일");

        var result = service.compare(7L, 3L, 10L, 20L);

        assertThat(result.rows()).singleElement().satisfies(row -> {
            assertThat(row.revised()).isTrue();
            assertThat(row.before()).isEqualTo("보험금은 90일이 지난 뒤 지급합니다.");
            assertThat(row.after()).isEqualTo("가입 후 90일이 지나야 보험금을 받을 수 있습니다.");
        });
    }

    /** 표는 그대로 두고 아래에 주)만 붙여도 바뀐 것으로 보고, 표 열 제목 반복은 묶어 보여 준다 */
    @Test
    void comparesNoteAddedUnderTable() {
        experiment(10L, 3L, 1, ExperimentStatus.COMPLETED);
        experiment(20L, 3L, 2, ExperimentStatus.COMPLETED);
        String table = "  지급금액: 최초계약의계약일로부터 181일 이상 ~ 1년 미만 → 특약보험가입금액의 50%\n"
                + "  지급금액: 최초계약의계약일로부터 180일 경과 이내 → 특약보험가입금액의 25%";
        var question = question(30L, "최초계약의계약일로부터 180일 경과 이내 → 특약보험가입금액의 25%");
        guide(10L, 1L, "■ 급부명: 암다빈치로봇수술비\n" + table + "\n1. 피보험자가 사망하였을 경우");
        guide(
                20L,
                2L,
                "■ 급부명: 암다빈치로봇수술비\n" + table
                        + "\n주) 최초계약의 계약일부터 180일째 되는 날까지는 특약보험가입금액의 25%를 지급합니다.\n1. 피보험자가 사망하였을 경우");
        suggest(question, "지급금액: 최초계약의계약일로부터 180일 경과 이내 → 특약보험가입금액의 25%");
        answers(question, "25%");

        var result = service.compare(7L, 3L, 10L, 20L);

        assertThat(result.rows()).singleElement().satisfies(row -> {
            assertThat(row.before()).doesNotContain("주) 최초계약의");
            assertThat(row.after()).contains("주) 최초계약의 계약일부터 180일째");
            assertThat(row.after()).contains("[지급금액]\n최초계약의계약일로부터 181일");
        });
    }

    private static final String REPEATED_ROW = "지급금액: 특약 보험가입금액의 20% (다만, 계약일로부터 1년 미만에 지급사유 발생시 특약 보험가입금액의 10%를 지급함)";
    private static final String DRUG = "■ 급부명: 기타피부암·갑상선암 항암약물치료비 지급사유: 항암약물치료를 받았을 때(연간 1회한)";
    private static final String RADIATION = "■ 급부명: 기타피부암·갑상선암 항암방사선치료비 지급사유: 항암방사선치료를 받았을 때(연간 1회한)";
    private static final String DRUG_NOTE = "주) 항암약물치료비: 계약일부터 1년 미만이면 10%만 지급합니다.";
    private static final String RADIATION_NOTE = "주) 항암방사선치료비: 계약일부터 1년 미만이면 10%만 지급합니다.";

    /** 같은 표 칸 글이 두 급부에 반복되고 담당자가 두 번째에 주)를 붙였다. 자리 번호가 없는 이전 제안도 바뀐 자리를 찾는다 (이슈 #239) */
    @Test
    void findsEditedCopyOfRepeatedTableCell() {
        experiment(10L, 3L, 1, ExperimentStatus.COMPLETED);
        experiment(20L, 3L, 2, ExperimentStatus.COMPLETED);
        var question = question(30L, REPEATED_ROW);
        String tail = "\n1. 피보험자가 사망하였을 경우";
        guide(10L, 1L, DRUG + "\n" + REPEATED_ROW + "\n" + RADIATION + "\n" + REPEATED_ROW + tail);
        guide(
                20L,
                2L,
                DRUG + "\n" + REPEATED_ROW + "\n" + RADIATION + "\n" + REPEATED_ROW + "\n" + RADIATION_NOTE + tail);
        suggest(question, REPEATED_ROW);
        answers(question, "10%");

        var result = service.compare(7L, 3L, 10L, 20L);

        assertThat(result.rows()).singleElement().satisfies(row -> {
            assertThat(row.revised()).isTrue();
            assertThat(row.after()).contains(RADIATION_NOTE);
        });
    }

    /** 제안에 근거 자리 번호가 있으면 다른 복사본이 바뀌었어도 그 자리를 비교한다 (이슈 #239) */
    @Test
    void comparesCopyAtSuggestionSourceLine() {
        experiment(10L, 3L, 1, ExperimentStatus.COMPLETED);
        experiment(20L, 3L, 2, ExperimentStatus.COMPLETED);
        var question = question(30L, REPEATED_ROW);
        String tail = "\n1. 피보험자가 사망하였을 경우";
        guide(10L, 1L, DRUG + "\n" + REPEATED_ROW + "\n" + RADIATION + "\n" + REPEATED_ROW + tail);
        guide(
                20L,
                2L,
                DRUG + "\n" + REPEATED_ROW + "\n" + DRUG_NOTE + "\n" + RADIATION + "\n" + REPEATED_ROW + "\n"
                        + RADIATION_NOTE + tail);
        var suggestion = mock(RevisionSuggestion.class);
        when(suggestion.getQuestion()).thenReturn(question);
        when(suggestion.getOriginalText()).thenReturn(REPEATED_ROW);
        when(suggestion.getSourceLine()).thenReturn(3);
        when(suggestions.findByExperimentId(10L)).thenReturn(List.of(suggestion));
        answers(question, "10%");

        var result = service.compare(7L, 3L, 10L, 20L);

        assertThat(result.rows()).singleElement().satisfies(row -> {
            assertThat(row.revised()).isTrue();
            assertThat(row.after()).contains(RADIATION_NOTE).doesNotContain(DRUG_NOTE);
        });
    }

    /**
     * 실제 리뷰 115 V1→V5: 다른 급부 칸은 PDF 를 다시 읽으며 닫는 괄호만 빠졌고, 문항의 급부 칸에 주)가 붙었다. 괄호만 다른 칸은 바뀐 것이
     * 아니고, 바뀐 칸이 여럿이면 급부명이 문항과 맞는 칸을 고른다 (이슈 #239)
     */
    @Test
    void ignoresPunctuationOnlyCopyAndPrefersQuestionBenefit() {
        experiment(10L, 3L, 1, ExperimentStatus.COMPLETED);
        experiment(20L, 3L, 2, ExperimentStatus.COMPLETED);
        var question = mock(Question.class);
        when(question.getId()).thenReturn(30L);
        when(question.getQuestionText()).thenReturn("기타피부암 또는 갑상선암의 직접 치료를 위해 항암방사선치료를 받았다면 몇 %를 지급받나요?");
        when(question.getKeyPhrases()).thenReturn(REPEATED_ROW);
        String surgery = "■ 급부명: 기타피부암·갑상선암수술비 지급사유: 수술을 받았을 때(연간 1회한)";
        String tail = "\n1. 피보험자가 사망하였을 경우";
        String rowWithoutParen = REPEATED_ROW.substring(0, REPEATED_ROW.length() - 1);
        guide(10L, 1L, surgery + "\n" + REPEATED_ROW + "\n" + RADIATION + "\n" + REPEATED_ROW + tail);
        guide(
                20L,
                2L,
                surgery + "\n" + rowWithoutParen + "\n" + RADIATION + "\n" + REPEATED_ROW + "\n" + RADIATION_NOTE
                        + tail);
        suggest(question, REPEATED_ROW);
        answers(question, "10%");

        var result = service.compare(7L, 3L, 10L, 20L);

        assertThat(result.rows()).singleElement().satisfies(row -> {
            assertThat(row.revised()).isTrue();
            assertThat(row.after()).contains(RADIATION_NOTE);
        });
    }

    @Test
    void headingScoreCountsOverlapWithNearestBenefitLine() {
        var lines = List.of(DRUG, REPEATED_ROW, RADIATION, REPEATED_ROW);
        String question = "항암방사선치료를 받았다면 몇 %를 지급받나요?";

        assertThat(ExperimentComparisonService.headingScore(lines, 3, question))
                .isGreaterThan(ExperimentComparisonService.headingScore(lines, 1, question));
    }

    /**
     * 자리 번호가 없는 옛 제안은 바뀐 첫 자리보다 제안에 저장된 쪽(source_page)의 자리를 먼저 고른다. 두 쪽 모두 주)가 붙어도 그 쪽 주)만 (이슈 #238)
     */
    @Test
    void oldSuggestionPrefersCopyOnSourcePage() {
        experiment(10L, 3L, 1, ExperimentStatus.COMPLETED);
        experiment(20L, 3L, 2, ExperimentStatus.COMPLETED);
        var question = question(30L, REPEATED_ROW);
        // 쪽 끝 줄이 다음 쪽 첫 줄과 이어 읽히지 않게 문장으로 끝낸다
        String tail = "\n1. 피보험자가 사망하면 지급하지 않습니다.";
        guidePages(10L, 1L, DRUG + "\n" + REPEATED_ROW + tail, RADIATION + "\n" + REPEATED_ROW + tail);
        guidePages(
                20L,
                2L,
                DRUG + "\n" + REPEATED_ROW + "\n" + DRUG_NOTE + tail,
                RADIATION + "\n" + REPEATED_ROW + "\n" + RADIATION_NOTE + tail);
        var suggestion = suggestion(question, REPEATED_ROW, null);
        when(suggestion.getSourceLine()).thenReturn(null);
        when(suggestion.getSourcePage()).thenReturn(2);
        when(suggestions.findByExperimentId(10L)).thenReturn(List.of(suggestion));
        answers(question, "10%");

        var result = service.compare(7L, 3L, 10L, 20L);

        assertThat(result.rows()).singleElement().satisfies(row -> {
            assertThat(row.page()).isEqualTo(2);
            assertThat(row.revised()).isTrue();
            assertThat(row.after()).contains(RADIATION_NOTE).doesNotContain(DRUG_NOTE);
        });
    }

    @Test
    void copiesMatchSameTextAcrossDifferentLineBreaks() {
        var lines = List.of("특약 20%", "(다만 10%)", "다른 줄", "특약 20% (다만", "10%)", "특약 20% (다만 10%) 더");

        assertThat(ExperimentComparisonService.copies(lines, 0, 1)).containsExactly(new int[] {0, 1}, new int[] {3, 4});
    }

    private static final String SURGERY = "■ 급부명: 암수술비\n지급금액: 1년 미만 → 특약보험가입금액의 50%\n지급금액: 1년 이상 → 특약보험가입금액의 100%";
    private static final String STAY = "■ 급부명: 암입원비\n지급금액: 입원 1일당 3만원";
    private static final String SURGERY_EVIDENCE = "지급금액: 1년 미만 → 특약보험가입금액의 50%";

    /** 근거에 바로 붙은 주)는 지금처럼 그대로 잇고, 같은 쪽 다른 새 주)를 더 붙이지 않는다 (이슈 #238) */
    @Test
    void keepsNoteDirectlyUnderEvidence() {
        experiment(10L, 3L, 1, ExperimentStatus.COMPLETED);
        experiment(20L, 3L, 2, ExperimentStatus.COMPLETED);
        var question = question(30L, "1년 미만 → 특약보험가입금액의 50%");
        guidePages(10L, 1L, SURGERY + "\n" + STAY + "\n1. 피보험자가 사망하였을 경우");
        guidePages(
                20L,
                2L,
                SURGERY + "\n주) 암수술비: 가입 후 1년이 안 되면 가입금액의 50%를 드립니다.\n" + STAY
                        + "\n1. 피보험자가 사망하였을 경우\n주) 암수술비: 1년이 지나면 가입금액의 100%입니다.");
        suggest(question, SURGERY_EVIDENCE);
        answers(question, "50%");

        var result = service.compare(7L, 3L, 10L, 20L);

        assertThat(result.rows()).singleElement().satisfies(row -> {
            assertThat(row.revised()).isTrue();
            assertThat(row.after()).contains("가입 후 1년이 안 되면").doesNotContain("1년이 지나면");
        });
    }

    /** 표 아래 주)와 근거 사이에 원래 표 줄이 끼어 있어도, 같은 쪽에서 근거의 급부명으로 시작하는 주)를 잇는다 (이슈 #238) */
    @Test
    void linksNoteBelowTableWithOriginalLinesBetween() {
        experiment(10L, 3L, 1, ExperimentStatus.COMPLETED);
        experiment(20L, 3L, 2, ExperimentStatus.COMPLETED);
        var question = question(30L, "1년 미만 → 특약보험가입금액의 50%");
        guidePages(10L, 1L, SURGERY + "\n" + STAY + "\n1. 피보험자가 사망하였을 경우");
        guidePages(
                20L, 2L, SURGERY + "\n" + STAY + "\n주) 암수술비 : 가입 후 1년이 안 되면 가입금액의 절반을 드립니다." + "\n1. 피보험자가 사망하였을 경우");
        suggest(question, SURGERY_EVIDENCE, "주) 암수술비: 1년 안에 수술하면 가입금액의 50%만 받습니다.");
        answers(question, "50%");

        var result = service.compare(7L, 3L, 10L, 20L);

        assertThat(result.rows()).singleElement().satisfies(row -> {
            assertThat(row.revised()).isTrue();
            assertThat(row.after())
                    .contains("1년 미만 → 특약보험가입금액의 50%")
                    .contains("주) 암수술비 : 가입 후 1년이 안 되면")
                    .doesNotContain("입원 1일당");
        });
    }

    /** 근거와 다른 쪽에 새로 생긴 주)는 급부명·금액이 맞아도 잇지 않는다 */
    @Test
    void ignoresNoteOnAnotherPage() {
        experiment(10L, 3L, 1, ExperimentStatus.COMPLETED);
        experiment(20L, 3L, 2, ExperimentStatus.COMPLETED);
        var question = question(30L, "1년 미만 → 특약보험가입금액의 50%");
        guidePages(10L, 1L, SURGERY + "\n" + STAY, "제2조 정의");
        guidePages(20L, 2L, SURGERY + "\n" + STAY, "주) 암수술비: 1년 미만이면 가입금액의 50%입니다.\n제2조 정의");
        suggest(question, SURGERY_EVIDENCE, "주) 암수술비: 1년 안에 수술하면 가입금액의 50%만 받습니다.");
        answers(question, "50%");

        var result = service.compare(7L, 3L, 10L, 20L);

        assertThat(result.rows()).singleElement().satisfies(row -> {
            assertThat(row.revised()).isFalse();
            assertThat(row.after()).doesNotContain("주)");
        });
    }

    /** 수정 제안의 주)가 수정본에 있으면 쌍점·띄어쓰기가 달라도 잇는다 (쪽과 상관없이) */
    @Test
    void linksSuggestedNoteIgnoringColonAndSpaces() {
        experiment(10L, 3L, 1, ExperimentStatus.COMPLETED);
        experiment(20L, 3L, 2, ExperimentStatus.COMPLETED);
        var question = question(30L, "1년 미만 → 특약보험가입금액의 50%");
        guidePages(10L, 1L, SURGERY + "\n" + STAY, "제2조 정의");
        guidePages(20L, 2L, SURGERY + "\n" + STAY, "주)암수술비  1년 안에 수술하면 가입금액의50%만 받습니다.\n제2조 정의");
        suggest(question, SURGERY_EVIDENCE, SURGERY_EVIDENCE + "\n주) 암수술비: 1년 안에 수술하면 가입금액의 50%만 받습니다.");
        answers(question, "50%");

        var result = service.compare(7L, 3L, 10L, 20L);

        assertThat(result.rows()).singleElement().satisfies(row -> {
            assertThat(row.revised()).isTrue();
            assertThat(row.after()).contains("주)암수술비").contains("1년 안에 수술하면 가입금액의50%만");
        });
    }

    /** 같은 쪽 표의 두 문항은 각자 자기 주)만 받는다. 급부명이 맞는 주)를 먼저, 없으면 정답 금액이 든 주) */
    @Test
    void twoQuestionsOnSamePageTakeOwnNotes() {
        experiment(10L, 3L, 1, ExperimentStatus.COMPLETED);
        experiment(20L, 3L, 2, ExperimentStatus.COMPLETED);
        var surgery = question(30L, "1년 미만 → 특약보험가입금액의 50%");
        var stay = question(31L, "입원 1일당 3만원");
        // 표 끝 칸은 뒤 줄과 이어 읽으므로 원래 문장 두 줄을 사이에 둬 주)가 근거에 바로 붙지 않게 한다
        String tail = "\n1. 피보험자가 사망하면 지급하지 않습니다.\n2. 그 밖의 경우는 약관을 따릅니다.";
        guidePages(10L, 1L, SURGERY + "\n" + STAY + tail);
        guidePages(
                20L,
                2L,
                SURGERY + "\n" + STAY + tail
                        + "\n주) 암입원비: 하루 입원할 때마다 3만원을 드립니다."
                        + "\n주) 수술 후 1년이 안 되었으면 가입금액의 50%를 드립니다.");
        var surgerySuggestion = suggestion(surgery, SURGERY_EVIDENCE, null);
        var staySuggestion = suggestion(stay, "지급금액: 입원 1일당 3만원", null);
        when(suggestions.findByExperimentId(10L)).thenReturn(List.of(surgerySuggestion, staySuggestion));
        var surgeryAnswer = QuestionOption.builder()
                .question(surgery)
                .optionKey("A")
                .optionText("50%")
                .correct(true)
                .build();
        var stayAnswer = QuestionOption.builder()
                .question(stay)
                .optionKey("A")
                .optionText("3만원")
                .correct(true)
                .build();
        when(options.findByQuestionIdInOrderByQuestionIdAscOptionKeyAsc(List.of(30L, 31L)))
                .thenReturn(List.of(surgeryAnswer, stayAnswer));
        var responsesOf =
                List.of(response(surgery, GradingResult.CORRECT, "A"), response(stay, GradingResult.CORRECT, "A"));
        when(responses.findByExperimentId(10L)).thenReturn(responsesOf);
        when(responses.findByExperimentId(20L)).thenReturn(responsesOf);

        var result = service.compare(7L, 3L, 10L, 20L);

        assertThat(result.rows()).hasSize(2);
        assertThat(result.rows().get(0).after()).contains("주) 수술 후 1년이 안 되었으면").doesNotContain("하루 입원할 때마다");
        assertThat(result.rows().get(1).after()).contains("주) 암입원비: 하루 입원할 때마다").doesNotContain("수술 후 1년이");
        assertThat(result.rows()).allSatisfy(row -> assertThat(row.revised()).isTrue());
    }

    @Test
    void revisedRangeFollowsEditedAndInsertedLines() {
        // 수정 후 줄: 0=그대로(0), 1=새 줄, 2=1을 고침, 3=새 줄, 4=그대로(2)
        int[] origin = {0, -1, 1, -1, 2};
        assertThat(ExperimentComparisonService.revisedRange(origin, 1, 1)).containsExactly(1, 3);
        // 1번 줄이 지워지고 그 자리에 새 줄만 있음
        assertThat(ExperimentComparisonService.revisedRange(new int[] {0, -1, 2}, 1, 1))
                .containsExactly(1, 1);
        // 1번 줄이 지워지고 아무것도 없음
        assertThat(ExperimentComparisonService.revisedRange(new int[] {0, 2}, 1, 1))
                .isNull();
        // 문서를 통째로 바꿈: 남은 원래 줄이 없어 어느 줄이 근거를 고친 것인지 모른다
        assertThat(ExperimentComparisonService.revisedRange(new int[] {-1, -1, -1}, 1, 1))
                .isNull();
    }

    private Question question(Long id, String keyPhrases) {
        var question = mock(Question.class);
        when(question.getId()).thenReturn(id);
        when(question.getQuestionText()).thenReturn("Q" + id);
        when(question.getKeyPhrases()).thenReturn(keyPhrases);
        return question;
    }

    private void suggest(Question question, String originalText) {
        var suggestion = mock(RevisionSuggestion.class);
        when(suggestion.getQuestion()).thenReturn(question);
        when(suggestion.getOriginalText()).thenReturn(originalText);
        // 자리 번호를 저장하기 전 제안 (mock 은 Integer 에 0 을 돌려주므로 null 을 따로 준다)
        when(suggestion.getSourceLine()).thenReturn(null);
        when(suggestions.findByExperimentId(10L)).thenReturn(List.of(suggestion));
    }

    private void suggest(Question question, String originalText, String suggestedText) {
        var suggestion = suggestion(question, originalText, suggestedText);
        when(suggestions.findByExperimentId(10L)).thenReturn(List.of(suggestion));
    }

    private static RevisionSuggestion suggestion(Question question, String originalText, String suggestedText) {
        var suggestion = mock(RevisionSuggestion.class);
        when(suggestion.getQuestion()).thenReturn(question);
        when(suggestion.getOriginalText()).thenReturn(originalText);
        when(suggestion.getSuggestedText()).thenReturn(suggestedText);
        return suggestion;
    }

    /** 쪽마다 조항 하나인 설명서 (실험 때 PDF 쪽으로 만든 조항과 같다). 1쪽부터 */
    private void guidePages(Long experimentId, Long version, String... pages) {
        var guide = mock(Document.class);
        when(guide.getVersion()).thenReturn(version);
        when(guides.guideOf(experimentId)).thenReturn(Optional.of(guide));
        when(guides.textOf(guide)).thenReturn(String.join("\n", pages));
        List<Clause> clauses = new java.util.ArrayList<>();
        for (int p = 0; p < pages.length; p++) {
            clauses.add(Clause.builder()
                    .clauseNumber("p" + (p + 1))
                    .content(pages[p])
                    .startPage(p + 1)
                    .endPage(p + 1)
                    .sequence(p + 1)
                    .build());
        }
        when(guides.clausesOf(guide)).thenReturn(clauses);
    }

    private void answers(Question question, String correctText) {
        var correct = QuestionOption.builder()
                .question(question)
                .optionKey("A")
                .optionText(correctText)
                .correct(true)
                .build();
        when(options.findByQuestionIdInOrderByQuestionIdAscOptionKeyAsc(List.of(question.getId())))
                .thenReturn(List.of(correct));
        var right = response(question, GradingResult.CORRECT, "A");
        var wrong = response(question, GradingResult.INCORRECT, "B");
        when(responses.findByExperimentId(10L)).thenReturn(List.of(right, wrong));
        when(responses.findByExperimentId(20L)).thenReturn(List.of(right, right));
    }

    @Test
    void rejectsSameExperimentBeforeLoadingData() {
        assertError(10L, 10L, ErrorCode.INVALID_INPUT);
        verifyNoInteractions(experiments, responses, guides);
    }

    @Test
    void rejectsExperimentFromAnotherReview() {
        experiment(10L, 4L, 1, ExperimentStatus.COMPLETED);
        assertError(10L, 20L, ErrorCode.NOT_FOUND);
        verifyNoInteractions(responses, guides);
    }

    @Test
    void rejectsUnfinishedTarget() {
        experiment(10L, 3L, 1, ExperimentStatus.COMPLETED);
        experiment(20L, 3L, 2, ExperimentStatus.RUNNING);
        assertError(10L, 20L, ErrorCode.COMPARISON_NOT_AVAILABLE);
        verifyNoInteractions(responses, guides);
    }

    @Test
    void rejectsReverseRoundOrder() {
        experiment(10L, 3L, 2, ExperimentStatus.COMPLETED);
        experiment(20L, 3L, 1, ExperimentStatus.COMPLETED);
        assertError(10L, 20L, ErrorCode.INVALID_INPUT);
        verifyNoInteractions(responses, guides);
    }

    private void assertError(Long baseline, Long target, ErrorCode code) {
        assertThatThrownBy(() -> service.compare(7L, 3L, baseline, target))
                .isInstanceOfSatisfying(
                        BusinessException.class,
                        error -> assertThat(error.getErrorCode()).isEqualTo(code));
    }

    private void experiment(Long id, Long reviewId, int round, ExperimentStatus status) {
        var experiment = mock(Experiment.class);
        var review = mock(Review.class);
        when(review.getId()).thenReturn(reviewId);
        when(experiment.getReview()).thenReturn(review);
        when(experiment.getId()).thenReturn(id);
        when(experiment.getRoundNumber()).thenReturn(round);
        when(experiment.getStatus()).thenReturn(status);
        when(experiments.findById(id)).thenReturn(Optional.of(experiment));
    }

    private void guide(Long experimentId, Long version, String text) {
        var guide = mock(Document.class);
        when(guide.getVersion()).thenReturn(version);
        when(guides.guideOf(experimentId)).thenReturn(Optional.of(guide));
        when(guides.textOf(guide)).thenReturn(text);
    }

    private ExperimentResponse response(Question question, GradingResult grade, String selected) {
        var response = mock(ExperimentResponse.class);
        when(response.getQuestion()).thenReturn(question);
        when(response.getGradingResult()).thenReturn(grade);
        when(response.getSelectedOption()).thenReturn(selected);
        return response;
    }
}
