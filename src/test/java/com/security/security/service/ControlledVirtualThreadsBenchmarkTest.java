package com.security.security.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.lang.management.ThreadMXBean;
import java.util.ArrayList;
import java.util.DoubleSummaryStatistics;
import java.util.List;
import java.util.concurrent.*;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Controlled 5-run JVM Concurrency Benchmark comparing FixedThreadPool vs Java 21 Virtual Threads
 * on the exact same JVM configuration, measuring real wall-clock latency, throughput (RPS),
 * peak live platform threads, and MemoryMXBean heap/non-heap usage (no synthetic 1MB/thread estimates).
 */
@DisplayName("SecWiki-Bench: Controlled 5-Run Virtual Threads Benchmark")
class ControlledVirtualThreadsBenchmarkTest {

    private static final Logger log = LoggerFactory.getLogger(ControlledVirtualThreadsBenchmarkTest.class);
    private static final int RUNS = 5;

    private record RunMetric(double durationSec, double rps, int peakThreadsDelta, double heapDeltaMb, double nonHeapDeltaMb) {}

    @Test
    @DisplayName("Controlled Experiment A (Semaphore=5) & B (500 concurrent I/O tasks), 5 repeated runs")
    void runControlledVirtualThreadsExperiments() throws Exception {
        Runtime runtime = Runtime.getRuntime();
        log.info("JVM: {} | Java: {} | MaxHeapMB: {} | CPUs: {}",
                System.getProperty("java.vm.name"),
                System.getProperty("java.version"),
                runtime.maxMemory() / (1024 * 1024),
                runtime.availableProcessors());

        // Warmup
        executeBatch(true, 5, 20, 10, 5);
        executeBatch(false, 5, 20, 10, 5);

        // Experiment A: Semaphore-capped workload (mirrors GeminiMultimodalService Semaphore(5))
        // 50 tasks x 30ms I/O latency, concurrency capped at 5
        List<RunMetric> expAPlatform = new ArrayList<>();
        List<RunMetric> expAVirtual = new ArrayList<>();
        for (int r = 0; r < RUNS; r++) {
            expAPlatform.add(executeBatch(false, 5, 50, 30, 5));
            expAVirtual.add(executeBatch(true, 5, 50, 30, 5));
        }

        // Experiment B: High-concurrency I/O-bound workload (mirrors 500 concurrent RAG/chat queries)
        // 500 tasks x 50ms simulated I/O latency: FixedThreadPool(50) vs FixedThreadPool(500) vs VirtualThreads
        List<RunMetric> expBPlatform = new ArrayList<>();
        List<RunMetric> expBPlatform500 = new ArrayList<>();
        List<RunMetric> expBVirtual = new ArrayList<>();
        for (int r = 0; r < RUNS; r++) {
            expBPlatform.add(executeBatch(false, 50, 500, 50, 0));
            expBPlatform500.add(executeBatch(false, 500, 500, 50, 0));
            expBVirtual.add(executeBatch(true, 50, 500, 50, 0));
        }

        logSummary("Exp A (50 tasks x 30ms I/O, Semaphore=5) - FixedThreadPool(5)", expAPlatform);
        logSummary("Exp A (50 tasks x 30ms I/O, Semaphore=5) - VirtualThreads+Sem(5)", expAVirtual);
        logSummary("Exp B (500 tasks x 50ms I/O, Uncapped)   - FixedThreadPool(50)", expBPlatform);
        logSummary("Exp B (500 tasks x 50ms I/O, Uncapped)   - FixedThreadPool(500)", expBPlatform500);
        logSummary("Exp B (500 tasks x 50ms I/O, Uncapped)   - VirtualThreads", expBVirtual);

        double avgRpsBPlatform = expBPlatform.stream().mapToDouble(RunMetric::rps).average().orElse(0);
        double avgRpsBVirtual = expBVirtual.stream().mapToDouble(RunMetric::rps).average().orElse(0);
        assertThat(avgRpsBVirtual).isGreaterThan(avgRpsBPlatform);
    }

