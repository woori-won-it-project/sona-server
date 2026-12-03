package com.sona.api.revision.application;

import com.sona.api.document.domain.Clause;
import com.sona.api.document.domain.ClauseRepository;
import com.sona.api.document.domain.Document;
import com.sona.api.experiment.api.ExperimentReportResponse;
import com.sona.api.experiment.api.ExperimentReportResponse.Causes;
import com.sona.api.experiment.api.ExperimentReportResponse.QuestionReport;
import com.sona.api.experiment.application.ExperimentReportService;
import com.sona.api.experiment.application.GuideTextReader;
import com.sona.api.experiment.application.ReportCalculator.Level;
import com.sona.api.experiment.domain.ExperimentRepository;
import com.sona.api.global.error.BusinessException;
import com.sona.api.global.error.ErrorCode;
import com.sona.api.global.llm.LlmCallException;
import com.sona.api.persona.domain.FinancialLiteracy;
import com.sona.api.persona.engine.ContentUnit;
import com.sona.api.persona.engine.SentenceSplitter;
import com.sona.api.question.domain.Question;
import com.sona.api.question.domain.QuestionEvidence;
import com.sona.api.question.domain.QuestionEvidenceRepository;
import com.sona.api.question.domain.QuestionRepository;
import com.sona.api.revision.ai.RevisionAi;
import com.sona.api.revision.ai.RevisionAi.Draft;
import com.sona.api.revision.ai.RevisionAi.RevisionInput;
import com.sona.api.revision.api.RevisionDetailResponse;
import com.sona.api.revision.api.RevisionDetailResponse.Generation;
import com.sona.api.revision.api.RevisionDetailResponse.Source;
import com.sona.api.revision.api.RevisionDetailResponse.Suggestion;
import com.sona.api.revision.api.RevisionJobResponse;
import com.sona.api.revision.api.RevisionListResponse;
import com.sona.api.revision.domain.ChangeType;
import com.sona.api.revision.domain.RevisionJobState;
import com.sona.api.revision.domain.RevisionSuggestion;
import com.sona.api.revision.domain.RevisionSuggestionRepository;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 09 AI 수정 제안 (이슈 #56). 문항 하나마다 정답 근거 문장 하나를 고쳐 쓴 제안을 만든다. 원본 문서는 바꾸지 않는다.
 * 담당자가 제안을 참고해 직접 고친 PDF 를 10 에서 올린다. 수정 규칙은 SPEC 7.6, 코드 검사는 {@link RevisionChecker}.
 *
 * <p>리포트와 같은 계산(정답률·원인·근거 문장)을 쓰려고 {@link ExperimentReportService} 를 그대로 부른다. 소유자·완료 확인도 거기서 한다.
 * 읽기는 한 트랜잭션에서 끝내고, AI 호출 동안은 트랜잭션을 잡지 않는다.
 *
 * <p>만들기는 비동기다 (이슈 #114). POST 는 바로 알 수 있는 오류(소유자·완료·문항·근거 문장)만 검사하고 작업을 넣은 뒤 202.
 * 작업은 {@link RevisionJobRunner} 가 {@link #generate} → {@link #save} 로 실행하고, 상세 GET 의 generation 으로 진행을 본다.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RevisionSuggestionService implements RevisionWork<RevisionSuggestionService.Generated> {

    /** 코드 검사에 걸리면 다시 만드는 최대 횟수 */
    static final int MAX_ATTEMPTS = 3;

    /** 규칙 9: 경고 줄은 문서 전체에서 중·하가 가장 많이 틀린 이 수의 문항에만 */
    static final int WARNING_LIMIT = 3;

    private final ExperimentReportService reportService;
    private final GuideTextReader guideTextReader;
    private final ClauseRepository clauseRepository;
    private final QuestionRepository questionRepository;
    private final QuestionEvidenceRepository evidenceRepository;
    private final ExperimentRepository experimentRepository;
    private final RevisionSuggestionRepository suggestionRepository;
    private final RevisionAi ai;
    private final TransactionTemplate transactionTemplate;
    private final RevisionJobs jobs;
    private final ApplicationEventPublisher events;

    /**
     * 실험 하나에서 한 번 읽어 두는 값. 트랜잭션 안에서 다 읽어 두고 밖에서 쓴다 (AI 호출 동안 DB 연결을 잡지 않으려고)
     *
     * @param guide 저장할 때 외래 키로만 쓰는 참조. 필드는 guideInfo 로 읽는다
     */
    private record Context(
            ExperimentReportResponse report,
            Document guide,
            GuideInfo guideInfo,
            List<String> sentences,
            Set<Long> warningQuestionIds,
            Map<Long, RevisionSuggestion> saved) {}

    private record GuideInfo(Long id, String filename, Long version) {}

    /** 작업이 만든 제안 (저장 전). guide 는 외래 키로만 쓴다 */
    record Generated(
            Document guide,
            Integer page,
            String originalText,
            String revised,
            String reason,
            ChangeType changeType,
            String notes) {}

    public RevisionListResponse list(Long memberId, Long experimentId) {
        Context ctx = context(memberId, experimentId);
        Map<Long, RevisionJobState> states = jobs.states(experimentId);
        List<RevisionListResponse.Item> items = ctx.report().questions().stream()
                .map(q -> {
                    RevisionSuggestion s = ctx.saved().get(q.questionId());
                    return new RevisionListResponse.Item(
                            q.questionId(),
                            q.number(),
                            q.title(),
                            q.questionText(),
                            q.level(),
                            q.accuracy(),
                            q.level() != Level.GOOD,
                            q.evidence() != null || savedGuideQuote(q.questionId()) != null,
                            ctx.warningQuestionIds().contains(q.questionId()),
                            s != null,
                            s == null ? null : s.getChangeType(),
                            states.get(q.questionId()));
                })
                .toList();
        return new RevisionListResponse(experimentId, ctx.report().summary().personaCount(), items);
    }

    public RevisionDetailResponse detail(Long memberId, Long experimentId, Long questionId) {
        Context ctx = context(memberId, experimentId);
        QuestionReport q = question(ctx, questionId);
        return detail(
                ctx,
                q,
                source(ctx, q, keyPhrases(questionId)),
                ctx.saved().get(questionId),
                generation(experimentId, questionId));
    }

    /**
     * 제안 만들기를 접수한다 (다시 만들기 포함). 바로 알 수 있는 오류는 여기서 던진다: 소유자·완료(REPORT_NOT_READY)·문항(NOT_FOUND)·근거
     * 문장(REVISION_SOURCE_UNAVAILABLE). 같은 문항에 진행 중 작업이 있으면 새로 넣지 않고 그 작업을 돌려준다 (버튼 두 번, 이슈 #98)
     */
    public RevisionJobResponse submit(Long memberId, Long experimentId, Long questionId) {
        Context ctx = context(memberId, experimentId);
        QuestionReport q = question(ctx, questionId);
        if (source(ctx, q, keyPhrases(questionId)) == null) {
            throw new BusinessException(ErrorCode.REVISION_SOURCE_UNAVAILABLE);
        }
        UUID jobId = UUID.randomUUID();
        RevisionJobs.Status existing;
        try {
            existing = transactionTemplate.execute(status -> {
                var current = jobs.status(experimentId, questionId);
                if (current.isPresent() && current.get().state().active()) {
                    return current.get();
                }
                jobs.insert(jobId, experimentId, questionId, memberId);
                return null;
            });
        } catch (DuplicateKeyException race) {
            // 동시에 들어온 다른 요청이 먼저 넣었다
            existing = jobs.status(experimentId, questionId).orElseThrow(() -> race);
        }
        if (existing != null) {
            return new RevisionJobResponse(existing.jobId(), questionId, existing.state());
        }
        events.publishEvent(new RevisionJobRequested(jobId));
        return new RevisionJobResponse(jobId, questionId, RevisionJobState.PENDING);
    }

    /** 작업 실행: 읽고 AI 로 만들고 코드로 검사한다 (트랜잭션 없이). 저장은 {@link #save} */
    @Override
    public Generated generate(RevisionJobs.Job job) {
        Long experimentId = job.experimentId();
        Long questionId = job.questionId();
        Context ctx = context(job.memberId(), experimentId);
        QuestionReport q = question(ctx, questionId);
        List<String> keyPhrases = keyPhrases(questionId);
        Source source = source(ctx, q, keyPhrases);
        if (source == null) {
            throw new BusinessException(ErrorCode.REVISION_SOURCE_UNAVAILABLE);
        }
        boolean warningAllowed = ctx.warningQuestionIds().contains(questionId);
        RevisionInput input = new RevisionInput(
                q.questionText(),
                q.correctAnswer(),
                source.text(),
                source.before(),
                source.after(),
                source.aside(),
                source.readCount(),
                ctx.report().summary().personaCount(),
                misreads(q),
                keyPhrases,
                warningAllowed);

        Draft draft = draft(input, experimentId, questionId);
        String notes = draft.changes() == null ? null : String.join("\n", draft.changes());
        return new Generated(
                ctx.guide(),
                source.page(),
                source.text(),
                draft.revised().strip(),
                draft.reason(),
                draft.changeType(),
                notes);
    }

    /** 작업 완료와 같은 트랜잭션에서 저장한다. 이미 있으면 새 내용으로 바꾼다 (실험 x 질문에 하나) */
    @Override
    public void save(RevisionJobs.Job job, Generated g) {
        var saved = suggestionRepository.findByExperimentIdAndQuestionId(job.experimentId(), job.questionId());
        if (saved.isPresent()) {
            saved.get().replace(g.page(), g.originalText(), g.revised(), g.reason(), g.changeType(), g.notes());
            suggestionRepository.save(saved.get());
            return;
        }
        suggestionRepository.save(RevisionSuggestion.builder()
                .document(g.guide())
                .question(questionRepository.getReferenceById(job.questionId()))
                .experiment(experimentRepository.getReferenceById(job.experimentId()))
                .sourcePage(g.page())
                .originalText(g.originalText())
                .suggestedText(g.revised())
                .revisionReason(g.reason())
                .changeType(g.changeType())
                .changeNotes(g.notes())
                .build());
    }

    private Generation generation(Long experimentId, Long questionId) {
        return jobs.status(experimentId, questionId)
                .map(j -> new Generation(j.jobId(), j.state(), j.failureCode()))
                .orElse(null);
    }

    /** AI 에게 받고 코드로 검사한다. 걸리면 문제를 알려 주고 다시 만든다 */
    private Draft draft(RevisionInput input, Long experimentId, Long questionId) {
        List<String> problems = List.of();
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            Draft draft;
            try {
                draft = ai.suggest(input, problems);
            } catch (LlmCallException e) {
                log.warn("수정 제안 AI 호출 실패 experiment={} question={}: {}", experimentId, questionId, e.getMessage());
                throw new BusinessException(ErrorCode.AI_CALL_FAILED);
            }
            problems = RevisionChecker.problems(
                    input.original(), draft.revised(), input.keyPhrases(), input.warningAllowed());
            if (problems.isEmpty()) {
                return draft;
            }
            log.info("수정안 거절 experiment={} question={} attempt={}: {}", experimentId, questionId, attempt, problems);
        }
        throw new BusinessException(ErrorCode.REVISION_GENERATION_FAILED);
    }

    private Context context(Long memberId, Long experimentId) {
        return transactionTemplate.execute(status -> {
            ExperimentReportResponse report = reportService.report(memberId, experimentId);
            Document guide = guideTextReader.guideOf(experimentId).orElse(null);
            GuideInfo info = guide == null
                    ? null
                    : new GuideInfo(guide.getId(), guide.getOriginalFilename(), guide.getVersion());
            List<String> sentences = guide == null ? List.of() : SentenceSplitter.split(guideTextReader.textOf(guide));
            Map<Long, RevisionSuggestion> saved = suggestionRepository.findByExperimentId(experimentId).stream()
                    .collect(Collectors.toMap(s -> s.getQuestion().getId(), Function.identity()));
            return new Context(report, guide, info, sentences, warningQuestionIds(report.questions()), saved);
        });
    }

    /** 규칙 9: 고칠 문항(위험·주의) 중 금융지식 중·하 정답률이 가장 낮은 3개 */
    static Set<Long> warningQuestionIds(List<QuestionReport> questions) {
        return questions.stream()
                .filter(q -> q.level() != Level.GOOD)
                .sorted(Comparator.comparingDouble(RevisionSuggestionService::middleLowAccuracy)
                        .thenComparingInt(QuestionReport::number))
                .limit(WARNING_LIMIT)
                .map(QuestionReport::questionId)
                .collect(Collectors.toSet());
    }

    private static double middleLowAccuracy(QuestionReport q) {
        Map<FinancialLiteracy, Double> by = q.accuracyByLiteracy();
        return Arrays.asList(by.get(FinancialLiteracy.MEDIUM), by.get(FinancialLiteracy.LOW)).stream()
                .filter(Objects::nonNull)
                .mapToDouble(Double::doubleValue)
                .average()
                .orElse(q.accuracy());
    }

    private static QuestionReport question(Context ctx, Long questionId) {
        return ctx.report().questions().stream()
                .filter(q -> q.questionId().equals(questionId))
                .findFirst()
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
    }

    private List<String> keyPhrases(Long questionId) {
        String raw = questionRepository
                .findById(questionId)
                .map(Question::getKeyPhrases)
                .orElse(null);
        return raw == null || raw.isBlank()
                ? List.of()
                : Arrays.stream(raw.split("\n")).filter(s -> !s.isBlank()).toList();
    }

    /** 문항 생성 때 저장한 상품설명서 근거 문장 머리말 ({@code ReviewQuestionAnalysisService}) */
    static final String GUIDE_EVIDENCE_PREFIX = "[상품설명서 근거]";

    /** 문항 생성 때 저장한 상품설명서 근거 (글자 그대로 옮긴 발췌). 없으면 null */
    private QuestionEvidence savedGuideQuote(Long questionId) {
        return evidenceRepository.findByQuestionIdIn(List.of(questionId)).stream()
                .filter(e -> e.getEvidenceText() != null && e.getEvidenceText().startsWith(GUIDE_EVIDENCE_PREFIX))
                .findFirst()
                .orElse(null);
    }

    /**
     * 리포트의 근거 문장에 앞뒤 문장과 쪽 번호를 붙인다. 리포트가 설명서 글에서 근거를 못 찾았으면 문항 생성 때 저장한 상품설명서 발췌를 쓴다 (이슈
     * #129). 둘 다 없으면 null
     */
    private Source source(Context ctx, QuestionReport q, List<String> keyPhrases) {
        if (ctx.guideInfo() == null) {
            return null;
        }
        if (q.evidence() == null) {
            QuestionEvidence saved = savedGuideQuote(q.questionId());
            if (saved == null) {
                return null;
            }
            String quote = saved.getEvidenceText()
                    .substring(GUIDE_EVIDENCE_PREFIX.length())
                    .strip()
                    .replaceAll("\\s*\\R\\s*", " ");
            return new Source(
                    ctx.guideInfo().id(),
                    ctx.guideInfo().filename(),
                    ctx.guideInfo().version(),
                    saved.getSourcePage(),
                    quote,
                    false,
                    null,
                    "",
                    "");
        }
        String text = q.evidence().text();
        List<String> sentences = ctx.sentences();
        ContentUnit unit = ContentUnit.of("evidence", keyPhrases, sentences);
        int first = unit.anchor();
        for (int i = 0; first < 0 && i < sentences.size(); i++) {
            if (unit.appearsIn(sentences.get(i))) {
                first = i;
                break;
            }
        }
        String before = "";
        String after = "";
        Integer page = null;
        if (first >= 0) {
            // 리포트가 앞줄을 이어 온전한 문장을 만들었으면 그 줄들도 건너뛴다 (이슈 #129)
            int prev = first - 1;
            while (prev >= 0 && text.contains(sentences.get(prev))) {
                prev--;
            }
            before = prev >= 0 ? sentences.get(prev) : "";
            int next = first + 1;
            // 리포트가 괄호 문장을 이어 붙였으면 그 문장들은 건너뛴다
            while (next < sentences.size() && text.contains(sentences.get(next))) {
                next++;
            }
            after = next < sentences.size() ? sentences.get(next) : "";
            page = page(ctx.guideInfo().id(), sentences.get(first));
        }
        return new Source(
                ctx.guideInfo().id(),
                ctx.guideInfo().filename(),
                ctx.guideInfo().version(),
                page,
                text,
                q.evidence().aside(),
                q.evidence().readCount(),
                before,
                after);
    }

    private Integer page(Long guideId, String sentence) {
        String needle = sentence.replaceAll("\\s+", "");
        return clauseRepository.findByDocumentIdOrderBySequenceAsc(guideId).stream()
                .filter(c -> c.getContent().replaceAll("\\s+", "").contains(needle))
                .map(Clause::getStartPage)
                .findFirst()
                .orElse(null);
    }

    /** AI 에게 줄 오해 정리: 정답률, 고른 보기, 틀린 원인 */
    static String misreads(QuestionReport q) {
        Map<FinancialLiteracy, Double> by = q.accuracyByLiteracy();
        String literacy = Arrays.stream(FinancialLiteracy.values())
                .filter(by::containsKey)
                .map(l -> label(l) + " " + Math.round(by.get(l)) + "%")
                .collect(Collectors.joining(" · "));
        String picks = q.options().stream()
                .map(o ->
                        o.text() + (o.correct() ? "(정답)" : o.critical() ? "(보장을 더 크게 믿음)" : "") + " " + o.count() + "명")
                .collect(Collectors.joining(", "));
        Causes c = q.causes();
        return "- 정답률 " + Math.round(q.accuracy()) + "%" + (literacy.isEmpty() ? "" : " (금융지식 " + literacy + ")")
                + "\n- 고른 보기: " + picks
                + "\n- 틀린 원인: 근거 문장을 못 봄 " + c.notSeen() + "명 · 봤지만 기억 못 함 " + c.notRemembered()
                + "명 · 기억했는데 틀림 " + c.rememberedButWrong() + "명";
    }

    private static String label(FinancialLiteracy l) {
        return switch (l) {
            case HIGH -> "상";
            case MEDIUM -> "중";
            case LOW -> "하";
        };
    }

    private static RevisionDetailResponse detail(
            Context ctx, QuestionReport q, Source source, RevisionSuggestion s, Generation generation) {
        Suggestion suggestion = s == null
                ? null
                : new Suggestion(
                        s.getId(),
                        s.getOriginalText(),
                        s.getSuggestedText(),
                        s.getRevisionReason(),
                        s.getChangeType(),
                        s.getChangeNotes() == null || s.getChangeNotes().isBlank()
                                ? List.of()
                                : List.of(s.getChangeNotes().split("\n")),
                        s.getCreatedAt());
        return new RevisionDetailResponse(
                ctx.report().experimentId(),
                q.questionId(),
                q.number(),
                q.title(),
                q.questionText(),
                q.correctAnswer(),
                q.level(),
                q.accuracy(),
                q.causes(),
                ctx.report().summary().personaCount(),
                ctx.warningQuestionIds().contains(q.questionId()),
                source,
                suggestion,
                generation);
    }
}
