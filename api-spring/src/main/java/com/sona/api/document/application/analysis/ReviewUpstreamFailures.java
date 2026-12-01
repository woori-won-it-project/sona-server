package com.sona.api.document.application.analysis;

import com.sona.api.global.error.BusinessException;
import com.sona.api.global.error.ErrorCode;
import com.sona.api.global.openai.ResponsesClient;
import java.util.Map;

final class ReviewUpstreamFailures {
    private ReviewUpstreamFailures() {}

    static BusinessException failedResponse(ResponsesClient.Result result) {
        Map<String, Object> details = switch (result) {
            case ResponsesClient.Failure failure -> Map.of("reason", "UPSTREAM_" + failure.name());
            case ResponsesClient.HttpFailure http ->
                Map.of("reason", "UPSTREAM_HTTP_ERROR", "upstreamStatus", http.statusCode());
            case ResponsesClient.Incomplete ignored -> Map.of("reason", "UPSTREAM_INCOMPLETE");
            case ResponsesClient.Refused ignored -> Map.of("reason", "UPSTREAM_REFUSED");
            case ResponsesClient.Completed ignored -> throw new IllegalArgumentException("Response already completed");
        };
        return new BusinessException(ErrorCode.AI_CALL_FAILED, details);
    }

    static boolean retryableResponse(ResponsesClient.Result result) {
        return result == ResponsesClient.Failure.TIMEOUT
                || result == ResponsesClient.Failure.TRANSPORT
                || (result instanceof ResponsesClient.HttpFailure http && retryableStatus(http.statusCode()));
    }

    static boolean retryableSearchFailure(BusinessException failure) {
        var details = failure.getDetails();
        if (failure.getErrorCode() != ErrorCode.AI_CALL_FAILED || details == null) {
            return false;
        }
        var reason = details.get("reason");
        return "EMBEDDING_TIMEOUT".equals(reason)
                || "EMBEDDING_TRANSPORT".equals(reason)
                || ("EMBEDDING_HTTP_ERROR".equals(reason)
                        && details.get("upstreamStatus") instanceof Integer status
                        && retryableStatus(status));
    }

    private static boolean retryableStatus(int status) {
        return status == 408 || (status >= 500 && status <= 599);
    }
}
