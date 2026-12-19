package com.greytest.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class GenerationJobContextTest {
    @Test
    void scopedValueRestoresOuterLeaseAfterNestedFailure() {
        try (var scope = GenerationJobContext.openScope(null)) {
            GenerationJobContext.memoize("lease", () -> "outer");
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> GenerationJobContext.withValue("lease", "inner", () -> {
                assertThat(GenerationJobContext.<String>scopedValue("lease")).isEqualTo("inner");
                throw new IllegalStateException("failure");
            })).isInstanceOf(IllegalStateException.class);
            assertThat(GenerationJobContext.<String>scopedValue("lease")).isEqualTo("outer");
        }
        assertThat(GenerationJobContext.<String>scopedValue("lease")).isNull();
    }
    @Test
    void nestedScopeAndWorkersShareMetricsWithoutLeakingState() {
        try (var outer = GenerationJobContext.openScope(42L)) {
            GenerationJobContext.setSourceUpdateId(99L);
            GenerationJobContext.memoize("source", () -> "outer");
            try (var nested = GenerationJobContext.openScope(7L)) {
                assertThat(GenerationJobContext.actorUserId()).isEqualTo(42L);
                assertThat(GenerationJobContext.sourceUpdateId()).isEqualTo(99L);
                assertThat(GenerationJobContext.wrap(() -> {
                    GenerationJobContext.increment("providerCalls");
                    GenerationJobContext.recordDuration("stage", 123L);
                    return GenerationJobContext.memoize("source", () -> "worker");
                }).get()).isEqualTo("outer");
            }
            assertThat(GenerationJobContext.actorUserId()).isEqualTo(42L);
            assertThat(GenerationJobContext.metrics()).containsEntry("providerCalls", 1L).containsEntry("stageNanos", 123L);
        }
        assertThat(GenerationJobContext.actorUserId()).isNull();
        assertThat(GenerationJobContext.sourceUpdateId()).isNull();
        assertThat(GenerationJobContext.metrics()).isEmpty();
    }
    @AfterEach
    void clear() {
        GenerationJobContext.clear();
    }

    @Test
    void sharesJobInputsAcrossWorkersAndDropsThemBetweenJobs() {
        AtomicInteger loads = new AtomicInteger();
        LlmBatchExecutor executor = new LlmBatchExecutor(2);
        GenerationJobContext.bind(42L, ignored -> { });
        try {
            assertThat(executor.map(List.of(1, 2, 3, 4), ignored ->
                    GenerationJobContext.memoize("source", loads::incrementAndGet)))
                    .containsExactly(1, 1, 1, 1);
            assertThat(GenerationJobContext.memoize("source", loads::incrementAndGet)).isEqualTo(1);
            GenerationJobContext.clear();
            GenerationJobContext.bind(42L, ignored -> { });
            assertThat(GenerationJobContext.memoize("source", loads::incrementAndGet)).isEqualTo(2);
            GenerationJobContext.clear();
            assertThat(GenerationJobContext.memoize("source", loads::incrementAndGet)).isEqualTo(3);
            assertThat(GenerationJobContext.memoize("source", loads::incrementAndGet)).isEqualTo(4);
        } finally {
            executor.shutdown();
        }
    }

    @Test
    void countsOverlappingAiWaitOnceAndExcludesIdleGaps() {
        AtomicLong now = new AtomicLong();
        GenerationJobContext.bind(42L, ignored -> { }, now::get);
        var snapshot = GenerationJobContext.metricsSupplier();
        Runnable finishFirst = GenerationJobContext.startLlmWait();

        now.set(3);
        Runnable finishSecond = CompletableFuture.supplyAsync(
                GenerationJobContext.wrap(GenerationJobContext::startLlmWait)).join();
        now.set(8);
        finishFirst.run();
        assertThat(snapshot.get()).containsEntry("llmHttpWaitNanos", 8L);
        now.set(12);
        finishSecond.run();

        now.set(20);
        assertThat(snapshot.get()).containsEntry("llmHttpWaitNanos", 12L);
        Runnable finishRepair = GenerationJobContext.startLlmWait();
        now.set(25);
        finishRepair.run();
        now.set(100);
        assertThat(snapshot.get()).containsEntry("llmHttpWaitNanos", 17L);

        GenerationJobContext.bind(42L, ignored -> { }, now::get);
        assertThat(GenerationJobContext.metrics()).isEmpty();
    }

    @Test
    void excludesFailedProviderRequestsFromAiWait() {
        // Lỗi tạm thời của API (timeout, 5xx) không phải thời gian AI sinh output; chỉ đếm số lượt lỗi.
        AtomicLong now = new AtomicLong();
        GenerationJobContext.bind(42L, ignored -> { }, now::get);
        var failed = GenerationJobContext.startLlmWait();
        now.set(50);
        failed.fail();
        var ok = GenerationJobContext.startLlmWait();
        now.set(60);
        ok.run();
        assertThat(GenerationJobContext.metrics()).containsEntry("llmHttpWaitNanos", 10L).containsEntry("llmFailedRequests", 1L);
        GenerationJobContext.bind(42L, ignored -> { }, now::get);
    }

    @Test
    void failedWorkerCannotLeakInputsOrActorIntoNextJob() {
        var task = GenerationJobContext.wrap(() -> {
            GenerationJobContext.memoize("source", () -> "old");
            throw new IllegalStateException("failed");
        });
        org.assertj.core.api.Assertions.assertThatThrownBy(task::get).isInstanceOf(IllegalStateException.class);
        assertThat(GenerationJobContext.actorUserId()).isNull();
        assertThat(GenerationJobContext.memoize("source", () -> "fresh")).isEqualTo("fresh");
    }

    @Test
    void parallelBatchesHaveIndependentBudgetsAndCannotLeakThemToNextWork() {
        var executor = new LlmBatchExecutor(2, 0, 0);
        try {
            assertThat(executor.map(List.of(1, 2, 3, 4), input -> {
                for (int call = 0; call < 3; call++) GenerationJobContext.reserveLlmCall();
                org.assertj.core.api.Assertions.assertThatThrownBy(GenerationJobContext::reserveLlmCall)
                        .isInstanceOf(com.greytest.service.agent.LlmResponseException.class);
                return input;
            })).containsExactly(1, 2, 3, 4);
            assertThat(executor.map(List.of(5), input -> {
                GenerationJobContext.reserveLlmCall();
                return input;
            })).containsExactly(5);
            assertThat(GenerationJobContext.llmCallBudgetExhausted()).isFalse();
        } finally {
            executor.shutdown();
        }
    }

    @Test
    void nestedMemoizeWithCollidingHashKeysDoesNotThrowRecursiveUpdate() {
        record CollidingKey(String name) {
            @Override public int hashCode() { return 42; }
        }
        AtomicInteger outerLoads = new AtomicInteger();
        AtomicInteger innerLoads = new AtomicInteger();
        GenerationJobContext.bind(42L, ignored -> { });
        String first = GenerationJobContext.memoize(new CollidingKey("outer"), () -> {
            outerLoads.incrementAndGet();
            String inner = GenerationJobContext.memoize(new CollidingKey("inner"), () -> {
                innerLoads.incrementAndGet();
                return "inner-value";
            });
            return inner + "+outer";
        });
        assertThat(first).isEqualTo("inner-value+outer");
        assertThat(GenerationJobContext.memoize(new CollidingKey("outer"), () -> "reloaded")).isEqualTo("inner-value+outer");
        assertThat(GenerationJobContext.memoize(new CollidingKey("inner"), () -> "reloaded")).isEqualTo("inner-value");
        assertThat(outerLoads.get()).isEqualTo(1);
        assertThat(innerLoads.get()).isEqualTo(1);
    }

    @Test
    void memoizeFailureUnblocksWaitersAndAllowsSubsequentRetry() throws Exception {
        AtomicInteger attempts = new AtomicInteger();
        var loaderEntered = new java.util.concurrent.CountDownLatch(1);
        var releaseLoader = new java.util.concurrent.CountDownLatch(1);
        GenerationJobContext.bind(42L, ignored -> { });
        var first = CompletableFuture.supplyAsync(GenerationJobContext.wrap(() ->
                GenerationJobContext.memoize("flaky", () -> {
                    attempts.incrementAndGet();
                    loaderEntered.countDown();
                    try {
                        if (!releaseLoader.await(5, java.util.concurrent.TimeUnit.SECONDS)) {
                            throw new AssertionError("Timed out waiting to release loader");
                        }
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException(interrupted);
                    }
                    throw new IllegalStateException("transient failure");
                })));
        assertThat(loaderEntered.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        var waiter = CompletableFuture.supplyAsync(GenerationJobContext.wrap(() ->
                GenerationJobContext.memoize("flaky", () -> {
                    attempts.incrementAndGet();
                    return "should-not-run";
                })));
        // Đợi ngắn để waiter vào nhánh chờ existing.future().join() rồi mới giải phóng loader gây lỗi.
        Thread.sleep(50);
        releaseLoader.countDown();
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                first.get(5, java.util.concurrent.TimeUnit.SECONDS))
                .hasCauseInstanceOf(IllegalStateException.class)
                .hasMessageContaining("transient failure");
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                waiter.get(5, java.util.concurrent.TimeUnit.SECONDS))
                .hasCauseInstanceOf(IllegalStateException.class)
                .hasMessageContaining("transient failure");
        assertThat(attempts.get()).isEqualTo(1);
        assertThat(GenerationJobContext.memoize("flaky", () -> {
            attempts.incrementAndGet();
            return "recovered";
        })).isEqualTo("recovered");
        assertThat(attempts.get()).isEqualTo(2);
    }

    @Test
    void sameKeyReentrantMemoizeFailsFastInsteadOfDeadlocking() {
        GenerationJobContext.bind(42L, ignored -> { });
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                GenerationJobContext.memoize("self", () ->
                        GenerationJobContext.memoize("self", () -> "inner")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Recursive memoize");
    }
}
