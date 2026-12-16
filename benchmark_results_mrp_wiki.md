# SecWiki-Bench v2 — MRP & WikiLink Benchmark Report

**Generated:** 2026-12-10T10:55:12.673648600Z

**Methodology:** [Ragas, TruLens, GERBIL, LLMStructBench, AgentBench]

---

## 1. MRP Pipeline Accuracy (Ragas / TruLens / LLMStructBench)

| Metric | Value |
|--------|-------|
| `goldenManifestVersion` | 2.0 |
| `goldenDocumentCount` | 40.0000 |

## 2. WikiLink Entity Linking (GERBIL)

_No data recorded._

## 3. Agent Robustness (AgentBench)

| Metric | Value |
|--------|-------|
| `reduceSchemaCompliance` | 1.0000 |
| `stateMachineCompliance` | 1.0000 |
| `mapSchemaCompliance` | 1.0000 |
| `failureRecoveryHandled` | 1.0000 |
| `retrySuccessRate` | 1.0000 |
| `goldenDocumentCount` | 40.0000 |

**Details:**

```json
{
  "statusFlow" : "PROCESSING -> PENDING_REVIEW -> DONE",
  "virtualThreadChunksDone" : 1,
  "invalidMapSchemaCompliance" : 0.2,
  "errorChunksOnLlmFailure" : 1,
  "retryAttempts" : 2
}
```

---

## Summary Scorecard

| Suite | Key Metric | Value | Threshold | Status |
|-------|-----------|-------|-----------|--------|
| MRP | faithfulness | N/A | 0.9 | SKIP |
| MRP | groundedness | N/A | 0.9 | SKIP |
| MRP | answerRelevancy | N/A | 0.6 | SKIP |
| MRP | extractionF1 | N/A | 0.7 | SKIP |
| WikiLink | linkF1 | N/A | 0.8 | SKIP |
| WikiLink | nilCount | N/A | 0.0 | SKIP |
| Robustness | retrySuccessRate | 1.000 | 1.0 | PASS |
| Robustness | stateMachineCompliance | 1.000 | 1.0 | PASS |

## Methodology Reference

| Framework | Metrics | Purpose |
|-----------|---------|----------|
| Ragas | faithfulness (atomic claims), answerRelevancy, extractionF1 | Extraction & hallucination |
| TruLens | groundedness, llmJudgeScoreAvg | Claim verification |
| GERBIL | linkPrecision, linkRecall, linkF1, nilCount | Entity linking |
| LLMStructBench | mapSchemaCompliance, reduceSchemaCompliance | JSON schema |
| AgentBench | retrySuccessRate, stateMachineCompliance | E2E resilience |

---

*Artifacts: `benchmark/mrp-wiki/2026-12-10_17-55/mrp-wiki-benchmark-report.json`, `benchmark/mrp-wiki/2026-12-10_17-55/mrp-wiki-benchmark-report.md`, `benchmark/mrp-wiki/latest/manifest.json`*
