/*-
 * #%L
 * more-log4j2
 * %%
 * Copyright (C) 2025 - 2026 Matthias Langer
 * %%
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * 
 *      http://www.apache.org/licenses/LICENSE-2.0
 * 
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 * #L%
 */
package com.github.mlangc.more.log4j2.filters;

import com.github.mlangc.more.log4j2.test.helpers.CountingAppender;
import com.github.mlangc.more.log4j2.test.helpers.TestHelpers;
import org.apache.commons.lang3.mutable.MutableLong;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.Filter.Result;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.config.Configuration;
import org.apache.logging.log4j.core.config.builder.api.ConfigurationBuilderFactory;
import org.apache.logging.log4j.core.test.junit.LoggerContextSource;
import org.apache.logging.log4j.core.test.junit.Named;
import org.apache.logging.log4j.core.util.NanoClock;
import org.apache.logging.log4j.spi.ExtendedLogger;
import org.apache.logging.log4j.status.StatusData;
import org.apache.logging.log4j.status.StatusListener;
import org.apache.logging.log4j.status.StatusLogger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.Parameter;
import org.junit.jupiter.params.ParameterizedClass;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

class ThrottlingFilterTest {
    private static final Logger LOG = (Logger) LogManager.getLogger(ThrottlingFilterTest.class);

    enum Implementation {
        CAS, BEST_EFFORT, SYNCHRONIZED;

        ThrottlingFilter.Throttler newThrottler(long intervalNanos, long maxEvents, NanoClock nanoClock) {
            return switch (this) {
                case CAS -> new ThrottlingFilter.CasThrottler(intervalNanos, maxEvents, nanoClock);
                case BEST_EFFORT -> new BestEffortThrottler(intervalNanos, maxEvents, nanoClock);
                case SYNCHRONIZED -> new ThrottlingFilter.SynchronizingThrottler(intervalNanos, maxEvents, nanoClock);
            };
        }
    }

    static class ZeroShiftedMemorizingNanoClock implements NanoClock {
        @SuppressWarnings("jol")
        final static class ThreadWithLastResultNanos extends Thread {
            static final AtomicInteger threadIds = new AtomicInteger();

            long lastResultNanos;

            ThreadWithLastResultNanos(Runnable r) {
                super(r, ThreadWithLastResultNanos.class.getSimpleName() + "-" + threadIds.getAndIncrement());
                setDaemon(true);
            }
        }

        final long startNanos = System.nanoTime();

        @Override
        public long nanoTime() {
            var res = nanoTimeNoMemo();

            if (Thread.currentThread() instanceof ThreadWithLastResultNanos threadWithLastResultNanos) {
                threadWithLastResultNanos.lastResultNanos = res;
            }

            return res;
        }

        public long lastResultNanos() {
            if (Thread.currentThread() instanceof ThreadWithLastResultNanos threadWithLastResultNanos) {
                return threadWithLastResultNanos.lastResultNanos;
            } else {
                throw new UnsupportedOperationException();
            }
        }

        long nanoTimeNoMemo() {
            return System.nanoTime() - startNanos;
        }
    }

    static ExecutorService executor;

    @BeforeAll
    static void beforeAll() {
        executor = Executors.newCachedThreadPool(ZeroShiftedMemorizingNanoClock.ThreadWithLastResultNanos::new);
    }

