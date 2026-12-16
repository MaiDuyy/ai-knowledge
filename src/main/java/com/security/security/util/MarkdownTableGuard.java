package com.security.security.util;

import lombok.extern.slf4j.Slf4j;

import java.util.*;

/**
 * Protects Markdown tables during LLM merge operations.
 * Detects TABLE_ROW_LOSS_VIOLATION when row loss exceeds 20% on tables with >= 3 rows,
 * and repairs the table by reinjecting missing rows.
 */
@Slf4j
public final class MarkdownTableGuard {

    private static final double MAX_ALLOWED_LOSS_RATIO = 0.20;
    private static final int MIN_ROWS_FOR_GUARD = 3;

    private MarkdownTableGuard() {
        // Prevent instantiation
    }

    public record TableGuardResult(
            boolean violation,
            int oldRowCount,
            int newRowCount,
            int lostRowCount,
            double lossRatio,
            String content
    ) {}

    public static TableGuardResult guardAndRepair(String oldContent, String newContent) {
        if (oldContent == null || oldContent.isBlank() || newContent == null || newContent.isBlank()) {
            return new TableGuardResult(false, 0, 0, 0, 0.0, newContent != null ? newContent : "");
        }

        List<ParsedTable> oldTables = extractTables(oldContent);
        if (oldTables.isEmpty()) {
            return new TableGuardResult(false, 0, 0, 0, 0.0, newContent);
        }

        List<ParsedTable> newTables = extractTables(newContent);
        boolean anyViolation = false;
        int totalOldRows = 0;
        int totalNewRows = 0;
        int totalLostRows = 0;
        String repairedContent = newContent;

        for (ParsedTable oldTable : oldTables) {
            if (oldTable.dataRows.size() < MIN_ROWS_FOR_GUARD) {
                continue;
            }
            totalOldRows += oldTable.dataRows.size();

            // Find matching new table by header similarity or matching column keys
            ParsedTable matchedNewTable = findMatchingTable(oldTable, newTables);
            if (matchedNewTable == null) {
                // Whole table was lost!
                anyViolation = true;
                totalLostRows += oldTable.dataRows.size();
                log.warn("[TableGuard] TABLE_ROW_LOSS_VIOLATION: Table with header '{}' was entirely dropped ({} rows lost)",
                        oldTable.headerRow, oldTable.dataRows.size());
                // Append missing table at the end
                repairedContent = repairedContent + "\n\n" + oldTable.rawTableText;
                continue;
            }

            totalNewRows += matchedNewTable.dataRows.size();

            // Match data rows by primary key (first column content)
            Set<String> newKeys = new HashSet<>();
            for (String row : matchedNewTable.dataRows) {
                newKeys.add(extractRowKey(row));
            }

            List<String> missingRows = new ArrayList<>();
            for (String oldRow : oldTable.dataRows) {
                String key = extractRowKey(oldRow);
                if (!key.isEmpty() && !newKeys.contains(key)) {
                    missingRows.add(oldRow);
                }
            }

            double lossRatio = (double) missingRows.size() / oldTable.dataRows.size();
            totalLostRows += missingRows.size();

            if (lossRatio > MAX_ALLOWED_LOSS_RATIO) {
                anyViolation = true;
                log.warn("[TableGuard] TABLE_ROW_LOSS_VIOLATION: Table '{}' lost {}/{} rows (loss ratio: {:.2f} > 20%)",
                        oldTable.headerRow, missingRows.size(), oldTable.dataRows.size(), lossRatio);

                // Repair table by re-inserting missing rows before the end of the new table
                repairedContent = repairTableInContent(repairedContent, matchedNewTable, missingRows);
            }
        }

        double overallLossRatio = totalOldRows > 0 ? (double) totalLostRows / totalOldRows : 0.0;
        return new TableGuardResult(anyViolation, totalOldRows, totalNewRows, totalLostRows, overallLossRatio, repairedContent);
    }

