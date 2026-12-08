package com.sona.api.experiment.application;

import com.sona.api.document.domain.Clause;
import com.sona.api.document.domain.ClauseRepository;
import com.sona.api.document.domain.Document;
import com.sona.api.document.domain.DocumentType;
import com.sona.api.experiment.domain.ExperimentDocument;
import com.sona.api.experiment.domain.ExperimentDocumentRepository;
import java.util.Optional;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/** 실험에 쓴 상품설명서와 그 글(조항을 순서대로 이은 것). 실험 실행과 리포트가 같은 글을 보게 한 곳에서 읽는다. */
@Component
@RequiredArgsConstructor
public class GuideTextReader {

    private final ExperimentDocumentRepository experimentDocumentRepository;
    private final ClauseRepository clauseRepository;

    /** 실험에 연결된 상품설명서 */
    public Optional<Document> guideOf(long experimentId) {
        return experimentDocumentRepository.findByExperimentId(experimentId).stream()
                .map(ExperimentDocument::getDocument)
                .filter(d -> d.getDocumentType() == DocumentType.PRODUCT_GUIDE)
                .findFirst();
    }

    /** 설명서 글: 조항을 순서대로 잇고, 제목이 있으면 [제목] 줄을 앞에 붙인다 */
    public String textOf(Document guide) {
        return clausesOf(guide).stream().map(GuideTextReader::clauseText).collect(Collectors.joining("\n"));
    }

    /** 설명서 조항 (순서대로). 근거 문장의 쪽을 찾을 때 쓴다 */
    public java.util.List<Clause> clausesOf(Document guide) {
        return clauseRepository.findByDocumentIdOrderBySequenceAsc(guide.getId());
    }

    /** 조항 하나의 글 ({@link #textOf} 가 이 글들을 줄바꿈으로 잇는다) */
    public static String clauseText(Clause c) {
        return c.getTitle() == null ? c.getContent() : "[" + c.getTitle() + "]\n" + c.getContent();
    }
}