    @AfterAll
    static void afterAll() throws InterruptedException {
        executor.shutdown();
        assertThat(executor.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        executor = null;
    }

    enum LoadPattern {
        ALTERNATE, SATURATE;
    }

    /**
     * Racy, legacy throttler implementation that is kept for comparison.
     */
    static class BestEffortThrottler extends ThrottlingFilter.Throttler {
        final AtomicLong startTicks;
        final AtomicLong eventCounter = new AtomicLong();

        BestEffortThrottler(long intervalNanos, long maxEvents, NanoClock nanoClock) {
            super(intervalNanos, maxEvents, nanoClock);
            this.startTicks = new AtomicLong(startOfCurrentInterval());
        }

        @Override
        boolean throttle() {
            // Note: `t` is read once, before the CAS loop. Correctness-wise either position is defensible:
            // reading inside the loop gives a `t` slightly closer to when the log event's own timestamp will
            // be captured (which happens after this method returns), but reading outside better reflects when
            // the call was issued. Performance clearly favors reading once.
            long t = nanoClock.nanoTime();
            while (true) {
                long t0 = startTicks.get();

                if (t < t0) {
                    t = nanoClock.nanoTime();
                }

                if (t - t0 < intervalNanos) {
                    if (eventCounter.get() >= maxEvents) {
                        return true;
                    }

                    return eventCounter.incrementAndGet() > maxEvents;
                }

                long intoNewInterval = (t - t0) % intervalNanos;
                long newStartTicks = t - intoNewInterval;
                if (startTicks.compareAndSet(t0, newStartTicks)) {
                    // Note: This update is racy — another thread may increment eventCounter after the compareAndSet
                    // but before the set below. As a result, some events may not be counted, allowing a few extra
                    // logs through. Fixing this would require treating startTicks and eventCounter as
                    // a single atomic unit, e.g., with an AtomicReference<State> or a lock. Both alternatives have
                    // downsides: object churn or added overhead. Given the rarity and minor impact of this race,
                    // allowing occasional extra logs is an acceptable trade-off for performance.
                    eventCounter.set(1);
                    return false;
                }
            }
        }
    }

    @Nested
    class EntireFilter {
        @Test
        void shouldBehaveProperlyInSimpleScenarioWithFakeTicker() {
            long intervalNanos = TimeUnit.SECONDS.toNanos(1);
            long maxEventPerInterval = 3;
            MutableLong ticker = new MutableLong();
            ThrottlingFilter filter = new ThrottlingFilter(Result.ACCEPT, Result.DENY, Level.WARN, intervalNanos, maxEventPerInterval, ticker::longValue);

            assertThat(filter.filter(LOG, Level.INFO, null, "not throttled")).isEqualTo(Result.ACCEPT);
            assertThat(filter.filter(LOG, Level.INFO, null, "not throttled")).isEqualTo(Result.ACCEPT);
            assertThat(filter.filter(LOG, Level.INFO, null, "not throttled")).isEqualTo(Result.ACCEPT);
            assertThat(filter.filter(LOG, Level.INFO, null, "throttled")).isEqualTo(Result.DENY);
            assertThat(filter.filter(LOG, Level.WARN, null, "throttled")).isEqualTo(Result.DENY);

            assertThat(filter.filter(LOG, Level.ERROR, null, "not throttled", (Object) null)).isEqualTo(Result.ACCEPT);
            assertThat(filter.filter(LOG, Level.ERROR, null, "not throttled", null, null)).isEqualTo(Result.ACCEPT);
            assertThat(filter.filter(LOG, Level.ERROR, null, "not throttled", null, null, null)).isEqualTo(Result.ACCEPT);
            assertThat(filter.filter(LOG, Level.ERROR, null, "not throttled", null, null, null, null)).isEqualTo(Result.ACCEPT);
            assertThat(filter.filter(LOG, Level.INFO, null, "throttled", null, null, null, null, null)).isEqualTo(Result.DENY);

            ticker.add(TimeUnit.SECONDS.toNanos(1));
            assertThat(filter.filter(LOG, Level.INFO, null, "not throttled", null, null, null, null, null, null)).isEqualTo(Result.ACCEPT);
        }

        @Test
        void shouldBehaveProperlyIfCalledWithAllOverloadsAndFakeTicker() {
            long intervalNanos = TimeUnit.SECONDS.toNanos(1);
            long maxEventPerInterval = 3;
            MutableLong ticker = new MutableLong();
            ThrottlingFilter filter = new ThrottlingFilter(Result.ACCEPT, Result.DENY, Level.WARN, intervalNanos, maxEventPerInterval, ticker::getValue);

            Map<Result, Integer> results = TestHelpers.filterWithAllOverloads(filter, LOG, Level.INFO, null, "test");
            assertThat(results).hasEntrySatisfying(Result.ACCEPT, v -> assertThat(v).isEqualTo(3));

            results = TestHelpers.filterWithAllOverloads(filter, LOG, Level.INFO, null, "test");
            assertThat(results).hasEntrySatisfying(Result.ACCEPT, v -> assertThat(v).isZero());

            ticker.add(intervalNanos);

            results = TestHelpers.filterWithAllOverloads(filter, LOG, Level.INFO, null, "test");
            assertThat(results).hasEntrySatisfying(Result.ACCEPT, v -> assertThat(v).isEqualTo(3));

            results = TestHelpers.filterWithAllOverloads(filter, LOG, Level.ERROR, null, "test");
            assertThat(results).hasEntrySatisfying(Result.DENY, v -> assertThat(v).isZero());
        }

        @ParameterizedTest
        @ValueSource(ints = {1, 2, 3, 4, 5, 6, 7, 8})
        void shouldThrottleExcessiveLogsFromMultipleThreads(int parallelism) throws InterruptedException {
            try (LoggerContext context = TestHelpers.loggerContextFromTestResource(ThrottlingFilterTest.class.getSimpleName() + ".allowMany.xml")) {
                Configuration config = context.getConfiguration();
                ThrottlingFilter filter = (ThrottlingFilter) config.getFilter();

                ExtendedLogger log = context.getLogger(getClass());
                AtomicBoolean stop = new AtomicBoolean();
                AtomicLong startedAt = new AtomicLong(Long.MAX_VALUE);
                AtomicLong stoppedAt = new AtomicLong(Long.MIN_VALUE);

                Runnable logTillStopped = () -> {
                    long startedNanos = System.nanoTime();
                    startedAt.updateAndGet(t -> Math.min(t, startedNanos));
                    while (!stop.get()) {
                        TestHelpers.logWithAllOverloads(log, null, "not yet stopped");
                    }

                    long stoppedNanos = System.nanoTime();
                    stoppedAt.updateAndGet(t -> Math.max(t, stoppedNanos));
                };

                CompletableFuture<?>[] futures = IntStream.range(0, parallelism)
                        .mapToObj(ignore -> CompletableFuture.runAsync(logTillStopped))
                        .toArray(CompletableFuture<?>[]::new);

                long intervalNanos = filter.intervalNanos();
                Thread.sleep(TimeUnit.NANOSECONDS.toMillis(intervalNanos * 10) + 1);
                stop.set(true);
                assertThat(CompletableFuture.allOf(futures)).succeedsWithin(1, TimeUnit.SECONDS);

                long startedIntervals = Math.floorDiv(stoppedAt.get(), intervalNanos) - Math.floorDiv(startedAt.get(), intervalNanos) + 1;
                long maxLogs = startedIntervals * filter.maxEvents();

                CountingAppender countingAppender = context.getConfiguration().getAppender("CountingAppender");

                var tolerance = (maxLogs + 999) / 1000;
                assertThat(countingAppender.currentCount()).isLessThanOrEqualTo(maxLogs + tolerance);
            }
        }


        @Test
        void shouldAllowOnlyMinimalAmountOfAdditionalLogsDueToRace() throws InterruptedException {
            try (LoggerContext context = TestHelpers.loggerContextFromTestResource(ThrottlingFilterTest.class.getSimpleName() + ".provokeRace.xml")) {
                ExtendedLogger log = context.getLogger(getClass());
                ThrottlingFilter throttlingFilter = (ThrottlingFilter) context.getConfiguration().getFilter();
                CountingAppender countingAppender = context.getConfiguration().getAppender("CountingAppender");

                ExecutorService executor = Executors.newCachedThreadPool();
                try {
                    for (int parallelism : new int[] { 16, 32, 64 }) {
                        AtomicBoolean stop = new AtomicBoolean();
                        AtomicLong started = new AtomicLong(Long.MAX_VALUE);
                        AtomicLong ended = new AtomicLong(Long.MIN_VALUE);
                        countingAppender.clear();

                        Runnable logTillStopped = () -> {
                            long t0 = System.nanoTime();
                            started.updateAndGet(s -> Math.min(s, t0));
                            while (!stop.get()) {
                                TestHelpers.logWithAllOverloads(log, "test");
                            }

                            long t1 = System.nanoTime();
                            ended.updateAndGet(e -> Math.max(e, t1));
                        };

                        List<CompletableFuture<?>> jobs = IntStream.range(0, parallelism)
                                .mapToObj(ignore -> CompletableFuture.runAsync(logTillStopped, executor))
                                .collect(Collectors.toList());

                        Thread.sleep(10);
                        stop.set(true);

                        assertThat(jobs).allSatisfy(
                                job -> assertThat(job).succeedsWithin(1, TimeUnit.SECONDS));

                        long intervalsStarted = ended.get() / throttlingFilter.intervalNanos() - started.get() / throttlingFilter.intervalNanos() + 1;
                        long maxEvents = intervalsStarted * throttlingFilter.maxEvents();
                        long tolerance = (maxEvents + 99) / 100;
                        assertThat(countingAppender.currentCount())
                                .as("parallelism=%s", parallelism)
                                .isLessThanOrEqualTo(maxEvents + tolerance);
                    }
                } finally {
                    executor.shutdown();
                    assertThat(executor.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
                }
            }
        }

        @Test
        @LoggerContextSource("ThrottlingFilterTest.atLogger.allowFew.xml")
        void shouldThrottleLogsFromSingleThreadWithFilterAtLogger(LoggerContext context, @Named("CountingAppender") CountingAppender countingAppender) throws InterruptedException {
            Configuration config = context.getConfiguration();
            ThrottlingFilter filter = (ThrottlingFilter) config.getRootLogger().getFilter();
            ExtendedLogger log = context.getLogger(getClass());
            long intervalMillis = TimeUnit.NANOSECONDS.toMillis(filter.intervalNanos());

            long intervals = countTouchedIntervals(filter.intervalNanos(), () -> {
                TestHelpers.logWithAllOverloads(log, null, "one");
                TestHelpers.logWithAllOverloads(log, null, "two");
            });

            assertThat(countingAppender.currentCount()).isBetween(1L, intervals);
            Thread.sleep(intervalMillis + 1);

            long countBefore = countingAppender.currentCount();
            intervals = countTouchedIntervals(filter.intervalNanos(), () -> TestHelpers.logWithAllOverloads(log, null, "three"));
            assertThat(countingAppender.currentCount()).isBetween(countBefore + 1, countBefore + intervals);
        }

        @Test
        @LoggerContextSource("ThrottlingFilterTest.topLevel.allowFew.xml")
        void shouldThrottleLogsFromSingleThread(LoggerContext context, @Named("CountingAppender") CountingAppender countingAppender) throws InterruptedException {
            Configuration config = context.getConfiguration();
            ThrottlingFilter filter = (ThrottlingFilter) config.getFilter();
            ExtendedLogger log = context.getLogger(getClass());
            long intervalMillis = TimeUnit.NANOSECONDS.toMillis(filter.intervalNanos());

            long intervals = countTouchedIntervals(filter.intervalNanos(), () -> {
                TestHelpers.logWithAllOverloads(log, null, "one");
                TestHelpers.logWithAllOverloads(log, null, "two");
            });

            assertThat(countingAppender.currentCount()).isBetween(1L, intervals);
            Thread.sleep(intervalMillis + 1);

            long countBefore = countingAppender.currentCount();
            intervals = countTouchedIntervals(filter.intervalNanos(), () -> TestHelpers.logWithAllOverloads(log, null, "three"));
            assertThat(countingAppender.currentCount()).isBetween(countBefore + 1, countBefore + intervals);
        }

        @Test
        @LoggerContextSource("ThrottlingFilterTest.topLevel.absurdConfig.xml")
        void shouldWorkEvenWithAnAbsurdConfiguration(LoggerContext context, @Named("CountingAppender") CountingAppender countingAppender) {
            ExtendedLogger log = context.getLogger(getClass());
            int numLogs = 128;

            for (int i = 0; i < numLogs; i++) {
                log.info("test");
            }

            assertThat(countingAppender.currentCount()).isEqualTo(numLogs);
        }

        @ParameterizedTest
        @CsvSource({"0,0", "0,5", "5,0", "-1,-1", "-1,2", "2,-1"})
        void shouldRejectIllegalIntervalAndMaxEvents(int intervalMs, int maxEvents) {
            var configBuilder = ConfigurationBuilderFactory.newConfigurationBuilder();
            configBuilder = configBuilder
                    .add(configBuilder.newFilter("ThrottlingFilter", Result.NEUTRAL, Result.DENY)
                            .addAttribute("interval", intervalMs)
                            .addAttribute("maxEvents", maxEvents)
                            .addAttribute("timeUnit", TimeUnit.MILLISECONDS))
                    .add(configBuilder.newAppender("Null", "Null"))
                    .add(configBuilder.newRootLogger(Level.INFO).add(configBuilder.newAppenderRef("Null")));

            var statusListener = new StatusListener() {
                private final ConcurrentLinkedDeque<Throwable> errors = new ConcurrentLinkedDeque<>();

                @Override
                public void close() {

                }

                @Override
                public void log(StatusData data) {
                    if (data.getThrowable() != null) {
                        errors.add(data.getThrowable());
                    }
                }

                @Override
                public Level getStatusLevel() {
                    return Level.INFO;
                }
            };

            StatusLogger.getLogger().registerListener(statusListener);
            try {
                try (var context = TestHelpers.loggerContextFromConfig(configBuilder)) {
                    assertThat(context.getConfiguration().getFilter()).isNull();
                    assertThat(statusListener.errors)
                            .isNotEmpty()
                            .allSatisfy(e -> assertThat(e).rootCause().hasStackTraceContaining(ThrottlingFilter.class.getName()));
                }
            } finally {
                StatusLogger.getLogger().removeListener(statusListener);
            }
        }

        @Test
        void shouldAccountForEventInTheProperInterval() {
            var ticks = new MutableLong(0);
            var filter = new ThrottlingFilter(Result.ACCEPT, Result.DENY, Level.WARN, 5, 1, ticks::longValue);

            // At most one event from [0, 5):
            assertThat(filter.filter(LOG, Level.INFO, null, "test")).isEqualTo(Result.ACCEPT);
            ticks.setValue(4);
            assertThat(filter.filter(LOG, Level.INFO, null, "test")).isEqualTo(Result.DENY);

            // At most one event from [5, 10):
            ticks.setValue(9);
            assertThat(filter.filter(LOG, Level.INFO, null, "test")).isEqualTo(Result.ACCEPT);
            assertThat(filter.filter(LOG, Level.INFO, null, "test")).isEqualTo(Result.DENY);

            // At most one event from [10, 15):
            ticks.setValue(11);
            assertThat(filter.filter(LOG, Level.INFO, null, "test")).isEqualTo(Result.ACCEPT);
            assertThat(filter.filter(LOG, Level.INFO, null, "test")).isEqualTo(Result.DENY);
        }

        @Test
        void filterShouldWorkWithParamsTheCasThrottlerRejects() {
            var ticks = new MutableLong();
            var intervalNanos = 1;
            var maxEvents = Integer.MAX_VALUE / 100_000;

            assertThatExceptionOfType(ThrottlingFilter.ThrottlerSettingsNotSupported.class)
                    .isThrownBy(() -> new ThrottlingFilter.CasThrottler(intervalNanos, maxEvents, ticks::longValue));

            var filter = new ThrottlingFilter(Result.ACCEPT, Result.DENY, Level.WARN, intervalNanos, maxEvents, ticks::longValue);
            for (int i = 0; i < maxEvents; i++) {
                assertThat(filter.filter(LOG, Level.INFO, null, "test")).isEqualTo(Result.ACCEPT);
            }

            assertThat(filter.filter(LOG, Level.INFO, null, "test")).isEqualTo(Result.DENY);
            ticks.increment();
            assertThat(filter.filter(LOG, Level.INFO, null, "test")).isEqualTo(Result.ACCEPT);
        }
    }

    @Nested
    @ParameterizedClass
    @EnumSource(mode = EnumSource.Mode.EXCLUDE, names = "BEST_EFFORT")
    class Throttlers {
        @Parameter
        Implementation implementation;

        @Test
        void shouldBehaveInTrivialExample() {
            var throttler = implementation.newThrottler(1, 1, () -> 0);
            assertThat(throttler.throttle()).isFalse();
            assertThat(throttler.throttle()).isTrue();
        }

        @Test
        void shouldBehaveInSimpleExample() {
            var ticks = new MutableLong();
            var intervalNanos = 1_000_000;
            var throttler = implementation.newThrottler(intervalNanos, 1, ticks::longValue);

            assertThat(throttler.throttle()).isFalse();
            assertThat(throttler.throttle()).isTrue();

            ticks.add(intervalNanos / 2);
            assertThat(throttler.throttle()).isTrue();

            ticks.add(intervalNanos / 2);
            assertThat(throttler.throttle()).isFalse();
            assertThat(throttler.throttle()).isTrue();
        }

        @Test
        void shouldBehaveWithTypicalSettings() {
            var ticks = new MutableLong();
            var intervalNanos = 1_000_000_000;
            var maxEvents = 250_000;
            var throttler = implementation.newThrottler(intervalNanos, maxEvents, ticks::longValue);

            ticks.add(intervalNanos / 2);
            for (int i = 0; i < maxEvents; i++) {
                assertThat(throttler.throttle()).isFalse();
            }

            ticks.add(intervalNanos / 4);
            assertThat(throttler.throttle()).isTrue();
            assertThat(throttler.throttle()).isTrue();

            ticks.add(intervalNanos / 4);
            for (int i = 0; i < maxEvents; i++) {
                assertThat(throttler.throttle()).isFalse();
                ticks.increment();
            }

            assertThat(throttler.throttle()).isTrue();
            ticks.setValue(2 * intervalNanos);
            assertThat(throttler.throttle()).isFalse();
        }

        @Test
        void shouldBehaveWithWithEventsVeryFarApart() {
            var ticks = new MutableLong();
            var maxEvents = 1000;
            var intervalNanos = 1_000_000;
            var throttler = implementation.newThrottler(intervalNanos, maxEvents, ticks::longValue);

            for (int i = 0; i < maxEvents; i++) {
                assertThat(throttler.throttle()).isFalse();
            }

            assertThat(throttler.throttle()).isTrue();

            ticks.add(TimeUnit.DAYS.toNanos(365 * 2));

            for (int i = 0; i < maxEvents; i++) {
                assertThat(throttler.throttle()).isFalse();
            }

            assertThat(throttler.throttle()).isTrue();
            ticks.add(intervalNanos);
            assertThat(throttler.throttle()).isFalse();
        }

        @ParameterizedTest
        @CsvSource({
                "1,1", "1,1000", "10000,1", "10000,1000", "50000,1", "50000,1000", "1000,1"
        })
        void shouldRecoverAfterIdlePeriodsOfAnyLength(int maxEvents, int intervalMs) {
            var ticks = new MutableLong();
            var intervalNanos = TimeUnit.MILLISECONDS.toNanos(intervalMs);
            var throttler = implementation.newThrottler(intervalNanos, maxEvents, ticks::longValue);

            // Idle periods around and beyond typical wrap-around points of the interval index
            var idleIntervals = new long[]{
                    1, 2, 1 << 10, 1 << 16, (1 << 16) + 1, 1 << 17, (1 << 17) + 1, 1 << 18, (1 << 18) + 1,
                    150_000, 200_000, 1L << 24, 1L << 31, (1L << 31) + 1, 1L << 32, 1L << 40
            };

            // Run as tasks so that a livelock fails the test instead of hanging it
            assertTimeoutPreemptively(Duration.ofSeconds(10), () -> {
                for (var idle : idleIntervals) {
                    if (ticks.longValue() > Long.MAX_VALUE / 2 - idle * intervalNanos) {
                        break; // stay clear of overflowing the nano clock itself
                    }

                    ticks.add(intervalNanos); // the previous round left the current interval saturated

                    for (int i = 0; i < maxEvents; i++) {
                        assertThat(throttler.throttle()).as("event %d before idling %d intervals", i, idle).isFalse();
                    }

                    assertThat(throttler.throttle()).as("event over limit before idling %d intervals", idle).isTrue();

                    ticks.add(idle * intervalNanos);

                    for (int i = 0; i < maxEvents; i++) {
                        assertThat(throttler.throttle()).as("event %d after idling %d intervals", i, idle).isFalse();
                    }

                    assertThat(throttler.throttle()).as("event over limit after idling %d intervals", idle).isTrue();
                }
            });
        }

        @ParameterizedTest
        @CsvSource({"1,1,1,SATURATE","1,1,1,ALTERNATE","8,1,1,SATURATE", "8,1,1,ALTERNATE", "16,1,5_000,SATURATE", "16,1,5_000,ALTERNATE"})
        void shouldThrottleExactly(int numThreads, int intervalMs, int maxEvents, LoadPattern loadPattern) {
            var intervalNs = TimeUnit.MILLISECONDS.toNanos(intervalMs);
            var numIntervals = Math.toIntExact(TimeUnit.SECONDS.toNanos(1) / intervalNs);

            var run = runRaceExperiment(executor, implementation, numThreads, intervalMs, maxEvents, numIntervals, loadPattern)
                    .thenAccept(result -> assertThat(result.numViolations())
                            .as(() -> String.join("\n", result.lines("")))
                            .isZero());

            assertThat(run).succeedsWithin(5, TimeUnit.SECONDS);
        }
    }

    /**
     * Statistics from a {@link #runRaceExperiment} run, covering the measured intervals only (warmup excluded).
     *
     * @param effIntervals number of intervals expected to be saturated ({@code numIntervals} for SATURATE, half of it for ALTERNATE)
     * @param effEvents    events admitted within those intervals
     */
    record RaceResult(long maxEvents, long effIntervals, long effEvents, long totalEvents, int numViolations,
                      long worstOverflow, int worstOverflowIdx, long totalOverflow, long effUnderflow) {
        long surplusEvents() {
            return Math.max(0, effEvents - effIntervals * maxEvents);
        }

        List<String> lines(String prefix) {
            return List.of(
                    String.format(Locale.ROOT, "%stotalEvents  : %10d", prefix, totalEvents),
                    String.format(Locale.ROOT, "%snumViolations: %10d / %7.3f%%", prefix, numViolations, 100.0 * numViolations / effIntervals),
                    String.format(Locale.ROOT, "%sworstOverflow: %10d / %7.3f%% (@ idx %d)", prefix, worstOverflow, 100.0 * worstOverflow / maxEvents, worstOverflowIdx),
                    String.format(Locale.ROOT, "%stotalOverflow: %10d / %7.3f%%", prefix, totalOverflow, 100.0 * totalOverflow / (effIntervals * maxEvents)),
                    String.format(Locale.ROOT, "%seffUnderflow : %10d / %7.3f%%", prefix, effUnderflow, 100.0 * effUnderflow / (effIntervals * maxEvents)),
                    String.format(Locale.ROOT, "%ssurplusEvents: %10d / %7.3f%%", prefix, surplusEvents(), 100.0 * surplusEvents() / effEvents));
        }
    }

    /**
     * Hammers a throttler from {@code numThreads} threads of {@code executor} for {@code numIntervals} measured
     * intervals (plus warmup) and counts the admitted events per interval.
     * <p>
     * The threads of {@code executor} must be {@link ZeroShiftedMemorizingNanoClock.ThreadWithLastResultNanos}.
     */
    static CompletableFuture<RaceResult> runRaceExperiment(ExecutorService executor, Implementation implementation, int numThreads, int intervalMs, long maxEvents, int numIntervals, LoadPattern loadPattern) {
        var nanoClock = new ZeroShiftedMemorizingNanoClock();
        var intervalNs = TimeUnit.MILLISECONDS.toNanos(intervalMs);
        var throttler = implementation.newThrottler(intervalNs, maxEvents, nanoClock);

        var warmupIntervals = 3;

        var stop = new AtomicBoolean();
        CompletableFuture.delayedExecutor((numIntervals + warmupIntervals + 1) * intervalNs, TimeUnit.NANOSECONDS)
                .execute(() -> stop.set(true));

        Supplier<long[]> pushEventsToIntervals = () -> {
            var eventsPerInterval = new long[numIntervals + warmupIntervals];

            while (!stop.get()) {
                if (loadPattern == LoadPattern.ALTERNATE) {
                    var t = nanoClock.nanoTimeNoMemo();
                    var intervalIdx = t / intervalNs;

                    if (intervalIdx % 2 != 0) {
                        var waitUntilNs = (intervalNs * (intervalIdx + 1) - 150);
                        while (nanoClock.nanoTimeNoMemo() < waitUntilNs) {
                            Thread.onSpinWait();
                        }
                    }
                }

                if (!throttler.throttle()) {
                    var intervalIdx = nanoClock.lastResultNanos() / intervalNs;
                    if (intervalIdx >= eventsPerInterval.length) {
                        break;
                    }

                    eventsPerInterval[(int) intervalIdx]++;
                }
            }

            return eventsPerInterval;
        };

        var jobs = Stream.generate(() -> CompletableFuture.supplyAsync(pushEventsToIntervals, executor))
                .limit(numThreads)
                .toList();

        return CompletableFuture.allOf(jobs.toArray(new CompletableFuture<?>[0])).thenApply(ignore -> {
            var accumulatedEventsPerInterval = new long[numIntervals];
            for (var job : jobs) {
                var eventsPerInterval = job.join();
                for (int i = warmupIntervals; i < numIntervals + warmupIntervals; i++) {
                    accumulatedEventsPerInterval[i - warmupIntervals] += eventsPerInterval[i];
                }
            }

            var numViolations = 0;
            var worstOverflow = 0L;
            var worstOverflowIdx = 0;
            var totalOverflow = 0L;
            var totalEvents = 0L;
            var eventsFromHotIntervals = 0L;
            var totalUnderflow = 0L;
            var underflowFromHotIntervals = 0L;

            for (int i = 0; i < numIntervals; i++) {
                if (accumulatedEventsPerInterval[i] > maxEvents) {
                    numViolations++;
                    var overflow = accumulatedEventsPerInterval[i] - maxEvents;
                    if (overflow > worstOverflow) {
                        worstOverflow = overflow;
                        worstOverflowIdx = i;
                    }

                    totalOverflow += overflow;
                } else if (accumulatedEventsPerInterval[i] < maxEvents) {
                    totalUnderflow += maxEvents - accumulatedEventsPerInterval[i];

                    if ((i + warmupIntervals) % 2 == 0) {
                        underflowFromHotIntervals += maxEvents - accumulatedEventsPerInterval[i];
                    }
                }

                totalEvents += accumulatedEventsPerInterval[i];

                if ((i + warmupIntervals) % 2 == 0) {
                    eventsFromHotIntervals += accumulatedEventsPerInterval[i];
                }
            }

            var saturate = loadPattern == LoadPattern.SATURATE;
            return new RaceResult(
                    maxEvents,
                    saturate ? numIntervals : numIntervals / 2,
                    saturate ? totalEvents : eventsFromHotIntervals,
                    totalEvents,
                    numViolations,
                    worstOverflow,
                    worstOverflowIdx,
                    totalOverflow,
                    saturate ? totalUnderflow : underflowFromHotIntervals);
        });
    }


    private static long countTouchedIntervals(long intervalNanos, long fromNanos, long toNanos) {
        long fromNanos0 = (fromNanos / intervalNanos) * intervalNanos;
        return Math.max(1, (toNanos - fromNanos0 + intervalNanos - 1) / intervalNanos);
    }

    private static long countTouchedIntervals(long intervalNanos, Runnable op) {
        long fromNanos = System.nanoTime();
        op.run();
        long toNanos = System.nanoTime();
        return countTouchedIntervals(intervalNanos, fromNanos, toNanos);
    }
}
