package com.sona.api.question.application;

import com.sona.api.document.domain.DocumentType;
import java.util.List;

public interface ManualQuestionOptionGenerator {
    GeneratedQuestion generate(String questionText, String termsKey, String productGuideKey);

    record GeneratedOption(String value, boolean correct, boolean critical) {}

    record GeneratedQuestion(
            List<GeneratedOption> options,
            DocumentType evidenceDocument,
            int sourcePage,
            String evidenceText,
            List<String> keyPhrases) {
        public GeneratedQuestion {
            options = List.copyOf(options);
            keyPhrases = List.copyOf(keyPhrases);
        }
    }
}
