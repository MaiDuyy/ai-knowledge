package com.security.security.config;

import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import java.util.concurrent.CompletableFuture;

@Component
@Slf4j
@RequiredArgsConstructor
public class SearchIndexInitializer {

    private final JdbcTemplate jdbcTemplate;

    @PostConstruct
    public void createSearchIndexes() {
        // Run unaccent setup immediately if possible, or fallback safely
        try {
            initUnaccentFunction();
            initPgTrgmExtension();
        } catch (Exception e) {
            log.warn("[SearchIndexInitializer] Pre-init of unaccent function deferred to background: {}", e.getMessage());
        }

        CompletableFuture.runAsync(() -> {
            try {
                // Sleep for 5 seconds to allow Hibernate startup schema updates and transactions to complete
                Thread.sleep(5000);
                log.info("[SearchIndexInitializer] Creating/verifying indexes in background...");

                initUnaccentFunction();
            initPgTrgmExtension();

                jdbcTemplate.execute("""
                    CREATE INDEX IF NOT EXISTS idx_embeddings_chunk_text_fts
                        ON embeddings USING GIN (to_tsvector('simple', chunk_text))
                """);

                try {
                    jdbcTemplate.execute("""
                        CREATE INDEX IF NOT EXISTS idx_embeddings_chunk_text_unaccent_fts
                            ON embeddings USING GIN (to_tsvector('simple', immutable_unaccent(chunk_text)))
                    """);
                } catch (Exception e) {
                    log.warn("[SearchIndexInitializer] Could not create unaccent GIN index: {}", e.getMessage());
                }

                jdbcTemplate.execute("""
                    CREATE INDEX IF NOT EXISTS idx_embeddings_ws_chunk_type
                        ON embeddings (workspace_id, chunk_type)
                """);

                jdbcTemplate.execute("""
                    CREATE INDEX IF NOT EXISTS idx_documents_processing_stage
                        ON documents (processing_stage) WHERE processing_stage != 'IDLE'
                """);

                log.info("[SearchIndexInitializer] Full-text search and pipeline indexes created/verified in background");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                log.warn("[SearchIndexInitializer] Background index creation interrupted");
            } catch (Exception e) {
                log.warn("[SearchIndexInitializer] Could not create indexes in background (table may not exist yet): {}", e.getMessage());
            }
        });
    }

    private void initPgTrgmExtension() {
        try {
            jdbcTemplate.execute("CREATE EXTENSION IF NOT EXISTS pg_trgm");
            log.info("[SearchIndexInitializer] Initialized PostgreSQL pg_trgm extension");
        } catch (Exception e) {
            log.warn("[SearchIndexInitializer] pg_trgm extension unavailable: {}", e.getMessage());
        }
    }

    private void initUnaccentFunction() {
        try {
            jdbcTemplate.execute("CREATE EXTENSION IF NOT EXISTS unaccent");
            jdbcTemplate.execute("""
                CREATE OR REPLACE FUNCTION immutable_unaccent(text)
                RETURNS text AS $$
                    SELECT public.unaccent($1)
                $$ LANGUAGE sql IMMUTABLE PARALLEL SAFE;
            """);
            log.info("[SearchIndexInitializer] Initialized PostgreSQL unaccent and immutable_unaccent function");
        } catch (Exception e) {
            log.warn("[SearchIndexInitializer] unaccent extension unavailable ({}), installing fallback identity function", e.getMessage());
            try {
                jdbcTemplate.execute("""
                    CREATE OR REPLACE FUNCTION immutable_unaccent(text)
                    RETURNS text AS $$
                        SELECT $1
                    $$ LANGUAGE sql IMMUTABLE PARALLEL SAFE;
                """);
            } catch (Exception ex) {
                log.warn("[SearchIndexInitializer] Could not create fallback immutable_unaccent: {}", ex.getMessage());
            }
        }
    }
}
