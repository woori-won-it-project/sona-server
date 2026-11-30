package com.sona.api.document.application.analysis;

record QuestionLimits(int caseBased, int misunderstanding, int total) {
    static final QuestionLimits DEFAULT = new QuestionLimits(10, 5, 15);

    QuestionLimits {
        if (caseBased < 0
                || misunderstanding < 0
                || total < 1
                || caseBased > total
                || misunderstanding > total
                || total > (long) caseBased + misunderstanding) {
            throw new IllegalArgumentException("Inconsistent analysis question limits");
        }
    }
}
