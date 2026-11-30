package com.sona.api.review.api;

import com.sona.api.global.auth.LoginMember;
import com.sona.api.global.response.MessageResponse;
import com.sona.api.review.application.ReviewDeletionService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/reviews")
@RequiredArgsConstructor
public class ReviewDeletionController {

    private final ReviewDeletionService deletions;

    @Operation(summary = "본인 검수 삭제 (7)")
    @DeleteMapping("/{reviewId}")
    public MessageResponse delete(@Parameter(hidden = true) @LoginMember Long memberId, @PathVariable Long reviewId) {
        deletions.deleteOwned(memberId, reviewId);
        return MessageResponse.of("검수가 삭제되었습니다.");
    }
}
