-- Spring AI 1.x -> 2.1.0 migration for JdbcChatMemoryRepository
-- Spring AI 2.1.0 added sequence_id to SPRING_AI_CHAT_MEMORY and orders queries by sequence_id.
-- schema-postgresql.sql uses CREATE TABLE IF NOT EXISTS, so pre-existing 1.x tables miss sequence_id.

BEGIN;

ALTER TABLE ai_knowledge.spring_ai_chat_memory
    ADD COLUMN IF NOT EXISTS sequence_id BIGINT;

WITH numbered AS (
    SELECT ctid,
           ROW_NUMBER() OVER (
               PARTITION BY conversation_id
               ORDER BY "timestamp" ASC, ctid ASC
           ) - 1 AS seq
    FROM ai_knowledge.spring_ai_chat_memory
)
UPDATE ai_knowledge.spring_ai_chat_memory t
SET sequence_id = n.seq
FROM numbered n
WHERE t.ctid = n.ctid
  AND t.sequence_id IS NULL;

ALTER TABLE ai_knowledge.spring_ai_chat_memory
    ALTER COLUMN sequence_id SET NOT NULL;

CREATE INDEX IF NOT EXISTS SPRING_AI_CHAT_MEMORY_CONVERSATION_ID_SEQUENCE_ID_IDX
    ON ai_knowledge.spring_ai_chat_memory(conversation_id, sequence_id);

COMMIT;
