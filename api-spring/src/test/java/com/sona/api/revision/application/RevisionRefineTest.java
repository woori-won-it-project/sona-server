package com.sona.api.revision.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.sona.api.document.domain.ClauseRepository;
import com.sona.api.document.domain.Document;
import com.sona.api.experiment.api.ExperimentReportResponse;
import com.sona.api.experiment.api.ExperimentReportResponse.Causes;
import com.sona.api.experiment.api.ExperimentReportResponse.Evidence;
import com.sona.api.experiment.api.ExperimentReportResponse.OptionCount;
import com.sona.api.experiment.api.ExperimentReportResponse.QuestionReport;
import com.sona.api.experiment.api.ExperimentReportResponse.Summary;
import com.sona.api.experiment.application.ExperimentReportService;
import com.sona.api.experiment.application.GuideTextReader;
import com.sona.api.experiment.application.ReportCalculator.Level;
import com.sona.api.experiment.domain.Experiment;
import com.sona.api.experiment.domain.ExperimentRepository;
import com.sona.api.global.llm.LlmMetrics;
import com.sona.api.persona.domain.FinancialLiteracy;
import com.sona.api.question.domain.Question;
import com.sona.api.question.domain.QuestionEvidence;
import com.sona.api.question.domain.QuestionEvidenceRepository;
import com.sona.api.question.domain.QuestionRepository;
import com.sona.api.revision.ai.MockRevisionAi;
import com.sona.api.revision.ai.RevisionAi;
import com.sona.api.revision.ai.RevisionAi.Draft;
import com.sona.api.revision.ai.RevisionAi.Previous;
import com.sona.api.revision.ai.RevisionAi.RevisionInput;
import com.sona.api.revision.domain.ChangeType;
import com.sona.api.revision.domain.RevisionSuggestion;
import com.sona.api.revision.domain.RevisionSuggestionRepository;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 재실험(v2) 수정 제안은 이전 회차 제안이 반영된 글을 기준으로 한 번 더 다듬는다 (이슈 #236) */
class RevisionRefineTest {

    private final ExperimentReportService reports = mock(ExperimentReportService.class);
    private final GuideTextReader guides = mock(GuideTextReader.class);
    private final QuestionRepository questions = mock(QuestionRepository.class);
    private final QuestionEvidenceRepository evidence = mock(QuestionEvidenceRepository.class);
    private final ExperimentRepository experiments = mock(ExperimentRepository.class);
    private final RevisionSuggestionRepository suggestions = mock(RevisionSuggestionRepository.class);
    private final RevisionAi ai = mock(RevisionAi.class);
    private final RevisionSuggestionService service = new RevisionSuggestionService(
            reports,
            guides,
            mock(ClauseRepository.class),
            questions,
            evidence,
            experiments,
            suggestions,
            ai,
            new TransactionTemplate(mock(PlatformTransactionManager.class)),
            mock(RevisionJobs.class),
            mock(ApplicationEventPublisher.class));

    // 표 칸 근거: v1 제안은 표를 그대로 두고 아래에 주) 한 줄을 붙였다
    private static final String TABLE = "지급금액: 특약 보험가입금액의 50% (다만, 계약일로부터 1년 미만에 지급사유 발생시 특약 보험가입금액의 25%를지급함)";
    private static final String KEY = "계약일로부터 1년 미만에 지급사유 발생시 특약 보험가입금액의 25%를지급함";
    private static final String OLD_NOTE = "주) 암중환자실치료비: 계약일부터 1년이 안 돼 중환자실 치료를 받으면 특약 보험가입금액의 25%를 받습니다.";
    private static final String NEW_NOTE =
            "주) 암중환자실치료비: 중환자실 치료를 받은 날이 계약일부터 1년 안이라면, 받는 돈은 특약 보험가입금액의 25%입니다. 50%는 1년이 지난 뒤의 금액입니다.";

    @Test
    void 표_칸이면_이전_주를_새_주로_바꾸고_같거나_숫자가_빠지면_다시_만든다() {
        report(new Evidence(TABLE, false, 57), "암중환자실 치료를 1년 안에 받으면 얼마를 받나요?", "25%");
        guideText(String.join(
                "\n", "■ 급부명: 암중환자실치료비", "지급사유: 피보험자가 암으로 진단확정 되고 중환자실 치료를 받았을 때", TABLE, OLD_NOTE, "■ 급부명: 암수술비"));
        keyPhrase(KEY);
        previousRound(TABLE + "\n" + OLD_NOTE);
        when(ai.suggest(any(), anyList()))
                .thenReturn(draft(OLD_NOTE), draft("주) 암중환자실치료비: 가입 첫해에 중환자실 치료를 받으면 전액을 받지 못합니다."), draft(NEW_NOTE));

        var generated = service.generate(job());

        assertThat(generated.originalText()).isEqualTo(TABLE + "\n" + OLD_NOTE);
        assertThat(generated.revised()).isEqualTo(TABLE + "\n" + NEW_NOTE);
        var input = ArgumentCaptor.forClass(RevisionInput.class);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<String>> feedback = ArgumentCaptor.forClass(List.class);
        verify(ai, times(3)).suggest(input.capture(), feedback.capture());
        RevisionInput first = input.getAllValues().getFirst();
        assertThat(first.tableCell()).isTrue();
        assertThat(first.original()).isEqualTo(TABLE);
        assertThat(first.previous()).isEqualTo(new Previous(OLD_NOTE, true));
        // 다시 다듬을 이전 주)를 '고치지 마세요' 뒤 문장으로 보여 주지 않는다
        assertThat(first.after()).isEmpty();
        assertThat(feedback.getAllValues().get(1)).anyMatch(p -> p.contains("이전 회차 제안과 거의 같습니다"));
        assertThat(feedback.getAllValues().get(2)).anyMatch(p -> p.contains("이전 회차 제안에 있던 숫자") && p.contains("25%"));
    }

    private static final String PRIOR = "⚠️ 꼭 확인하세요: 가입하고 90일이 지나야 보장이 시작됩니다.\n90일 안에 생긴 일은 보험금을 받지 못합니다.";
    private static final String REFINED =
            "⚠️ 꼭 확인하세요: 가입한 날부터 90일 동안은 보장이 없습니다.\n이 기간에 병원에 가도 보험금이 나오지 않으니, 90일이 지난 뒤부터 보장된다고 기억하세요.";

    @Test
    void 본문이면_반영된_이전_제안_전체를_다시_다듬는다() {
        report(null, "보장은 언제 시작되나요?", "90일 뒤");
        // PDF 로 옮기면서 경고 그림 글자와 줄바꿈이 달라져도 반영된 것으로 본다
        guideText("보장 안내\n꼭 확인하세요: 가입하고 90일이 지나야 보장이 시작됩니다. 90일 안에 생긴 일은 보험금을 받지 못합니다.\n갱신할 때 보험료가 오를 수 있습니다.");
        quote("가입 후 90일이 지난 날부터 보장합니다.");
        previousRound(PRIOR);
        when(ai.suggest(any(), anyList()))
                .thenReturn(
                        draft(PRIOR), draft("⚠️ 꼭 확인하세요: 기다리는 기간이 있습니다.\n그 기간 안에 생긴 일은 보험금을 받지 못합니다."), draft(REFINED));

        var generated = service.generate(job());

        assertThat(generated.originalText()).isEqualTo(PRIOR);
        assertThat(generated.revised()).isEqualTo(REFINED);
        var input = ArgumentCaptor.forClass(RevisionInput.class);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<String>> feedback = ArgumentCaptor.forClass(List.class);
        verify(ai, times(3)).suggest(input.capture(), feedback.capture());
        assertThat(input.getValue().original()).isEqualTo(PRIOR);
        assertThat(input.getValue().previous()).isEqualTo(new Previous(PRIOR, true));
        assertThat(feedback.getAllValues().get(1))
                .anyMatch(p -> p.contains("원문과 똑같습니다"))
                .anyMatch(p -> p.contains("이전 회차 제안과 거의 같습니다"));
        assertThat(feedback.getAllValues().get(2)).anyMatch(p -> p.contains("사라진 숫자"));
    }

    @Test
    void 첫_실험이면_이전_제안을_넘기지_않는다() {
        report(null, "보장은 언제 시작되나요?", "90일 뒤");
        guideText("가입 후 90일이 지난 날부터 보장합니다.");
        quote("가입 후 90일이 지난 날부터 보장합니다.");
        when(ai.suggest(any(), anyList())).thenReturn(draft("가입하고 90일이 지난 날부터 보장이 시작됩니다."));

        var generated = service.generate(job());

        assertThat(generated.originalText()).isEqualTo("가입 후 90일이 지난 날부터 보장합니다.");
        var input = ArgumentCaptor.forClass(RevisionInput.class);
        verify(ai).suggest(input.capture(), anyList());
        assertThat(input.getValue().previous()).isNull();
    }

    @Test
    void 이전_제안을_문서에서_못_찾으면_참고로만_넘긴다() {
        var prior = RevisionSuggestionService.prior(PRIOR, "담당자가 다르게 고친 글입니다.", "근거 글", false);

        assertThat(prior.applied()).isFalse();
        assertThat(prior.block()).isEqualTo("근거 글");
        assertThat(RevisionSuggestionService.outside("근거 앞 문장", prior)).isEqualTo("근거 앞 문장");
        // 표 칸인데 이전 제안에 주)가 없으면 다듬을 것이 없다
        assertThat(RevisionSuggestionService.prior(TABLE, TABLE, TABLE, true)).isNull();
    }

    @Test
    void 이전_제안과_닮은_정도를_잰다() {
        assertThat(RevisionChecker.similarity(OLD_NOTE, OLD_NOTE)).isEqualTo(1.0);
        assertThat(RevisionChecker.similarity(PRIOR, PRIOR.replace("⚠️ ", "").replace("\n", " ")))
                .isEqualTo(1.0);
        assertThat(RevisionChecker.previousProblems(OLD_NOTE, NEW_NOTE, true)).isEmpty();
        assertThat(RevisionChecker.previousProblems(OLD_NOTE, OLD_NOTE.replace("받습니다", "받아요"), true))
                .singleElement()
                .asString()
                .contains("거의 같습니다");
        // 문서에 반영되지 않은 이전 제안이면 숫자는 따지지 않는다
        assertThat(RevisionChecker.previousProblems(OLD_NOTE, "주) 암중환자실치료비: 첫해에는 일부만 받습니다.", false))
                .isEmpty();
    }

    @Test
    void 모의_AI_도_이전_제안을_다르게_다듬어_검사를_통과한다() {
        var mockAi = new MockRevisionAi(mock(LlmMetrics.class));
        var table = new RevisionInput(
                "q",
                "25%",
                TABLE,
                "",
                "",
                false,
                57,
                81,
                "",
                List.of(KEY),
                false,
                true,
                "암중환자실치료비",
                new Previous(OLD_NOTE, true));
        var notes = RevisionSuggestionService.tableNotes(
                mockAi.suggest(table, List.of()).revised());
        assertThat(RevisionSuggestionService.tableNoteProblems(TABLE, notes, "암중환자실치료비", List.of(KEY)))
                .isEmpty();
        assertThat(RevisionChecker.previousProblems(OLD_NOTE, String.join("\n", notes), true))
                .isEmpty();

        var body = new RevisionInput(
                "q", "90일", PRIOR, "", "", false, 57, 81, "", List.of(), true, false, "", new Previous(PRIOR, true));
        String revised = mockAi.suggest(body, List.of()).revised();
        assertThat(RevisionSuggestionService.sentenceProblems(PRIOR, revised)).isEmpty();
        assertThat(RevisionChecker.problems(PRIOR, revised, List.of(), true)).isEmpty();
        assertThat(RevisionChecker.previousProblems(PRIOR, revised, true)).isEmpty();
    }

    private static Draft draft(String revised) {
        return new Draft(revised, ChangeType.REWORD, "이유", List.of("바꾼 점"));
    }

    private void report(Evidence ev, String questionText, String answer) {
        var question = new QuestionReport(
                30L,
                1,
                "제목",
                questionText,
                answer,
                null,
                Level.RISK,
                40,
                2,
                3,
                0,
                0,
                List.of(new OptionCount("A", answer, true, false, 2), new OptionCount("B", "50%", false, true, 3)),
                Map.of(FinancialLiteracy.LOW, 30.0),
                new Causes(3, 1, 1, 1),
                ev);
        when(reports.report(7L, 10L))
                .thenReturn(new ExperimentReportResponse(
                        10L, 3L, 2, null, new Summary(5, 1, 40, 1, 0), List.of(question), List.of()));
    }

    private void guideText(String text) {
        var guide = mock(Document.class);
        when(guide.getId()).thenReturn(6L);
        when(guide.getVersion()).thenReturn(2L);
        when(guide.getOriginalFilename()).thenReturn("guide-v2.pdf");
        when(guides.guideOf(10L)).thenReturn(Optional.of(guide));
        when(guides.textOf(guide)).thenReturn(text);
    }

    private void keyPhrase(String phrase) {
        var question = Question.builder().questionText("q").build();
        question.assignKeyPhrases(phrase);
        when(questions.findById(30L)).thenReturn(Optional.of(question));
    }

    private void quote(String text) {
        var quote = QuestionEvidence.builder()
                .evidenceText(RevisionSuggestionService.GUIDE_EVIDENCE_PREFIX + "\n" + text)
                .sourcePage(3)
                .build();
        when(evidence.findByQuestionIdIn(List.of(30L))).thenReturn(List.of(quote));
    }

    /** 이번 실험(10)은 실험 9의 재실험이고, 실험 9에서 같은 문항(30)으로 만든 제안이 있다 */
    private void previousRound(String suggested) {
        var parent = mock(Experiment.class);
        when(parent.getId()).thenReturn(9L);
        var current = mock(Experiment.class);
        when(current.getParentExperiment()).thenReturn(parent);
        when(experiments.findById(10L)).thenReturn(Optional.of(current));
        var previous = RevisionSuggestion.builder()
                .originalText("이전 원문")
                .suggestedText(suggested)
                .changeType(ChangeType.REWORD)
                .build();
        when(suggestions.findByExperimentIdAndQuestionId(9L, 30L)).thenReturn(Optional.of(previous));
    }

    private static RevisionJobs.Job job() {
        return new RevisionJobs.Job(UUID.randomUUID(), 10L, 30L, 7L, UUID.randomUUID(), 1);
    }
}
