INSERT INTO dispute_case (id, doc_kind, source_key, category, title, source_url, summary, complaint, dispute_issue,
                          decision_reason, consumer_warning) VALUES
    (9001, 'CASE', '101', '보험', 'Example case', 'https://example.invalid/c101', NULL, 'complaint', 'issue', 'reason', 'warning'),
    (9002, 'STANDARD', '20', '보험', 'Example standard', 'https://example.invalid/s20', 'standard summary', NULL, NULL, NULL, NULL),
    (9003, 'DECISION', '64812-1', '보험', 'Example decision', 'https://example.invalid/d64812-1', NULL, NULL, NULL, NULL, NULL),
    (9004, 'CASE', '104', '은행·중소서민', 'Other category', 'https://example.invalid/c104', NULL, NULL, NULL, NULL, NULL),
    (9005, 'CASE', '105', '보험', 'No embedding', 'https://example.invalid/c105', NULL, NULL, NULL, NULL, NULL),
    (9006, 'DECISION', '9006', '보험', 'Only excluded chunks', 'https://example.invalid/d9006', NULL, NULL, NULL, NULL, NULL),
    (9007, 'PRECEDENT', '9007', '보험', 'Unsupported kind', 'https://example.invalid/other', NULL, NULL, NULL, NULL, NULL),
    (9008, 'CASE', NULL, '보험', 'Legacy key', 'https://example.invalid/legacy', NULL, NULL, NULL, NULL, NULL);

INSERT INTO case_chunk (id, dispute_case_id, chunk_type, chunk_index, content, content_hash, char_count, embedding, embedding_model)
SELECT id, dispute_id, kind, idx, content, repeat('0', 64), length(content),
       CASE WHEN x IS NOT NULL
            THEN CAST((ARRAY[x::real, y::real] || array_fill(0::real, ARRAY[1534])) AS vector)
       END,
       CASE WHEN x IS NOT NULL THEN 'text-embedding-3-small' END
FROM (VALUES
    (10011, 9001, 'CASE_BODY', 0, 'unrelated', 1.0, 0.0),
    (10012, 9001, 'CASE_BODY', 1, E'claim\nline', 0.8, 0.6),
    (10013, 9001, 'CASE_BODY', 2, 'claim again', 0.8, 0.6),
    (10021, 9002, 'STANDARD_SUMMARY', 0, 'claim', 1.0, 0.0),
    (10031, 9003, 'DECISION_SUMMARY', 0, 'unrelated decision', 0.8, 0.6),
    (10032, 9003, 'DECISION_CLAUSE', 0, 'claim', 1.0, 0.0),
    (10001, 9004, 'CASE_BODY', 0, 'claim', 1.0, 0.0),
    (10051, 9005, 'CASE_BODY', 0, 'claim', NULL, NULL),
    (10061, 9006, 'DECISION_CLAUSE', 0, 'claim', 1.0, 0.0),
    (10002, 9007, 'CASE_BODY', 0, 'claim', 1.0, 0.0),
    (10081, 9008, 'CASE_BODY', 0, 'unrelated', 0.0, 1.0)
) AS chunks(id, dispute_id, kind, idx, content, x, y);
