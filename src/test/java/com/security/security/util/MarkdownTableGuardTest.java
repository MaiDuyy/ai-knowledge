package com.security.security.util;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("MarkdownTableGuard Tests: Table Row Loss Violation & Automatic Row Repair")
class MarkdownTableGuardTest {

    @Test
    @DisplayName("guardAndRepair detects TABLE_ROW_LOSS_VIOLATION when >20% rows dropped and restores them")
    void testDetectAndRepairTableRowLoss() {
        String oldContent = """
                # System Configuration

                | Parameter | Default | Description |
                | :--- | :--- | :--- |
                | timeout | 30s | Request timeout |
                | retries | 3 | Retry count |
                | max_concurrency | 10 | Concurrency limit |
                | buffer_size | 4096 | Buffer size in bytes |
                | keep_alive | true | Keep alive connection |

                End of document.
                """;

        // LLM dropped 2 out of 5 rows (retries and buffer_size): loss ratio = 2/5 = 40% > 20%
        String newContent = """
                # System Configuration (Updated)

                | Parameter | Default | Description |
                | :--- | :--- | :--- |
                | timeout | 30s | Request timeout |
                | max_concurrency | 10 | Concurrency limit |
                | keep_alive | true | Keep alive connection |

                End of document.
                """;

        MarkdownTableGuard.TableGuardResult result = MarkdownTableGuard.guardAndRepair(oldContent, newContent);

        assertThat(result.violation()).isTrue();
        assertThat(result.oldRowCount()).isEqualTo(5);
        assertThat(result.newRowCount()).isEqualTo(3);
        assertThat(result.lostRowCount()).isEqualTo(2);
        assertThat(result.lossRatio()).isEqualTo(0.4);

        // Repaired content must contain the 2 missing rows restored into the table
        assertThat(result.content()).contains("| retries | 3 | Retry count |");
        assertThat(result.content()).contains("| buffer_size | 4096 | Buffer size in bytes |");
    }

    @Test
    @DisplayName("guardAndRepair does not flag violation when row loss is <= 20%")
    void testAcceptableRowLossNoViolation() {
        String oldContent = """
                | Feature | Status |
                | :--- | :--- |
                | Auth | OK |
                | Cache | OK |
                | Queue | OK |
                | Storage | OK |
                | Search | OK |
                """;

        // 1 row removed intentionally (1/5 = 20% <= 20%)
        String newContent = """
                | Feature | Status |
                | :--- | :--- |
                | Auth | OK |
                | Cache | OK |
                | Queue | OK |
                | Storage | OK |
                """;

        MarkdownTableGuard.TableGuardResult result = MarkdownTableGuard.guardAndRepair(oldContent, newContent);

        assertThat(result.violation()).isFalse();
        assertThat(result.lostRowCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("guardAndRepair restores entire table if LLM dropped it completely")
    void testEntireTableDroppedRestoration() {
        String oldContent = """
                # Overview
                | API | Method |
                | :--- | :--- |
                | /users | GET |
                | /auth | POST |
                | /items | GET |
                """;

        String newContent = """
                # Overview
                No tables provided by LLM.
                """;

        MarkdownTableGuard.TableGuardResult result = MarkdownTableGuard.guardAndRepair(oldContent, newContent);

        assertThat(result.violation()).isTrue();
        assertThat(result.lostRowCount()).isEqualTo(3);
        assertThat(result.content()).contains("| API | Method |");
        assertThat(result.content()).contains("| /users | GET |");
    }
}

