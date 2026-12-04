package com.sona.api.document.application.analysis;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sona.api.dispute.search.DisputeHit;
import com.sona.api.dispute.search.DisputeSearchService;
import com.sona.api.document.application.DocumentStorage;
import com.sona.api.document.application.analysis.QuestionDraftOutput.CaseEvidence;
import com.sona.api.document.application.analysis.QuestionDraftOutput.Draft;
import com.sona.api.document.application.analysis.QuestionDraftOutput.Option;
import com.sona.api.document.domain.DocumentRepository;
import com.sona.api.document.domain.DocumentType;
import com.sona.api.global.error.BusinessException;
import com.sona.api.global.error.ErrorCode;
import com.sona.api.global.openai.ResponsesClient;
import com.sona.api.global.openai.ResponsesClient.Completed;
import com.sona.api.global.openai.ResponsesUsage;
import com.sona.api.question.domain.Question;
import com.sona.api.question.domain.QuestionEvidence;
import com.sona.api.question.domain.QuestionEvidenceRepository;
import com.sona.api.question.domain.QuestionOption;
import com.sona.api.question.domain.QuestionOptionRepository;
import com.sona.api.question.domain.QuestionRepository;
import com.sona.api.question.domain.QuestionSourceType;
import com.sona.api.review.domain.AnalysisPhase;
import com.sona.api.review.domain.Review;
import com.sona.api.review.domain.ReviewRepository;
import com.sona.api.review.domain.ReviewStatus;
import com.sona.api.review.domain.ReviewStep;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

public final class ReviewQuestionAnalysisService implements ReviewQuestionAnalysis {
    private static final Logger log = LoggerFactory.getLogger(ReviewQuestionAnalysisService.class);
    private static final Duration REASON_REWRITE_TIMEOUT = Duration.ofSeconds(20);
    private static final Duration REASON_REWRITE_SAVE_RESERVE = Duration.ofSeconds(2);
    private static final Duration SEARCH_RETRY_MIN_REMAINING = Duration.ofSeconds(85);
    private static final List<String> OPTION_KEYS = List.of("A", "B", "C");
    private static final Pattern NUMERIC_SEARCH = Pattern.compile("\\d+\\s*(?:영업일|일|년|개월|회|세|퍼센트|%|만원|원)");
    private final ReviewRepository reviews;
    private final DocumentRepository documents;
    private final ReviewProductAnalyzer analyzer;
    private final DocumentStorage storage;
    private final ResponsesClient client;
    private final DisputeSearchService disputeSearch;
    private final ReviewQuestionDrafts drafts;
    private final QuestionReasonRewriter reasonRewriter;
    private final QuestionRepository questions;
    private final QuestionEvidenceRepository evidences;
    private final QuestionOptionRepository options;
    private final TransactionTemplate transaction;
    private final Executor executor;
    private final ReviewAnalysisLease lease;
    private final ReviewAnalysisJobs jobs;
    private final String model;
    private final Duration requestTimeout;
    private final Duration totalTimeout;
    private final SectionQuestionPipeline section; // null 이면 pdf 방식
    private final AnalysisStageMetrics stageMetrics; // null 이면 단계 메트릭을 남기지 않음

    public ReviewQuestionAnalysisService(
            ReviewRepository reviews,
            DocumentRepository documents,
            ReviewProductAnalyzer analyzer,
            DocumentStorage storage,
            ResponsesClient client,
            DisputeSearchService disputeSearch,
            QuestionRepository questions,
            QuestionEvidenceRepository evidences,
            QuestionOptionRepository options,
            PlatformTransactionManager transactionManager,
            ObjectMapper mapper,
            String model,
            Duration requestTimeout,
            Duration totalTimeout,
            Executor executor,
            ReviewAnalysisLease lease,
            ReviewAnalysisJobs jobs) {
        this(
                reviews,
                documents,
                analyzer,
                storage,
                client,
                disputeSearch,
                questions,
                evidences,
                options,
                transactionManager,
                mapper,
                model,
                requestTimeout,
                totalTimeout,
                executor,
                lease,
                jobs,
                null,
                null);
    }

