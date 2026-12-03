package com.sona.api.document.application;

import com.sona.api.document.application.DocumentStorage.UploadSource;
import com.sona.api.global.error.BusinessException;
import com.sona.api.global.error.ErrorCode;
import java.io.IOException;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 약관과 상품설명서가 같은 상품인지 확인한다 (이슈 #126). 02 문서 등록과 10 수정본 등록(기존 약관과 비교)에서 쓴다.
 *
 * <p>둘 다 상품명을 뽑았고 다르면 {@code block} 모드에서 400 {@code DOCUMENT_PRODUCT_MISMATCH}. 한쪽이라도 못 뽑으면
 * 통과시킨다. 판정마다 {@code Product check:} 로그를 남겨 잘못 막은 사례를 찾을 수 있게 한다.
 */
@Slf4j
@Component
public class DocumentProductCheck {

    public enum Mode {
        OFF,
        WARN,
        BLOCK
    }

    public enum Result {
        MATCH,
        MISMATCH,
        UNKNOWN
    }

    @FunctionalInterface
    interface NameReader {
        Optional<String> read(UploadSource source) throws IOException;
    }

    private final Mode mode;
    private final NameReader reader;

    @Autowired
    public DocumentProductCheck(@Value("${sona.document.product-check.mode:block}") String mode) {
        this(Mode.valueOf(mode.strip().toUpperCase(Locale.ROOT)), ProductNames::read);
    }

    DocumentProductCheck(Mode mode, NameReader reader) {
        this.mode = mode;
        this.reader = reader;
    }

    /**
     * @param reviewId 로그용. 최초 등록은 검수가 아직 없어 {@code null}
     * @param terms 약관 PDF. 열 수 없으면 상품명을 못 뽑은 것으로 본다
     */
    public Result check(Long reviewId, UploadSource terms, UploadSource guide) {
        if (mode == Mode.OFF) {
            return Result.UNKNOWN;
        }
        Optional<String> termsName = name(reviewId, "terms", terms);
        Optional<String> guideName = name(reviewId, "guide", guide);
        Result result;
        if (termsName.isEmpty() || guideName.isEmpty()) {
            result = Result.UNKNOWN;
        } else if (ProductNames.sameProduct(termsName.get(), guideName.get())) {
            result = Result.MATCH;
        } else {
            result = Result.MISMATCH;
        }
        log.info(
                "Product check: result={}, termsName={}, guideName={}, reviewId={}, mode={}",
                result,
                termsName.orElse(null),
                guideName.orElse(null),
                reviewId,
                mode);
        if (result == Result.MISMATCH && mode == Mode.BLOCK) {
            throw new BusinessException(
                    ErrorCode.DOCUMENT_PRODUCT_MISMATCH,
                    "보험약관과 상품설명서가 같은 상품인지 확인해 주세요. 약관: %s / 설명서: %s".formatted(termsName.get(), guideName.get()),
                    Map.of("termsProductName", termsName.get(), "guideProductName", guideName.get()));
        }
        return result;
    }

    private Optional<String> name(Long reviewId, String which, UploadSource source) {
        Optional<String> name;
        try {
            name = reader.read(source);
        } catch (IOException | RuntimeException failure) {
            // 상품명을 못 읽었다고 업로드를 막지 않는다. PDF 구조는 앞에서 이미 확인했다
            log.warn("Product name read failed: reviewId={}, which={}", reviewId, which, failure);
            name = Optional.empty();
        }
        if (name.isEmpty()) {
            log.warn("Product name not found: reviewId={}, which={}", reviewId, which);
        }
        return name;
    }
}
