package com.sona.api.revision.api;

import com.sona.api.revision.domain.RevisionJobState;
import java.util.UUID;

/**
 * 수정 제안 만들기 접수 (이슈 #114). 결과는 상세 GET 의 generation 으로 폴링한다.
 *
 * @param status 새로 넣었으면 PENDING. 같은 문항에 진행 중 작업이 있었으면 그 작업의 상태
 */
public record RevisionJobResponse(UUID jobId, Long questionId, RevisionJobState status) {}