    /** section: null 이면 pdf 방식(기본), 있으면 section 방식으로 질문을 만든다 (이슈 #107). 저장·lease·실패 복구는 두 방식이 같다 */
    public ReviewQuestionAnalysisService(
            ReviewRepository reviews,
            DocumentRepository documents,
            ReviewProductAnalyzer analyzer,
            DocumentStorage storage,
            ResponsesClient client,
            DisputeSearchService disputeSearch,
            QuestionRepository questions,
            QuestionEvidenceRepository evidences,
            QuestionOptionRepository options,
            PlatformTransactionManager transactionManager,
            ObjectMapper mapper,
            String model,
            Duration requestTimeout,
            Duration totalTimeout,
            Executor executor,
            ReviewAnalysisLease lease,
            ReviewAnalysisJobs jobs,
            SectionQuestionPipeline section,
            AnalysisStageMetrics stageMetrics) {
        this.reviews = reviews;
        this.documents = documents;
        this.analyzer = analyzer;
        this.storage = storage;
        this.client = client;
        this.disputeSearch = disputeSearch;
        this.drafts = new ReviewQuestionDrafts(mapper, QuestionLimits.DEFAULT);
        this.reasonRewriter = new QuestionReasonRewriter(mapper, client);
        this.questions = questions;
        this.evidences = evidences;
        this.options = options;
        this.model = model;
        this.requestTimeout = requestTimeout;
        this.totalTimeout = totalTimeout;
        this.executor = executor;
        this.lease = lease;
        this.jobs = jobs;
        this.section = section;
        this.stageMetrics = stageMetrics;
        this.transaction = new TransactionTemplate(transactionManager);
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    @Override
    public void submit(Long memberId, Long reviewId) {
        UUID attempt = UUID.randomUUID();
        if (jobs != null) {
            reserveAnalysis(memberId, reviewId, attempt, true);
            return;
        }
        DocumentKeys keys = reserveAnalysis(memberId, reviewId, attempt, false);
        lease.track(reviewId, attempt);
        try {
            executor.execute(() -> {
                try {
                    if (lease.renew(reviewId, attempt)) {
                        runAnalysis(memberId, reviewId, keys, attempt, null);
                    }
                } catch (RuntimeException failure) {
                    log.error("Background review analysis failed: reviewId={}", reviewId, failure);
                } finally {
                    lease.untrack(attempt);
                }
            });
        } catch (RejectedExecutionException rejection) {
            try {
                release(reviewId, attempt, null, rejection);
                throw new BusinessException(ErrorCode.REVIEW_ANALYSIS_BUSY);
            } finally {
                lease.untrack(attempt);
            }
        }
    }

    Result analyze(Long memberId, Long reviewId) {
        UUID attempt = UUID.randomUUID();
        return runAnalysis(memberId, reviewId, reserveAnalysis(memberId, reviewId, attempt, false), attempt, null);
    }

    void runQueued(UUID jobId) {
        var job = jobs.find(jobId).orElse(null);
        if (job == null) {
            return;
        }
        UUID attempt = UUID.randomUUID();
        boolean claimed = Boolean.TRUE.equals(transaction.execute(status -> {
            if (!lease.claimQueued(job.reviewId(), jobId, attempt)) {
                return false;
            }
            if (!jobs.start(jobId, attempt)) {
                throw new IllegalStateException("Review analysis job changed during claim");
            }
            return true;
        }));
        if (!claimed) {
            return;
        }
        lease.track(job.reviewId(), attempt);
        try {
            runAnalysis(job.memberId(), job.reviewId(), null, attempt, jobId);
        } catch (RuntimeException failure) {
            if (retryAfterLeaseExpiry(failure)) {
                throw failure;
            }
            log.error("Queued review analysis failed: reviewId={}", job.reviewId(), failure);
        } finally {
            lease.untrack(attempt);
        }
    }

    private DocumentKeys reserveAnalysis(Long memberId, Long reviewId, UUID attempt, boolean queued) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Review analysis must run outside a transaction");
        }
        return transaction.execute(status -> reserve(memberId, reviewId, attempt, queued));
    }

    private Result runAnalysis(Long memberId, Long reviewId, DocumentKeys keys, UUID attempt, UUID jobId) {
        long started = System.nanoTime();
        Map<String, Long> timings = new LinkedHashMap<>();
        long stageStarted = started;
        boolean persisted = false;
        Throwable failure = null;
        String stage = "PRODUCT_ANALYSIS";
        try {
            if (keys == null) {
                // 큐 실행(runQueued)은 문서 키를 넘기지 않으므로 여기서 읽는다. pdf·section 방식 공통
                keys = documentKeys(reviewId);
            }
            if (section != null) {
                // section 방식: 상품요약서만 읽는다. 약관 분석(PRODUCT_ANALYSIS)은 하지 않는다
                var usage = new ResponsesUsage();
                stage = "DOCUMENT_READ";
                lease.recordPhase(reviewId, attempt, AnalysisPhase.READING_DOCUMENTS);
                var lines = section.read(storage, keys.productGuide(), () -> remaining(started));
                stageStarted = finishStage(timings, stage, stageStarted);
                stage = "SECTION_SCOPE";
                lease.recordPhase(reviewId, attempt, AnalysisPhase.SELECTING_TARGETS);
                var selected = section.select(lines, remaining(started), usage);
                stageStarted = finishStage(timings, stage, stageStarted);
                stage = "QUESTION_GENERATION";
                lease.recordPhase(reviewId, attempt, AnalysisPhase.GENERATING_QUESTIONS);
                var sectionGenerated = section.generate(selected.blocks(), remaining(started), usage);
                stageStarted = finishStage(timings, stage, stageStarted);
                stage = "QUESTION_REVIEW";
                lease.recordPhase(reviewId, attempt, AnalysisPhase.REVIEWING_QUESTIONS);
                var reviewed = section.review(sectionGenerated, remaining(started), usage);
                var candidates = reviewed.reviewed();
                stageStarted = finishStage(timings, stage, stageStarted);
                int adopted = 0;
                if (section.rewriteEnabled()) {
                    stage = "QUESTION_REWRITE";
                    var rewrite = section.rewrite(sectionGenerated, reviewed, remaining(started), usage);
                    candidates = rewrite.reviewed();
                    adopted = rewrite.adopted();
                    stageStarted = finishStage(timings, stage, stageStarted);
                }
                stage = "EVIDENCE_VALIDATION";
                lease.recordPhase(reviewId, attempt, AnalysisPhase.FINALIZING);
                var chosen = SectionQuestionPipeline.choose(candidates);
                List<Draft> sectionDrafts =
                        SectionDrafts.from(chosen, SectionQuestionPipeline.casesByItem(sectionGenerated), lines);
                log.info(
                        "Review section analysis: reviewId={}, generated={}, afterJudge={}, afterGuess={}, rewritten={}, final={}, drafts={}, types={}, usage={}",
                        reviewId,
                        reviewed.generated(),
                        reviewed.passedJudge(),
                        reviewed.passedGuess(),
                        adopted,
                        chosen.size(),
                        sectionDrafts.size(),
                        SectionQuestionPipeline.types(chosen),
                        usage.snapshot());
                if (sectionDrafts.isEmpty()) {
                    remaining(started);
                    var diagnostic = sectionZeroFailure(selected, sectionGenerated, reviewed);
                    if (diagnostic != null) {
                        stage = diagnostic.stage();
                        throw new BusinessException(ErrorCode.AI_CALL_FAILED, Map.of("reason", diagnostic.reason()));
                    }
                    log.info(
                            "Review section analysis completed without questions: reviewId={}, candidates={}",
                            reviewId,
                            reviewed.generated());
                }
                stageStarted = finishStage(timings, stage, stageStarted);
                stage = "QUESTION_SAVE";
                List<CreatedQuestion> saved = transaction.execute(
                        status -> persist(memberId, reviewId, sectionDrafts, attempt, jobId, started));
                persisted = true;
                log.info("Review analysis saved: reviewId={}, questions={}", reviewId, saved.size());
                return new Result(null, saved);
            }
            lease.recordPhase(reviewId, attempt, AnalysisPhase.READING_DOCUMENTS);
            ProductAnalysis product = analyzer.analyze(keys.terms(), keys.productGuide());
            stageStarted = finishStage(timings, stage, stageStarted);
            stage = "DISPUTE_SEARCH";
            lease.recordPhase(reviewId, attempt, AnalysisPhase.SELECTING_TARGETS);
            var searchResult = search(product, started, reviewId);
            List<DisputeHit> hits = searchResult.hits();
            log.info("Review dispute search: reviewId={}, selectedCases={}", reviewId, hits.size());
            var caseSources = new DisputeCitationSources(hits);
            stageStarted = finishStage(timings, stage, stageStarted);
            stage = "DOCUMENT_READ";
            lease.recordPhase(reviewId, attempt, AnalysisPhase.GENERATING_QUESTIONS);
            ReviewPdfDocuments pdfs =
                    ReviewPdfDocuments.read(storage, keys.terms(), keys.productGuide(), () -> remaining(started));
            var sources = drafts.readCitationSources(pdfs, () -> remaining(started));
            stageStarted = finishStage(timings, stage, stageStarted);
            stage = "QUESTION_GENERATION";
            var request = drafts.request(model, remaining(started), pdfs, product, caseSources, sources);
            var pdfsInRequest = request.content().stream()
                    .filter(ResponsesClient.Pdf.class::isInstance)
                    .map(ResponsesClient.Pdf.class::cast)
                    .toList();
            long pdfBytes =
                    pdfsInRequest.stream().mapToLong(pdf -> pdf.bytes().length).sum();
            long textChars = request.content().stream()
                    .filter(ResponsesClient.Text.class::isInstance)
                    .map(ResponsesClient.Text.class::cast)
                    .mapToLong(text -> text.text().length())
                    .sum();
            log.info(
                    "Review analysis generation input: reviewId={}, mode={}, pdfBytes={}, textChars={}",
                    reviewId,
                    pdfsInRequest.size() == 1 ? "COMPACT" : "FULL",
                    pdfBytes,
                    textChars);
            stageStarted = finishStage(timings, "QUESTION_INPUT", stageStarted);
            var response = client.respond(request);
            if (!(response instanceof Completed completed)) {
                throw ReviewUpstreamFailures.failedResponse(response);
            }
            stageStarted = finishStage(timings, stage, stageStarted);
            stage = "EVIDENCE_VALIDATION";
            lease.recordPhase(reviewId, attempt, AnalysisPhase.REVIEWING_QUESTIONS);
            List<Draft> generated = drafts.validate(completed.json(), caseSources, sources, () -> remaining(started));
            if (generated.isEmpty()) {
                if (searchResult.unrecoveredFailure() != null) {
                    stage = "DISPUTE_SEARCH";
                    throw searchResult.unrecoveredFailure();
                }
                log.info("Review PDF analysis completed without questions: reviewId={}", reviewId);
            }
            stageStarted = finishStage(timings, stage, stageStarted);
            lease.recordPhase(reviewId, attempt, AnalysisPhase.FINALIZING);
            if (!generated.isEmpty() && pdfsInRequest.size() == 1) {
                stage = "REASON_REWRITE";
                var timeout = reasonRewriteTimeout(started);
                if (timeout == null) {
                    log.info("Review reason rewrite skipped: reviewId={}, reason=INSUFFICIENT_TIME", reviewId);
                } else {
                    generated = reasonRewriter.rewrite(reviewId, model, timeout, generated);
                }
                stageStarted = finishStage(timings, stage, stageStarted);
            }
            stage = "QUESTION_SAVE";
            var readyToSave = generated;
            List<CreatedQuestion> saved =
                    transaction.execute(status -> persist(memberId, reviewId, readyToSave, attempt, jobId, started));
            persisted = true;
            log.info("Review analysis saved: reviewId={}, questions={}", reviewId, saved.size());
            return new Result(product, saved);
        } catch (BusinessException exception) {
            failure = exception;
            if (exception.getErrorCode() == ErrorCode.AI_CALL_FAILED) {
                var details = new LinkedHashMap<String, Object>();
                if (exception.getDetails() != null) {
                    details.putAll(exception.getDetails());
                }
                details.put("stage", stage);
                log.warn(
                        "Review analysis rejected: reviewId={}, stage={}, reason={}, upstreamStatus={}, rejected={}",
                        reviewId,
                        stage,
                        details.get("reason"),
                        details.get("upstreamStatus"),
                        details.get("rejected"));
                var diagnosed = new BusinessException(ErrorCode.AI_CALL_FAILED, Map.copyOf(details));
                diagnosed.initCause(exception);
                throw diagnosed;
            }
            throw exception;
        } catch (RuntimeException | Error exception) {
            failure = exception;
            throw exception;
        } catch (IOException exception) {
            failure = exception;
            var diagnosed = new BusinessException(ErrorCode.AI_CALL_FAILED, Map.of("stage", stage));
            diagnosed.initCause(exception);
            throw diagnosed;
        } finally {
            long completed = finishStage(timings, stage, stageStarted);
            try {
                if (!persisted && (jobId == null || !retryAfterLeaseExpiry(failure))) {
                    release(reviewId, attempt, jobId, failure);
                    finishStage(timings, "RECOVERY", completed);
                }
            } finally {
                log.info(
                        "Review analysis timing: reviewId={}, pipeline={}, saved={}, totalMs={}, stagesMs={}",
                        reviewId,
                        pipeline(),
                        persisted,
                        elapsedMillis(started, System.nanoTime()),
                        timings);
                recordStageMetrics(timings, persisted ? null : stage);
            }
        }
    }

    private boolean retryAfterLeaseExpiry(Throwable failure) {
        return Thread.currentThread().isInterrupted()
                || failure instanceof Error
                || failure instanceof DataAccessException
                || failure instanceof TransactionException;
    }

    private String pipeline() {
        return section == null ? AnalysisStageMetrics.PIPELINE_PDF : AnalysisStageMetrics.PIPELINE_SECTION;
    }

    private void recordStageMetrics(Map<String, Long> timings, String failedStage) {
        if (stageMetrics == null) {
            return;
        }
        try {
            stageMetrics.record(pipeline(), timings, failedStage);
        } catch (RuntimeException failure) {
            log.warn(
                    "Review analysis stage metrics failed: {}",
                    failure.getClass().getSimpleName());
        }
    }

    private long finishStage(Map<String, Long> timings, String stage, long before) {
        long now = System.nanoTime();
        timings.put(stage, elapsedMillis(before, now));
        return now;
    }

    private long elapsedMillis(long start, long end) {
        return Duration.ofNanos(end - start).toMillis();
    }

    private static SectionFailure sectionZeroFailure(
            SectionQuestionPipeline.ScopeSelection selected,
            SectionQuestionGeneration.Result generated,
            SectionQuestionPipeline.ReviewOutcome reviewed) {
        if (selected.failed()) {
            return new SectionFailure("SECTION_SCOPE", "SECTION_SCORING_FAILED");
        }
        if (generated.searchFailures() > 0) {
            return new SectionFailure("QUESTION_GENERATION", "DISPUTE_SEARCH_FAILED");
        }
        for (var segment : generated.segments()) {
            if (segment.error() != null) {
                return new SectionFailure("QUESTION_GENERATION", segment.error());
            }
        }
        if (reviewed.dropped().stream().anyMatch(drop -> SectionQuestionReview.JUDGE_FAILED.equals(drop.reason()))) {
            return new SectionFailure("QUESTION_REVIEW", SectionQuestionReview.JUDGE_FAILED);
        }
        return null;
    }

    private SearchResult search(ProductAnalysis product, long started, long reviewId) {
        Map<Long, DisputeHit> unique = new LinkedHashMap<>();
        var byScore =
                Comparator.comparingDouble(DisputeHit::score).reversed().thenComparingLong(DisputeHit::bestChunkId);
        var queries = new java.util.LinkedHashSet<String>();
        product.searchTermCandidates().stream()
                .filter(query -> NUMERIC_SEARCH.matcher(query).find())
                .limit(4)
                .forEach(queries::add);
        product.searchTermCandidates().stream().limit(5).forEach(queries::add);
        var selectedQueries = queries.stream().limit(5).toList();
        var search = searchQueries(selectedQueries, started, reviewId);
        var results = search.hits();
        // Select across topics before applying the overall limit.
        int depth = results.stream().mapToInt(List::size).max().orElse(0);
        for (int rank = 0; rank < depth && unique.size() < 20; rank++) {
            for (var hits : results) {
                if (rank < hits.size()) {
                    DisputeHit hit = hits.get(rank);
                    unique.merge(
                            hit.disputeCaseId(),
                            hit,
                            (first, second) -> byScore.compare(first, second) <= 0 ? first : second);
                }
                if (unique.size() == 20) {
                    break;
                }
            }
        }
        return new SearchResult(unique.values().stream().sorted(byScore).toList(), search.unrecoveredFailure());
    }

    private QueryResults searchQueries(List<String> queries, long started, long reviewId) {
        var results = new ArrayList<List<DisputeHit>>();
        BusinessException firstFailure = null;
        int firstFailedIndex = -1;
        int failedQueries = 0;
        for (String query : queries) {
            remaining(started);
            try {
                results.add(disputeSearch.search(query));
            } catch (BusinessException failure) {
                if (!ReviewUpstreamFailures.retryableSearchFailure(failure)) {
                    throw failure;
                }
                if (firstFailure == null) {
                    firstFailure = failure;
                    firstFailedIndex = results.size();
                }
                failedQueries++;
                results.add(List.of());
            }
        }
        if (firstFailure == null) {
            return new QueryResults(results, null);
        }
        boolean canRetry = !Thread.currentThread().isInterrupted()
                && (totalTimeout == null
                        || totalTimeout.toNanos() - (System.nanoTime() - started)
                                >= SEARCH_RETRY_MIN_REMAINING.toNanos());
        if (canRetry) {
            try {
                results.set(firstFailedIndex, disputeSearch.search(queries.get(firstFailedIndex)));
                failedQueries--;
            } catch (BusinessException failure) {
                if (!ReviewUpstreamFailures.retryableSearchFailure(failure)) {
                    throw failure;
                }
            }
        }
        log.warn(
                "Review dispute search recovery: reviewId={}, firstFailure={}, retried={}, failedQueries={}, queries={}",
                reviewId,
                firstFailure.getDetails(),
                canRetry,
                failedQueries,
                queries.size());
        if (failedQueries > 0 && results.stream().allMatch(List::isEmpty)) {
            throw firstFailure;
        }
        return new QueryResults(results, failedQueries > 0 ? firstFailure : null);
    }

    private DocumentKeys reserve(Long memberId, Long reviewId, UUID attempt, boolean queued) {
        Review review = lock(memberId, reviewId);
        if (review.isAnalyzing()) {
            throw new BusinessException(ErrorCode.REVIEW_PROCESSING);
        }
        if (review.getStatus() != ReviewStatus.IN_PROGRESS || review.getCurrentStep() != ReviewStep.DOC_UPLOAD) {
            throw new BusinessException(ErrorCode.INVALID_REVIEW_STATUS);
        }
        var keys = documentKeys(reviewId);
        if (queued) {
            lease.enqueue(reviewId, attempt);
            jobs.insert(attempt, reviewId);
        } else {
            lease.start(reviewId, attempt);
        }
        return keys;
    }

    private DocumentKeys documentKeys(Long reviewId) {
        return new DocumentKeys(key(reviewId, DocumentType.TERMS), key(reviewId, DocumentType.PRODUCT_GUIDE));
    }

    private List<CreatedQuestion> persist(
            Long memberId, Long reviewId, List<Draft> generated, UUID attempt, UUID jobId, long started) {
        Review review = lock(memberId, reviewId);
        if (generated.isEmpty()) {
            remaining(started);
        }
        if (!finish(reviewId, attempt, jobId, true)) {
            throw new BusinessException(ErrorCode.REVIEW_PROCESSING);
        }
        if (generated.isEmpty()) {
            remaining(started);
            return List.of();
        }
        var result = new ArrayList<CreatedQuestion>();
        for (Draft draft : generated) {
            Question question = questions.save(Question.builder()
                    .review(review)
                    .sourceType(QuestionSourceType.valueOf(draft.sourceType().name()))
                    .questionText(draft.text())
                    .generationReason(draft.generationReason())
                    .build());
            if (!draft.productGuideEvidence().isEmpty()) {
                question.assignKeyPhrases(String.join(
                        "\n",
                        draft.productGuideEvidence().stream()
                                // 핵심 문구는 줄마다 하나다. 발췌 안의 줄바꿈은 공백으로 바꿔 조각나지 않게 한다 (이슈 #135)
                                .map(quote ->
                                        quote.text().replaceAll("\\s+", " ").strip())
                                .filter(text -> !text.isEmpty())
                                .toList()));
            }
            for (var evidence : draft.termsEvidence()) {
                evidences.save(QuestionEvidence.builder()
                        .question(question)
                        .sourcePage(evidence.quote().startPage())
                        .evidenceText(formatTermsEvidence(evidence))
                        .build());
            }
            for (var evidence : draft.productGuideEvidence()) {
                evidences.save(QuestionEvidence.builder()
                        .question(question)
                        .sourcePage(evidence.startPage())
                        .evidenceText("[상품설명서 근거]\n" + evidence.text())
                        .build());
            }
            for (CaseEvidence evidence : draft.caseEvidence()) {
                if (evidence.chunkId() == null) {
                    throw new BusinessException(ErrorCode.AI_CALL_FAILED);
                }
                evidences.save(QuestionEvidence.builder()
                        .question(question)
                        .caseChunkId(evidence.chunkId())
                        .evidenceText(evidence.quote())
                        .build());
            }
            var ordered = new ArrayList<>(draft.options());
            java.util.Collections.shuffle(ordered, new java.util.Random(question.getId()));
            var savedOptions = new ArrayList<CreatedOption>();
            for (int index = 0; index < ordered.size(); index++) {
                Option option = ordered.get(index);
                String optionKey = OPTION_KEYS.get(index);
                options.save(QuestionOption.builder()
                        .question(question)
                        .optionKey(optionKey)
                        .optionText(option.value())
                        .correct(option.correct())
                        .critical(option.critical())
                        .build());
                savedOptions.add(new CreatedOption(optionKey, option.value(), option.correct(), option.critical()));
            }
            result.add(new CreatedQuestion(
                    question.getId(), question.getQuestionText(), question.getSourceType(), savedOptions));
        }
        return List.copyOf(result);
    }

    private String formatTermsEvidence(QuestionDraftOutput.TermsEvidence evidence) {
        var reference = new StringBuilder("[약관 근거] ").append(evidence.number());
        if (evidence.title() != null && !evidence.title().isBlank()) {
            reference.append(" ").append(evidence.title());
        }
        if (evidence.paragraph() != null && !evidence.paragraph().isBlank()) {
            reference.append(" ").append(evidence.paragraph());
        }
        if (evidence.subparagraph() != null && !evidence.subparagraph().isBlank()) {
            reference.append(" ").append(evidence.subparagraph());
        }
        return reference.append("\n").append(evidence.quote().text()).toString();
    }

    private boolean finish(Long reviewId, UUID attempt, UUID jobId, boolean succeeded) {
        if (!lease.finish(reviewId, attempt, succeeded)) {
            return false;
        }
        if (jobId != null && !jobs.finish(jobId, attempt, succeeded)) {
            throw new IllegalStateException("Review analysis job changed during completion");
        }
        return true;
    }

    private void release(Long reviewId, UUID attempt, UUID jobId, Throwable failure) {
        boolean interrupted = Thread.interrupted();
        try {
            transaction.executeWithoutResult(status -> finish(reviewId, attempt, jobId, false));
        } catch (RuntimeException recoveryFailure) {
            if (failure != null) {
                recoveryFailure.addSuppressed(failure);
            }
            throw recoveryFailure;
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private Review lock(Long memberId, Long reviewId) {
        return reviews.lockOwnedForAnalysis(reviewId, memberId)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
    }

    private String key(Long reviewId, DocumentType type) {
        return documents
                .findTopByReviewIdAndDocumentTypeOrderByVersionDesc(reviewId, type)
                .orElseThrow(() -> new BusinessException(ErrorCode.REQUIRED_DOCUMENT_MISSING))
                .getS3Path();
    }

    private Duration reasonRewriteTimeout(long started) {
        var limit = requestTimeout == null || requestTimeout.compareTo(REASON_REWRITE_TIMEOUT) > 0
                ? REASON_REWRITE_TIMEOUT
                : requestTimeout;
        if (Thread.currentThread().isInterrupted()
                || (totalTimeout != null
                        && totalTimeout.toNanos() - (System.nanoTime() - started)
                                < limit.plus(REASON_REWRITE_SAVE_RESERVE).toNanos())) {
            return null;
        }
        return limit;
    }

    private Duration remaining(long started) {
        if (Thread.currentThread().isInterrupted()) {
            throw deadlineExceeded();
        }
        if (totalTimeout == null) {
            return requestTimeout;
        }
        long nanos = totalTimeout.toNanos() - (System.nanoTime() - started);
        if (nanos <= 0) {
            throw deadlineExceeded();
        }
        return Duration.ofNanos(requestTimeout == null ? nanos : Math.min(nanos, requestTimeout.toNanos()));
    }

    private BusinessException deadlineExceeded() {
        return new BusinessException(ErrorCode.AI_CALL_FAILED, Map.of("reason", "ANALYSIS_DEADLINE_EXCEEDED"));
    }

    public record Result(ProductAnalysis productAnalysis, List<CreatedQuestion> questions) {
        public Result {
            questions = List.copyOf(questions);
        }
    }

    public record CreatedQuestion(
            Long questionId, String questionText, QuestionSourceType sourceType, List<CreatedOption> options) {
        public CreatedQuestion {
            options = List.copyOf(options);
        }
    }

    public record CreatedOption(String optionKey, String optionText, boolean correct, boolean critical) {}

    private record SectionFailure(String stage, String reason) {}

    private record SearchResult(List<DisputeHit> hits, BusinessException unrecoveredFailure) {}

    private record QueryResults(List<List<DisputeHit>> hits, BusinessException unrecoveredFailure) {}

    private record DocumentKeys(String terms, String productGuide) {}
}
