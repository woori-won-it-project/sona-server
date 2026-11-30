package com.sona.api.question.application;

@FunctionalInterface
public interface ManualQuestionValidator {
    void validate(String questionText, String termsKey, boolean suggestCorrection);
}
