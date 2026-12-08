package com.sona.api.global.llm;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

/** resources/prompts/{name}_{version}.md 를 읽어 {{key}} 자리에 값을 넣는다. 버전을 주지 않으면 v1 */
@Component
public class PromptTemplates {

    private static final String VERSION = "v1";
    private final Map<String, String> cache = new ConcurrentHashMap<>();

    public String render(String name, Map<String, String> values) {
        return render(name, VERSION, values);
    }

    /** 프롬프트를 바꿀 때 새 버전 파일을 만들고 설정으로 고른다 (AGENTS.md). 예: render("revision_suggest", "v2", …) */
    public String render(String name, String version, Map<String, String> values) {
        String text = cache.computeIfAbsent(name + "_" + version, this::load);
        for (Map.Entry<String, String> e : values.entrySet()) {
            text = text.replace("{{" + e.getKey() + "}}", e.getValue() == null ? "" : e.getValue());
        }
        return text;
    }

    private String load(String versionedName) {
        String path = "prompts/" + versionedName + ".md";
        try (InputStream in = new ClassPathResource(path).getInputStream()) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("프롬프트 파일을 읽지 못했습니다: " + path, e);
        }
    }
}
