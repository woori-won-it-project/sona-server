package com.sona.api.dispute.search;

import com.sona.api.global.error.BusinessException;
import com.sona.api.global.error.ErrorCode;
import java.util.List;
import java.util.function.Function;
import org.springframework.dao.DataAccessException;

final class DefaultDisputeSearchService implements DisputeSearchService {
    private final Function<String, List<DisputeHit>> search;

    DefaultDisputeSearchService(Function<String, List<DisputeHit>> search) {
        this.search = search;
    }

    @Override
    public List<DisputeHit> search(String queryText) {
        if (queryText == null
                || queryText.codePoints().allMatch(c -> Character.isWhitespace(c) || Character.isSpaceChar(c))) {
            throw new BusinessException(ErrorCode.INVALID_INPUT);
        }
        try {
            return search.apply(queryText);
        } catch (DataAccessException failure) {
            throw new BusinessException(ErrorCode.INTERNAL_ERROR);
        }
    }
}
