package com.sona.api.document.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sona.api.document.application.DocumentProductCheck.Mode;
import com.sona.api.document.application.DocumentProductCheck.NameReader;
import com.sona.api.document.application.DocumentProductCheck.Result;
import com.sona.api.document.application.DocumentStorage.UploadSource;
import com.sona.api.global.error.BusinessException;
import com.sona.api.global.error.ErrorCode;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/** 이슈 #126: 약관·상품설명서 상품명 판정과 모드 */
class DocumentProductCheckTest {

    static final String ANGEL = "무배당엔젤 New독특한암치료보험(갱신형)";
    static final String WON = "무배당우리WON하는암보험";

    /** 파일 내용을 상품명으로 읽는 가짜 리더 (빈 내용 = 못 뽑음) */
    static final NameReader BY_CONTENT = source -> {
        try (var input = source.open()) {
            String text = new String(input.readAllBytes(), StandardCharsets.UTF_8);
            return text.isEmpty() ? Optional.empty() : Optional.of(text);
        }
    };

    @Test
    void 다른_상품이면_block_모드에서_상품명을_넣어_거절한다() {
        var check = new DocumentProductCheck(Mode.BLOCK, BY_CONTENT);

        assertThatThrownBy(() -> check.check(null, file(ANGEL), file(WON)))
                .isInstanceOfSatisfying(BusinessException.class, failure -> {
                    assertThat(failure.getErrorCode()).isEqualTo(ErrorCode.DOCUMENT_PRODUCT_MISMATCH);
                    assertThat(failure.getMessage())
                            .isEqualTo("보험약관과 상품설명서가 같은 상품인지 확인해 주세요. 약관: " + ANGEL + " / 설명서: " + WON);
                    assertThat(failure.getDetails())
                            .isEqualTo(Map.of("termsProductName", ANGEL, "guideProductName", WON));
                });
    }

    @Test
    void 같은_상품이면_통과한다() {
        var check = new DocumentProductCheck(Mode.BLOCK, BY_CONTENT);

        assertThat(check.check(3L, file(WON), file("우리 WON 하는 암보험 상품요약서"))).isEqualTo(Result.MATCH);
    }

    @Test
    void 한쪽이라도_못_뽑으면_통과한다() {
        var check = new DocumentProductCheck(Mode.BLOCK, BY_CONTENT);
        UploadSource broken = () -> {
            throw new IOException("저장소에 약관이 없습니다");
        };

        assertThat(check.check(3L, file(""), file(WON))).isEqualTo(Result.UNKNOWN);
        assertThat(check.check(3L, broken, file(WON))).isEqualTo(Result.UNKNOWN);
    }

    @Test
    void warn_모드는_다른_상품도_막지_않는다() {
        var check = new DocumentProductCheck(Mode.WARN, BY_CONTENT);

        assertThat(check.check(null, file(ANGEL), file(WON))).isEqualTo(Result.MISMATCH);
    }

    @Test
    void off_모드는_파일을_읽지_않는다() {
        var reads = new AtomicInteger();
        var check = new DocumentProductCheck(Mode.OFF, source -> {
            reads.incrementAndGet();
            return Optional.of(ANGEL);
        });

        assertThat(check.check(null, file(ANGEL), file(WON))).isEqualTo(Result.UNKNOWN);
        assertThat(reads).hasValue(0);
    }

    @Test
    void 설정값은_대소문자를_가리지_않는다() {
        assertThat(new DocumentProductCheck(" warn ").check(null, file(""), file("")))
                .isEqualTo(Result.UNKNOWN);
        assertThatThrownBy(() -> new DocumentProductCheck("strict")).isInstanceOf(IllegalArgumentException.class);
    }

    static UploadSource file(String content) {
        return () -> new ByteArrayInputStream(content.getBytes(StandardCharsets.UTF_8));
    }
}
