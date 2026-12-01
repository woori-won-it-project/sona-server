package com.sona.api.global.llm;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openai.models.ReasoningEffort;
import com.openai.models.chat.completions.ChatCompletionCreateParams;
import com.sona.api.persona.ai.LlmPersonaAi;
import com.sona.api.persona.ai.PersonaAi;
import java.util.List;
import org.junit.jupiter.api.Test;

/** 실제 API 는 부르지 않고 요청 설정만 확인한다 (파일럿 common_llm.call_openai 와 같아야 한다, 이슈 #44) */
class OpenAiLlmClientTest {

    @Test
    void 생각을_끄는_호출은_reasoning_none() {
        ChatCompletionCreateParams raw = OpenAiLlmClient.params("gpt-6-luna", "글", PersonaAi.Memo.class, false, 4000)
                .rawParams();

        assertThat(raw.model().asString()).isEqualTo("gpt-6-luna");
        assertThat(raw.reasoningEffort()).contains(ReasoningEffort.NONE);
        assertThat(raw.messages()).hasSize(1);
    }

    @Test
    void 생각을_켜는_호출은_reasoning_medium() {
        ChatCompletionCreateParams raw = OpenAiLlmClient.params(
                        "gpt-6-luna", "글", LlmPersonaAi.OptionsOutput.class, true, 16000)
                .rawParams();

        assertThat(raw.reasoningEffort()).contains(ReasoningEffort.MEDIUM);
    }

    @Test
    void 출력_한도는_3배_최소_4000() {
        assertThat(OpenAiLlmClient.completionTokens(2000)).isEqualTo(6000);
        assertThat(OpenAiLlmClient.completionTokens(1000)).isEqualTo(4000);
        assertThat(OpenAiLlmClient.completionTokens(16000)).isEqualTo(48000);
        assertThat(OpenAiLlmClient.params("m", "글", PersonaAi.Memo.class, false, 4000)
                        .rawParams()
                        .maxCompletionTokens())
                .contains(12000L);
    }

    /** 페르소나 실험이 쓰는 응답 모양 5개 모두 strict JSON schema 로 바뀌어야 한다 (안 되면 요청을 만들 때 예외) */
    @Test
    void 응답_모양은_모두_strict_JSON_schema() {
        List<Class<?>> outputs = List.of(
                LlmPersonaAi.OptionsOutput.class,
                LlmPersonaAi.TermsOutput.class,
                LlmPersonaAi.TalkOutput.class,
                LlmPersonaAi.AnswersOutput.class,
                PersonaAi.Memo.class);
        for (Class<?> type : outputs) {
            var format = OpenAiLlmClient.params("m", "글", type, false, 1000)
                    .rawParams()
                    .responseFormat()
                    .orElseThrow();
            assertThat(format.isJsonSchema()).as(type.getSimpleName()).isTrue();
            assertThat(format.asJsonSchema().jsonSchema().strict())
                    .as(type.getSimpleName())
                    .contains(true);
        }
    }

    @Test
    void 키가_없으면_시작하지_않는다() {
        assertThatThrownBy(() -> new OpenAiLlmClient("", "gpt-6-luna", null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("OPENAI_API_KEY");
    }
}
