ALTER TABLE reviews
    ADD COLUMN analysis_phase VARCHAR(32)
        CHECK (analysis_phase IN ('READING_DOCUMENTS', 'SELECTING_TARGETS', 'GENERATING_QUESTIONS',
                                   'REVIEWING_QUESTIONS', 'FINALIZING'));
