package com.sona.api.document.application.analysis;

import com.sona.api.dispute.search.DisputeHit;
import com.sona.api.document.application.analysis.QuestionDraftOutput.CaseEvidence;
import com.sona.api.document.application.analysis.QuestionDraftOutput.Draft;
import com.sona.api.document.application.analysis.QuestionDraftOutput.Option;
import com.sona.api.document.application.analysis.QuestionDraftOutput.Quote;
import com.sona.api.document.application.analysis.QuestionDraftOutput.SourceType;
import com.sona.api.document.application.analysis.SectionQuestionGeneration.Question;
import com.sona.api.document.application.analysis.SectionQuestionReview.Reviewed;
import com.sona.api.document.application.analysis.SectionText.Line;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * section 방식 최종 문항 → pdf 방식과 같은 저장 형식({@link Draft}). 저장·보기 순서 섞기·A/B/C 키는 {@link
 * ReviewQuestionAnalysisService} 의 기존 저장 코드가 그대로 한다.
 *
 * <ul>
 *   <li>상품설명서 근거: 생성 때 구간 글에서 글자 그대로인지 확인한 근거 문구 + 그 문구가 있는 쪽. 쪽은 실험 때 페르소나가 읽을 쪽을 고르는 데 쓰인다
 *       (#90). 쪽을 못 찾으면 근거 문장으로 다시 찾고, 그래도 없으면 그 문항은 저장하지 않는다
 *   <li>판례 근거: 문항이 나온 구간에서 찾은 판례 중 caseKeys 에 있는 것. 가장 가까운 조각 ID 와 그 글 복사본을 저장한다
 *   <li>약관 근거: 없음 (section 방식은 약관을 읽지 않는다)
 * </ul>
 */
final class SectionDrafts {
    private static final Logger log = LoggerFactory.getLogger(SectionDrafts.class);

    private SectionDrafts() {}

    static List<Draft> from(List<Reviewed> chosen, Map<Integer, List<DisputeHit>> casesByItem, List<Line> lines) {
        var drafts = new ArrayList<Draft>();
        for (Reviewed reviewed : chosen) {
            Question q = reviewed.item().question();
            Integer page = page(q.evidenceQuote(), lines);
            if (page == null) {
                page = page(q.evidenceSentence(), lines);
            }
            if (page == null) {
                log.warn(
                        "Section draft skipped: item={}, reason=EVIDENCE_PAGE_NOT_FOUND",
                        reviewed.item().id());
                continue;
            }
            var options = q.options().stream()
                    .map(o -> new Option(o.value(), o.correct(), o.critical()))
                    .toList();
            var hits = casesByItem.getOrDefault(reviewed.item().id(), List.of());
            var caseEvidence = new ArrayList<CaseEvidence>();
            for (String key : q.caseKeys()) {
                hits.stream()
                        .filter(h -> h.caseKey().equals(key))
                        .findFirst()
                        .ifPresent(h -> caseEvidence.add(new CaseEvidence(key, h.bestChunkText(), h.bestChunkId())));
            }
            drafts.add(new Draft(
                    SourceType.CASE_BASED,
                    q.questionText(),
                    q.answerReason(),
                    options,
                    List.copyOf(caseEvidence),
                    List.of(),
                    List.of(new Quote(q.evidenceQuote(), page, page))));
        }
        return List.copyOf(drafts);
    }

    /** 공백을 뺀 글에서 문구가 처음 나오는 쪽. 없으면 null */
    static Integer page(String quote, List<Line> lines) {
        if (quote == null) {
            return null;
        }
        String target = SectionSegments.compact(quote);
        if (target.isEmpty()) {
            return null;
        }
        var whole = new StringBuilder();
        var pageAt = new ArrayList<Integer>();
        for (Line line : lines) {
            String c = SectionSegments.compact(line.text());
            whole.append(c);
            for (int i = 0; i < c.length(); i++) {
                pageAt.add(line.page());
            }
        }
        int at = whole.indexOf(target);
        return at < 0 ? null : pageAt.get(at);
    }
}