    private static String repairTableInContent(String content, ParsedTable table, List<String> missingRows) {
        if (missingRows.isEmpty() || !content.contains(table.rawTableText)) {
            return content;
        }

        StringBuilder repairedTable = new StringBuilder(table.rawTableText);
        for (String missingRow : missingRows) {
            repairedTable.append("\n").append(missingRow);
        }

        return content.replace(table.rawTableText, repairedTable.toString());
    }

    private static ParsedTable findMatchingTable(ParsedTable target, List<ParsedTable> candidateTables) {
        String targetHeaderKey = extractRowKey(target.headerRow);
        for (ParsedTable cand : candidateTables) {
            if (cand.headerRow.equalsIgnoreCase(target.headerRow)) {
                return cand;
            }
            if (!targetHeaderKey.isEmpty() && extractRowKey(cand.headerRow).equalsIgnoreCase(targetHeaderKey)) {
                return cand;
            }
        }
        // Fallback: match by overlap of column names
        for (ParsedTable cand : candidateTables) {
            if (haveSimilarHeaders(target.headerRow, cand.headerRow)) {
                return cand;
            }
        }
        return null;
    }

    private static boolean haveSimilarHeaders(String h1, String h2) {
        Set<String> s1 = new HashSet<>(Arrays.asList(h1.toLowerCase().split("\\s*\\|\\s*")));
        Set<String> s2 = new HashSet<>(Arrays.asList(h2.toLowerCase().split("\\s*\\|\\s*")));
        s1.remove("");
        s2.remove("");
        int intersection = 0;
        for (String c : s1) {
            if (s2.contains(c)) intersection++;
        }
        return intersection >= 2;
    }

    public static String extractRowKey(String row) {
        if (row == null || !row.contains("|")) return "";
        String[] parts = row.split("\\|");
        for (String p : parts) {
            String trimmed = p.trim().toLowerCase();
            if (!trimmed.isEmpty()) {
                return trimmed;
            }
        }
        return "";
    }

    public static List<ParsedTable> extractTables(String markdown) {
        List<ParsedTable> tables = new ArrayList<>();
        if (markdown == null || markdown.isBlank()) return tables;

        String[] lines = markdown.split("\\r?\\n");
        int i = 0;
        while (i < lines.length) {
            String line = lines[i].trim();
            if (isTableHeaderOrRow(line) && i + 1 < lines.length && isTableSeparator(lines[i + 1].trim())) {
                String header = line;
                String separator = lines[i + 1].trim();
                List<String> dataRows = new ArrayList<>();
                StringBuilder rawTable = new StringBuilder();
                rawTable.append(lines[i]).append("\n").append(lines[i + 1]);

                int j = i + 2;
                while (j < lines.length && isTableHeaderOrRow(lines[j].trim())) {
                    dataRows.add(lines[j].trim());
                    rawTable.append("\n").append(lines[j]);
                    j++;
                }

                tables.add(new ParsedTable(header, separator, dataRows, rawTable.toString()));
                i = j;
            } else {
                i++;
            }
        }
        return tables;
    }

    private static boolean isTableHeaderOrRow(String line) {
        return line.startsWith("|") && line.endsWith("|") && line.length() >= 3;
    }

    private static boolean isTableSeparator(String line) {
        if (!isTableHeaderOrRow(line)) return false;
        String inside = line.substring(1, line.length() - 1);
        String[] parts = inside.split("\\|");
        for (String p : parts) {
            String t = p.trim();
            if (!t.matches("^[\\-:]+$")) {
                return false;
            }
        }
        return true;
    }

    public static class ParsedTable {
        public final String headerRow;
        public final String separatorRow;
        public final List<String> dataRows;
        public final String rawTableText;

        public ParsedTable(String headerRow, String separatorRow, List<String> dataRows, String rawTableText) {
            this.headerRow = headerRow;
            this.separatorRow = separatorRow;
            this.dataRows = dataRows;
            this.rawTableText = rawTableText;
        }
    }
}

