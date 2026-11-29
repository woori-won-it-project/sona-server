package com.sona.api.document.application.analysis;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.springframework.core.io.ClassPathResource;

final class AnalysisPrompt {
    private AnalysisPrompt() {}

    static String read(String filename) {
        try (var input = new ClassPathResource("prompts/" + filename).getInputStream()) {
            return new String(input.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException failure) {
            throw new IllegalStateException("Could not load analysis prompt", failure);
        }
    }
}
