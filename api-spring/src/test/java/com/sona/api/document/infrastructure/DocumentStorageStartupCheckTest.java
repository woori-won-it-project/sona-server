package com.sona.api.document.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import com.sona.api.document.application.DocumentStorage;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/** 문서 저장소 설정이 없어도 컨텍스트는 뜨고, 저장소가 비활성인지 알 수 있다 (이슈 #82) */
class DocumentStorageStartupCheckTest {

    private final ApplicationContextRunner runner =
            new ApplicationContextRunner().withUserConfiguration(DocumentStorageStartupCheck.class);

    @Test
    void 저장소가_없으면_비활성으로_보고_컨텍스트는_뜬다() {
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context.getBean(DocumentStorageStartupCheck.class).isEnabled())
                    .isFalse();
        });
    }

    @Test
    void 저장소가_있으면_활성으로_본다() {
        runner.withBean(DocumentStorage.class, () -> mock(DocumentStorage.class))
                .run(context -> assertThat(context.getBean(DocumentStorageStartupCheck.class)
                                .isEnabled())
                        .isTrue());
    }
}
