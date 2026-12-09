package com.sona.api.revision.application;

import com.sona.api.document.application.TableText;
import com.sona.api.document.domain.Clause;
import com.sona.api.document.domain.ClauseRepository;
import com.sona.api.document.domain.Document;
import com.sona.api.experiment.api.ExperimentReportResponse;
import com.sona.api.experiment.api.ExperimentReportResponse.Causes;
import com.sona.api.experiment.api.ExperimentReportResponse.QuestionReport;
import com.sona.api.experiment.application.ExperimentReportService;
import com.sona.api.experiment.application.GuideTextReader;
import com.sona.api.experiment.application.ReportCalculator.Level;
import com.sona.api.experiment.domain.Experiment;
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
import com.sona.api.revision.ai.RevisionAi.Previous;
import com.sona.api.revision.ai.RevisionAi.RevisionInput;
import com.sona.api.revision.api.RevisionBulkRequest;
import com.sona.api.revision.api.RevisionBulkResponse;
import com.sona.api.revision.api.RevisionBulkResponse.Outcome;
import com.sona.api.revision.api.RevisionDetailResponse;
import com.sona.api.revision.api.RevisionDetailResponse.Generation;
import com.sona.api.revision.api.RevisionDetailResponse.Misread;
import com.sona.api.revision.api.RevisionDetailResponse.Source;
import com.sona.api.revision.api.RevisionDetailResponse.Suggestion;
import com.sona.api.revision.api.RevisionJobResponse;
import com.sona.api.revision.api.RevisionListResponse;
import com.sona.api.revision.domain.ChangeType;
import com.sona.api.revision.domain.RevisionJobState;
import com.sona.api.revision.domain.RevisionSuggestion;
import com.sona.api.revision.domain.RevisionSuggestionRepository;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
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
    static final int WARNING_LIMIT = 1;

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
            Set<Long> warningQuestionIds) {}

    private record GuideInfo(Long id, String filename, Long version) {}

    /** 작업이 만든 제안 (저장 전). guide 는 외래 키로만 쓴다 */
    record Generated(
            Document guide,
            Integer page,
            Integer line,
            String originalText,
            String revised,
            String reason,
            ChangeType changeType,
            String notes) {}

    public RevisionListResponse list(Long memberId, Long experimentId) {
        Context ctx = context(memberId, experimentId);
        Map<Long, RevisionJobState> states = jobs.states(experimentId);
        Map<Long, RevisionSuggestion> saved =
                transactionTemplate.execute(status -> suggestionRepository.findByExperimentId(experimentId).stream()
                        .collect(Collectors.toMap(s -> s.getQuestion().getId(), Function.identity())));
        List<RevisionListResponse.Item> items = ctx.report().questions().stream()
                .map(q -> {
                    RevisionSuggestion s = saved.get(q.questionId());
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
        // 완료 상태를 읽은 뒤 제안을 조회해야 완료 커밋과 겹친 GET에도 저장 결과가 포함된다.
        Generation generation = generation(experimentId, questionId);
        RevisionSuggestion saved = suggestionRepository
                .findByExperimentIdAndQuestionId(experimentId, questionId)
                .orElse(null);
        return detail(ctx, q, source(ctx, q, keyPhrases(questionId)), saved, generation);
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
        var observed = jobs.status(experimentId, questionId);
        UUID jobId = UUID.randomUUID();
        var result = transactionTemplate.execute(status -> {
            lockQuestion(questionId);
            var current = jobs.status(experimentId, questionId);
            // 접수를 기다리는 동안 같은 작업이 끝났거나 다른 요청이 먼저 수락됐으면 그 결과를 돌려준다.
            if (current.isPresent() && (current.get().state().active() || !observed.equals(current))) {
                return current.get();
            }
            return accept(jobId, memberId, experimentId, questionId);
        });
        if (jobId.equals(result.jobId())) {
            events.publishEvent(new RevisionJobRequested(result.jobId()));
        }
        return new RevisionJobResponse(result.jobId(), questionId, result.state());
    }

    public RevisionBulkResponse submitBulk(Long memberId, Long experimentId, RevisionBulkRequest request) {
        Map<Long, RevisionBulkRequest.Item> unique = new LinkedHashMap<>();
        for (var item : request.items()) {
            var previous = unique.putIfAbsent(item.questionId(), item);
            if (previous != null && !previous.equals(item)) {
                throw new BusinessException(ErrorCode.INVALID_INPUT);
            }
        }
        Context ctx = context(memberId, experimentId);
        var questions = ctx.report().questions().stream()
                .collect(Collectors.toMap(QuestionReport::questionId, Function.identity()));
        return new RevisionBulkResponse(unique.values().stream()
                .map(item -> submitBulkItem(memberId, experimentId, ctx, questions.get(item.questionId()), item))
                .toList());
    }

    private RevisionBulkResponse.Item submitBulkItem(
            Long memberId, Long experimentId, Context ctx, QuestionReport question, RevisionBulkRequest.Item item) {
        long questionId = item.questionId();
        if (question == null) {
            return bulkError(questionId, ErrorCode.NOT_FOUND);
        }
        RevisionBulkResponse.Item result;
        try {
            result = transactionTemplate.execute(status -> {
                lockQuestion(questionId);
                // 작업 완료와 결과 저장은 한 트랜잭션이다. 작업 상태를 먼저 읽고 저장 제안을 다시 조회한다.
                var current = jobs.status(experimentId, questionId).orElse(null);
                if (suggestionRepository.existsByExperimentIdAndQuestionId(experimentId, questionId)) {
                    return bulkItem(questionId, Outcome.ALREADY_SUGGESTED, current);
                }
                if (current != null && current.state().active()) {
                    return bulkItem(questionId, Outcome.ALREADY_RUNNING, current);
                }
                if (item.failedJobId() != null) {
                    if (current == null
                            || current.state() != RevisionJobState.FAILED
                            || !current.jobId().equals(item.failedJobId())) {
                        return bulkItem(questionId, Outcome.STALE_RETRY, current);
                    }
                } else if (current != null) {
                    var outcome = current.state() == RevisionJobState.FAILED
                            ? Outcome.RETRY_REQUIRED
                            : Outcome.ALREADY_PROCESSED;
                    return bulkItem(questionId, outcome, current);
                }
                if (source(ctx, question, keyPhrases(questionId)) == null) {
                    return bulkItem(questionId, Outcome.NO_SOURCE, current);
                }
                return bulkItem(
                        questionId, Outcome.ACCEPTED, accept(UUID.randomUUID(), memberId, experimentId, questionId));
            });
        } catch (BusinessException e) {
            return bulkError(questionId, e.getErrorCode());
        } catch (RuntimeException e) {
            log.error("수정 제안 일괄 접수 실패 experimentId={} questionId={}", experimentId, questionId, e);
            return bulkError(questionId, ErrorCode.INTERNAL_ERROR);
        }
        if (result.outcome() == Outcome.ACCEPTED) {
            events.publishEvent(new RevisionJobRequested(result.jobId()));
        }
        return result;
    }

    private void lockQuestion(long questionId) {
        if (!jobs.lockQuestion(questionId)) {
            throw new BusinessException(ErrorCode.NOT_FOUND);
        }
    }

    private RevisionJobs.Status accept(UUID jobId, long memberId, long experimentId, long questionId) {
        jobs.insert(jobId, experimentId, questionId, memberId);
        return new RevisionJobs.Status(jobId, RevisionJobState.PENDING, null);
    }

    private static RevisionBulkResponse.Item bulkItem(long questionId, Outcome outcome, RevisionJobs.Status current) {
        return new RevisionBulkResponse.Item(
                questionId,
                outcome,
                current == null ? null : current.jobId(),
                current == null ? null : current.state(),
                null);
    }

    private static RevisionBulkResponse.Item bulkError(long questionId, ErrorCode code) {
        return new RevisionBulkResponse.Item(questionId, Outcome.ERROR, null, null, code);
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
        int first = q.evidence() == null ? -1 : anchor(ctx, q, keyPhrases);
        String benefit = q.evidence() == null
                ? benefit(List.of(), -1, source.text())
                : benefit(ctx.sentences(), first, source.text());
        boolean tableCell = tableCell(source.text(), source.before(), source.after());
        Prior prior = prior(previousSuggestion(experimentId, questionId), ctx, source, tableCell);
        boolean bodyApplied = prior != null && prior.applied() && !tableCell;
        RevisionInput input = new RevisionInput(
                q.questionText(),
                q.correctAnswer(),
                // 본문: 이전 제안이 반영돼 있으면 그 글 전체를 다시 다듬는다 (이슈 #236)
                bodyApplied ? prior.text() : source.text(),
                outside(source.before(), prior),
                outside(source.after(), prior),
                source.aside(),
                source.readCount(),
                ctx.report().summary().personaCount(),
                misreads(q),
                keyPhrases,
                // 이전 제안의 경고 줄은 문서 전체 1곳 규칙으로 이미 고른 자리라 다시 다듬을 때도 둔다
                warningAllowed || (bodyApplied && prior.text().contains(RevisionChecker.WARNING)),
                tableCell,
                benefit,
                prior == null ? null : new Previous(prior.text(), prior.applied()));

        Draft draft = draft(input, prior, experimentId, questionId);
        String notes = draft.changes() == null ? null : String.join("\n", draft.changes());
        return new Generated(
                ctx.guide(),
                source.page(),
                // 같은 표 칸 글이 여러 번 나와도 전후 비교가 이 자리를 찾도록 (이슈 #239)
                first >= 0 ? first : null,
                prior == null ? source.text() : prior.block(),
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
            saved.get()
                    .replace(g.page(), g.line(), g.originalText(), g.revised(), g.reason(), g.changeType(), g.notes());
            suggestionRepository.save(saved.get());
            return;
        }
        suggestionRepository.save(RevisionSuggestion.builder()
                .document(g.guide())
                .question(questionRepository.getReferenceById(job.questionId()))
                .experiment(experimentRepository.getReferenceById(job.experimentId()))
                .sourcePage(g.page())
                .sourceLine(g.line())
                .originalText(g.originalText())
                .suggestedText(g.revised())
                .revisionReason(g.reason())
                .changeType(g.changeType())
                .changeNotes(g.notes())
                .build());
    }

    /**
     * 이전 회차 제안을 이번 문서 기준으로 정리한 것 (이슈 #236)
     *
     * @param text 이전 제안에서 이번에 다시 다듬을 부분. 표 칸이면 주) 줄, 본문이면 고친 글 전체
     * @param applied 이번 실험 문서에 그 글이 들어 있나
     * @param block 이번 문서에서 새 제안으로 바꿀 글 (담당자에게 '원문'으로 보인다)
     */
    record Prior(String text, boolean applied, String block) {}

    /** 재실험이면 바로 이전 실험에서 같은 문항으로 만든 제안. 첫 실험이거나 이전 제안이 없으면 null */
    private RevisionSuggestion previousSuggestion(Long experimentId, Long questionId) {
        return transactionTemplate.execute(status -> experimentRepository
                .findById(experimentId)
                .map(Experiment::getParentExperiment)
                .flatMap(parent -> suggestionRepository.findByExperimentIdAndQuestionId(parent.getId(), questionId))
                .orElse(null));
    }

    private static Prior prior(RevisionSuggestion previous, Context ctx, Source source, boolean tableCell) {
        return previous == null
                ? null
                : prior(previous.getSuggestedText(), String.join("\n", ctx.sentences()), source.text(), tableCell);
    }

    /**
     * 이전 제안이 담당자가 고친 이번 문서에 들어 있으면, 그 글을 기준으로 한 번 더 다듬는다. 표 칸이면 이전 제안 중 표 아래 주) 줄이 다듬을
     * 대상이고, 표 칸 자체는 그대로다. 이전 제안을 문서에서 찾지 못하면(담당자가 다르게 고침) 참고로만 넘긴다.
     *
     * @param suggested 이전 제안 글 (저장된 그대로. 표 칸이면 표 글 + 주) 줄)
     * @param guideText 이번 실험 문서 글
     * @param sourceText 이번 문서에서 찾은 근거 글
     * @return 다듬을 이전 제안이 없으면 null
     */
    static Prior prior(String suggested, String guideText, String sourceText, boolean tableCell) {
        if (suggested == null || suggested.isBlank()) {
            return null;
        }
        if (tableCell) {
            List<String> notes = tableNotes(suggested);
            if (notes.isEmpty()) {
                return null;
            }
            String text = String.join("\n", notes);
            boolean applied = notes.stream().allMatch(note -> RevisionChecker.appearsIn(note, guideText));
            return new Prior(text, applied, applied ? sourceText.strip() + "\n" + text : sourceText);
        }
        String text = suggested.strip();
        boolean applied = RevisionChecker.appearsIn(text, guideText);
        return new Prior(text, applied, applied ? text : sourceText);
    }

    /** 앞뒤 참고 문장이 이전 제안 글 안에 있으면 빈 글 (다듬을 글을 '고치지 마세요'로 다시 보여 주지 않는다) */
    static String outside(String line, Prior prior) {
        return prior != null && prior.applied() && RevisionChecker.appearsIn(line, prior.text()) ? "" : line;
    }

    private Generation generation(Long experimentId, Long questionId) {
        return jobs.status(experimentId, questionId)
                .map(j -> new Generation(j.jobId(), j.state(), j.failureCode()))
                .orElse(null);
    }

    /** AI 에게 받고 코드로 검사한다. 걸리면 문제를 알려 주고 다시 만든다 */
    private Draft draft(RevisionInput input, Prior prior, Long experimentId, Long questionId) {
        List<String> problems = List.of();
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            Draft draft;
            try {
                draft = ai.suggest(input, problems);
            } catch (LlmCallException e) {
                log.warn("수정 제안 AI 호출 실패 experiment={} question={}: {}", experimentId, questionId, e.getMessage());
                throw new BusinessException(ErrorCode.AI_CALL_FAILED);
            }
            List<String> found = new ArrayList<>();
            // 이전 제안과 비교할 새 글: 표 칸이면 새 주) 줄, 본문이면 고친 글 (이슈 #236)
            String fresh;
            if (input.tableCell()) {
                // 표 칸: 표는 그대로 두고 AI 가 쓴 주) 줄만 원래 표 글 아래에 붙인다 (이슈 #209)
                // 이전 주)가 있었으면 그 자리를 새 주)로 바꾼다 (이슈 #236)
                List<String> notes = tableNotes(draft.revised());
                found.addAll(tableNoteProblems(input.original(), notes, input.benefit(), input.keyPhrases()));
                fresh = String.join("\n", notes);
                draft = new Draft(
                        input.original().strip() + "\n" + fresh, draft.changeType(), draft.reason(), draft.changes());
            } else {
                // 본문 문장: 문장을 잘라 내거나 끝맺지 않은 수정안은 다시 만든다 (이슈 #211)
                found.addAll(sentenceProblems(input.original(), draft.revised()));
                fresh = draft.revised();
            }
            // 이전 제안이 있으면 그 사실(숫자·핵심 문구)을 기준으로 검사한다. 고친 점이 빠지면 정답률이 다시 떨어진다 (이슈 #236)
            String base = prior == null || !input.tableCell()
                    ? input.original()
                    : input.original().strip() + "\n" + prior.text();
            found.addAll(RevisionChecker.problems(base, draft.revised(), input.keyPhrases(), input.warningAllowed()));
            if (prior != null) {
                found.addAll(RevisionChecker.previousProblems(prior.text(), fresh, prior.applied()));
            }
            problems = found;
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
            return new Context(report, guide, info, sentences, warningQuestionIds(report.questions()));
        });
    }

    /** 규칙 9: 고칠 문항(위험·주의) 중 금융지식 중·하 정답률이 가장 낮은 1개. 경고 줄을 남발하면 수정이라기보다 강조에 기대게 된다 */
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
        int first = anchor(ctx, q, keyPhrases);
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
            page = page(ctx.guideInfo().id(), sentences, first, text);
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

    /** 근거가 시작하는 문장 번호. 못 찾으면 -1 */
    private static int anchor(Context ctx, QuestionReport q, List<String> keyPhrases) {
        List<String> sentences = ctx.sentences();
        ContentUnit unit = ContentUnit.of("evidence", keyPhrases, sentences, q.questionText());
        int first = unit.anchor();
        for (int i = 0; first < 0 && i < sentences.size(); i++) {
            if (unit.appearsIn(sentences.get(i))) {
                first = i;
                break;
            }
        }
        return first;
    }

    /** 급부명("■" 줄)을 근거 위로 몇 문장까지 찾을지. 표 한 줄은 급부명·지급사유·지급금액 몇 문장이다 */
    static final int BENEFIT_LOOKBACK = 8;

    /** "■ 급부명: 암수술비 지급사유: …" 에서 다음 열 제목("지급사유:") 앞까지 */
    private static final java.util.regex.Pattern NEXT_LABEL =
            java.util.regex.Pattern.compile("\\s+[^\\s:]{1,15}:(\\s|$)");

    /**
     * 근거가 속한 급부 이름 (이슈 #229). 한 쪽 표에 같은 조건(1년 미만 등)을 가진 급부가 여러 줄이라, 주)에 급부명이 없으면 어느 줄 이야기인지 알 수
     * 없었다. 근거 글 안이나 바로 위 "■" 줄에서 찾고, 없으면 빈 글
     */
    public static String benefit(List<String> sentences, int first, String evidence) {
        String own = benefitName(evidence);
        if (!own.isEmpty()) {
            return own;
        }
        for (int i = first - 1; i >= 0 && first - i <= BENEFIT_LOOKBACK; i--) {
            String line = sentences.get(i).strip();
            if (line.startsWith("■")) {
                return benefitName(line);
            }
        }
        return "";
    }

    private static String benefitName(String text) {
        if (text == null) {
            return "";
        }
        String t = text.strip();
        int label = t.indexOf("급부명");
        if (label >= 0) {
            int colon = t.indexOf(':', label);
            if (colon < 0) {
                return "";
            }
            t = t.substring(colon + 1);
        } else if (t.startsWith("■")) {
            t = t.substring(1);
        } else {
            return "";
        }
        t = t.strip();
        var next = NEXT_LABEL.matcher(t);
        if (next.find()) {
            t = t.substring(0, next.start());
        }
        t = t.strip();
        return t.length() > 40 ? "" : t;
    }

    /**
     * 근거 문장의 쪽: 설명서 글은 조항을 줄바꿈으로 이은 것이고 문장은 줄 단위로 나뉘므로, 조항마다 문장 수를 세어 index 번째 문장이 든
     * 조항을 찾는다. 짧은 표 조각("최초계약의")을 글자로 찾으면 문서 앞쪽 다른 표에 먼저 걸려 엉뚱한 쪽이 나왔다 (이슈 #173).
     * 문장 수가 맞지 않으면 근거 전체 글이 든 조항으로 찾는다
     */
    private Integer page(Long guideId, List<String> sentences, int index, String evidence) {
        List<Clause> clauses = clauseRepository.findByDocumentIdOrderBySequenceAsc(guideId);
        return pageOf(clauses, sentences, index, evidence);
    }

    /**
     * 표 줄 (PDF 표를 칸 단위로 읽은 글, #169): "■ 급부명: …" 또는 "지급금액: …" 처럼 짧은 열 제목 바로 뒤 쌍점. 표를 읽을 때는 제목에
     * 쌍점을 붙여 쓰므로, "Q : …", "A : …" 처럼 쌍점 앞에 공백이 있는 문답은 표 줄이 아니다 (이슈 #211)
     */
    private static final java.util.regex.Pattern TABLE_LINE =
            java.util.regex.Pattern.compile("^(■ .+|[^:\\s](?:[^:]{0,14}[^:\\s])?: .+)$");

    /** 문장 끝맺음 ("~다.", "~요", "~함" 등). "150만원" 처럼 금액으로 끝나는 표 칸은 문장이 아니다 */
    private static final java.util.regex.Pattern SENTENCE_END =
            java.util.regex.Pattern.compile("[다요음함됨임][.)]?$|[.?!]$");

    /**
     * 근거가 표 안의 칸인가. 표를 문장으로 바꾸라고 하면 담당자가 표에 넣을 수 없고, 주어를 지어내다 사실이 틀린다.
     *
     * <ul>
     *   <li>칸 단위로 읽은 표 (#169): 근거와 앞 줄이 모두 표 줄
     *   <li>예전처럼 글자만 뽑은 표: 근거가 문장으로 끝나지 않고, 앞이나 뒤 줄도 끝맺음 없는 짧은 조각
     * </ul>
     */
    static boolean tableCell(String original, String before, String after) {
        String o = original == null ? "" : original.strip();
        String b = before == null ? "" : before.strip();
        String a = after == null ? "" : after.strip();
        if (TABLE_LINE.matcher(o).matches()
                && (TABLE_LINE.matcher(b).matches() || TABLE_LINE.matcher(a).matches())) {
            return true;
        }
        return !o.isEmpty() && !SENTENCE_END.matcher(o).find() && (fragment(b) || fragment(a));
    }

    private static boolean fragment(String line) {
        return !line.isEmpty()
                && line.length() <= 40
                && !SENTENCE_END.matcher(line).find();
    }

    /** 본문 수정안이 원문 길이(공백·경고 줄 제외)의 이 비율보다 짧으면 문장을 잘라 낸 것으로 본다 */
    static final double MIN_LENGTH_RATIO = 0.5;

    /**
     * 본문 문장 수정안 검사 (이슈 #211). 숫자·핵심 문구만 남기고 나머지를 지운 수정안("계약일로부터 1 년이후")이 숫자·핵심 문구 검사를
     * 통과했다. 표현만 고치는 것이므로 문장 끝맺음과 분량을 지킨다.
     */
    static List<String> sentenceProblems(String original, String revised) {
        List<String> out = new ArrayList<>();
        if (original == null || revised == null || revised.isBlank()) {
            return out;
        }
        List<String> body = revised.lines()
                .map(String::strip)
                .filter(line -> !line.isEmpty() && !line.startsWith(RevisionChecker.WARNING))
                .toList();
        String last = body.isEmpty() ? "" : body.getLast();
        if (SENTENCE_END.matcher(original.strip()).find()
                && !SENTENCE_END.matcher(last).find()) {
            out.add("수정안이 문장으로 끝나지 않습니다. 원문처럼 완전한 문장으로 쓰세요");
        }
        int before = original.replaceAll("\\s+", "").length();
        int after = String.join("", body).replaceAll("\\s+", "").length();
        if (after < before * MIN_LENGTH_RATIO) {
            out.add("수정안이 원문보다 지나치게 짧습니다. 내용을 빼지 말고 표현만 고치세요 (규칙 1)");
        }
        return out;
    }

    /** 표 칸 수정안에서 표 아래에 붙일 '주)' 줄만 고른다 */
    static List<String> tableNotes(String revised) {
        if (revised == null) {
            return List.of();
        }
        return revised.lines()
                .map(String::strip)
                .filter(line -> line.startsWith("주)") && line.length() > "주)".length())
                .toList();
    }

    /** 주)가 표 칸 글을 이만큼(공백 제외) 이어서 옮기면 다시 쓰게 한다 (이슈 #229) */
    static final int COPIED_RUN = 20;

    static List<String> tableNoteProblems(String original, List<String> notes) {
        return tableNoteProblems(original, notes, "", List.of());
    }

    /**
     * 표 아래 주) 검사: 있어야 하고, 읽기용 표시를 쓰지 않고, 표 내용을 그대로 되풀이하지 않는다. 급부명을 알면 주)에 그 이름이 있어야 하고, 표 칸 글을
     * 길게 옮겨 붙이지 않는다 (그대로 둘 문구는 빼고 본다, 이슈 #229)
     */
    static List<String> tableNoteProblems(
            String original, List<String> notes, String benefit, List<String> keyPhrases) {
        List<String> out = new ArrayList<>();
        if (notes.isEmpty()) {
            out.add("표 아래에 붙일 '주)' 줄이 없습니다. 표 칸은 고치지 말고 '주)' 로 시작하는 줄만 쓰세요");
            return out;
        }
        String table = original == null ? "" : original.replaceAll("\\s+", "");
        for (String note : notes) {
            String body = note.substring("주)".length()).replaceAll("\\s+", "");
            if (note.contains("→")) {
                out.add("주)에 표 읽기용 화살표(→)를 썼습니다. 문장으로 쓰세요");
            } else if (table.contains(body)) {
                out.add("주)가 표 내용을 그대로 되풀이합니다. 소비자가 헷갈린 점을 풀어 쓰세요");
            } else if (copiesTable(table, body, keyPhrases)) {
                out.add("주)가 표 칸 글을 그대로 옮겨 붙였습니다. 소비자에게 말하듯 다시 쓰세요");
            }
        }
        String name = benefit == null ? "" : benefit.replaceAll("\\s+", "");
        if (!name.isEmpty()
                && notes.stream().noneMatch(note -> note.replaceAll("\\s+", "").contains(name))) {
            out.add("주)에 급부명이 없습니다. '주) " + benefit.strip() + ": …' 처럼 급부명을 먼저 쓰세요");
        }
        return out;
    }

    private static boolean copiesTable(String table, String body, List<String> keyPhrases) {
        String rest = body;
        for (String phrase : keyPhrases == null ? List.<String>of() : keyPhrases) {
            String p = phrase.replaceAll("\\s+", "");
            if (!p.isEmpty()) {
                rest = rest.replace(p, "|");
            }
        }
        for (String piece : rest.split("\\|")) {
            for (int i = 0; i + COPIED_RUN <= piece.length(); i++) {
                if (table.contains(piece.substring(i, i + COPIED_RUN))) {
                    return true;
                }
            }
        }
        return false;
    }

    public static Integer pageOf(List<Clause> clauses, List<String> sentences, int index, String evidence) {
        int[] counts = clauses.stream()
                .mapToInt(c ->
                        SentenceSplitter.split(GuideTextReader.clauseText(c)).size())
                .toArray();
        if (Arrays.stream(counts).sum() == sentences.size()) {
            int seen = 0;
            for (int i = 0; i < clauses.size(); i++) {
                seen += counts[i];
                if (index < seen) {
                    return clauses.get(i).getStartPage();
                }
            }
        }
        String needle = evidence == null ? "" : evidence.replaceAll("\\s+", "");
        if (needle.isEmpty()) {
            return null;
        }
        return clauses.stream()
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
        Misread top = topMisread(q);
        return "- 정답률 " + Math.round(q.accuracy()) + "%" + (literacy.isEmpty() ? "" : " (금융지식 " + literacy + ")")
                + "\n- 고른 보기: " + picks
                + (top == null ? "" : "\n- 가장 많이 고른 오답: " + top.option() + " (" + top.count() + "명)")
                + "\n- 틀린 원인: 근거 문장을 못 봄 " + c.notSeen() + "명 · 봤지만 기억 못 함 " + c.notRemembered()
                + "명 · 기억했는데 틀림 " + c.rememberedButWrong() + "명";
    }

    /** 가장 많이 고른 오답. 아무도 틀리지 않았으면 null (수정 제안 진단) */
    static Misread topMisread(QuestionReport q) {
        return q.options() == null
                ? null
                : q.options().stream()
                        .filter(o -> !o.correct() && o.count() > 0)
                        .max(Comparator.comparingInt(ExperimentReportResponse.OptionCount::count))
                        .map(o -> new Misread(o.text(), o.count()))
                        .orElse(null);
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
                        // 표를 읽을 때 붙은 열 제목 반복은 화면에서만 묶어 보여 준다 (이슈 #209)
                        TableText.readable(s.getOriginalText()),
                        TableText.readable(s.getSuggestedText()),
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
                topMisread(q),
                ctx.report().summary().personaCount(),
                ctx.warningQuestionIds().contains(q.questionId()),
                source,
                suggestion,
                generation);
    }
}