    private RunMetric executeBatch(boolean useVirtual, int poolSize, int totalTasks, int ioMs, int semaphoreLimit) throws Exception {
        ThreadMXBean threadBean = ManagementFactory.getThreadMXBean();
        MemoryMXBean memoryBean = ManagementFactory.getMemoryMXBean();

        System.gc();
        Thread.sleep(50);

        int threadsBefore = threadBean.getThreadCount();
        long heapBefore = memoryBean.getHeapMemoryUsage().getUsed();
        long nonHeapBefore = memoryBean.getNonHeapMemoryUsage().getUsed();
        Semaphore sem = semaphoreLimit > 0 ? new Semaphore(semaphoreLimit) : null;

        ExecutorService executor = useVirtual
                ? Executors.newVirtualThreadPerTaskExecutor()
                : Executors.newFixedThreadPool(poolSize);

        int peakThreads = threadsBefore;
        long startNs = System.nanoTime();
        List<Future<Integer>> futures = new ArrayList<>(totalTasks);
        for (int i = 0; i < totalTasks; i++) {
            futures.add(executor.submit(() -> {
                if (sem != null) {
                    sem.acquire();
                }
                try {
                    Thread.sleep(ioMs);
                    return threadBean.getThreadCount();
                } finally {
                    if (sem != null) {
                        sem.release();
                    }
                }
            }));
        }
        for (Future<Integer> f : futures) {
            peakThreads = Math.max(peakThreads, f.get());
        }
        long endNs = System.nanoTime();

        long heapAfter = memoryBean.getHeapMemoryUsage().getUsed();
        long nonHeapAfter = memoryBean.getNonHeapMemoryUsage().getUsed();
        executor.shutdown();
        executor.awaitTermination(5, TimeUnit.SECONDS);

        double durationSec = (endNs - startNs) / 1_000_000_000.0;
        double rps = totalTasks / durationSec;
        int peakDelta = Math.max(0, peakThreads - threadsBefore);
        double heapDeltaMb = (heapAfter - heapBefore) / (1024.0 * 1024.0);
        double nonHeapDeltaMb = (nonHeapAfter - nonHeapBefore) / (1024.0 * 1024.0);
        return new RunMetric(durationSec, rps, peakDelta, heapDeltaMb, nonHeapDeltaMb);
    }

    private void logSummary(String label, List<RunMetric> metrics) {
        double meanDur = mean(metrics.stream().mapToDouble(RunMetric::durationSec).toArray());
        double sdDur = stddev(metrics.stream().mapToDouble(RunMetric::durationSec).toArray(), meanDur);
        double meanRps = mean(metrics.stream().mapToDouble(RunMetric::rps).toArray());
        double sdRps = stddev(metrics.stream().mapToDouble(RunMetric::rps).toArray(), meanRps);
        double meanThreads = mean(metrics.stream().mapToDouble(RunMetric::peakThreadsDelta).toArray());
        double meanHeap = mean(metrics.stream().mapToDouble(RunMetric::heapDeltaMb).toArray());
        double meanNonHeap = mean(metrics.stream().mapToDouble(RunMetric::nonHeapDeltaMb).toArray());
        log.info("[{}] Dur: {} +/- {} s | RPS: {} +/- {} | +LiveThreads: {} | HeapDelta: {} MB | NonHeapDelta: {} MB",
                label,
                String.format("%.4f", meanDur), String.format("%.4f", sdDur),
                String.format("%.2f", meanRps), String.format("%.2f", sdRps),
                String.format("%.1f", meanThreads),
                String.format("%.2f", meanHeap),
                String.format("%.2f", meanNonHeap));
    }

    private double mean(double[] vals) {
        DoubleSummaryStatistics s = new DoubleSummaryStatistics();
        for (double v : vals) s.accept(v);
        return s.getAverage();
    }

    private double stddev(double[] vals, double mean) {
        double sum = 0;
        for (double v : vals) sum += (v - mean) * (v - mean);
        return Math.sqrt(sum / vals.length);
    }
}
