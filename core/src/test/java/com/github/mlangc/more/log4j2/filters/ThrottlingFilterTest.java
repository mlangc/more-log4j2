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
import java.util.Formatter;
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

class ThrottlingFilterTest {
    private static final Logger LOG = (Logger) LogManager.getLogger(ThrottlingFilterTest.class);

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
    }

    @Nested
    @ParameterizedClass
    @EnumSource
    class Throttlers {
        @Parameter
        ThrottlingFilter.Implementation implementation;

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
            var intervalNanos = 1;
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
            ticks.increment();
            assertThat(throttler.throttle()).isFalse();
        }


        @ParameterizedTest
        @CsvSource({"1,1,1,SATURATE","1,1,1,ALTERNATE","8,1,1,SATURATE", "8,1,1,ALTERNATE", "16,1,5_000,SATURATE", "16,1,5_000,ALTERNATE"})
        void shouldThrottleExactly(int numThreads, int intervalMs, int maxEvents, LoadPattern loadPattern) {
            var nanoClock = new ZeroShiftedMemorizingNanoClock();
            var throttler = implementation.newThrottler(TimeUnit.MILLISECONDS.toNanos(intervalMs), maxEvents, nanoClock);
            var intervalNs = TimeUnit.MILLISECONDS.toNanos(intervalMs);
            var numIntervals = Math.toIntExact(TimeUnit.SECONDS.toNanos(1) / intervalNs);

            var warmupIntervals = 3;

            var stop = new AtomicBoolean();
            CompletableFuture.delayedExecutor((numIntervals + warmupIntervals + 1) * intervalNs, TimeUnit.NANOSECONDS)
                    .execute(() -> stop.set(true));

            Supplier<long[]> pushEventsToIntervals = () -> {
                var eventsPerInterval = new long[numIntervals + warmupIntervals];

                while (!stop.get()) {
                    if (loadPattern == ThrottlingFilterTest.LoadPattern.ALTERNATE) {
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

            var run = CompletableFuture.allOf(jobs.toArray(new CompletableFuture<?>[0])).handle((r, e) -> {
                assertThat(e).isNull();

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

                var effIntervals = loadPattern == ThrottlingFilterTest.LoadPattern.SATURATE ? numIntervals : numIntervals / 2;
                var effEvents = loadPattern == ThrottlingFilterTest.LoadPattern.SATURATE ? totalEvents : eventsFromHotIntervals;
                var surplusEvents = Math.max(0, effEvents - ((long) effIntervals * maxEvents));
                var effUnderflow = loadPattern == ThrottlingFilterTest.LoadPattern.SATURATE ? totalUnderflow : underflowFromHotIntervals;

                var totalEventsFinal = totalEvents;
                var numViolationsFinal = numViolations;
                var worstOverflowFinal = worstOverflow;
                var worstOverflowIdxFinal = worstOverflowIdx;
                var totalOverflowFinal = totalOverflow;
                Supplier<String> renderFailureMsg = () -> {
                    var sb = new StringBuilder();
                    try (var f = new Formatter(sb, Locale.ROOT)) {
                        f.format("totalEvents  : %10d%n", totalEventsFinal);
                        f.format("numViolations: %10d / %7.3f%%%n", numViolationsFinal, 100.0 * numViolationsFinal / effIntervals);
                        f.format("worstOverflow: %10d / %7.3f%% (@ idx %d)%n", worstOverflowFinal, 100.0 * worstOverflowFinal / maxEvents, worstOverflowIdxFinal);
                        f.format("totalOverflow: %10d / %7.3f%%%n", totalOverflowFinal, 100.0 * totalOverflowFinal / (effIntervals * maxEvents));
                        f.format("effUnderflow : %10d / %7.3f%%%n", effUnderflow, 100.0 * effUnderflow / (effIntervals * maxEvents));
                        f.format("surplusEvents: %10d / %7.3f%%%n", surplusEvents, 100.0 * surplusEvents / effEvents);
                    }
                    return sb.toString();
                };

                assertThat(numViolations).as(renderFailureMsg).isZero();
                return null;
            });

            assertThat(run).succeedsWithin(5, TimeUnit.SECONDS);
        }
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

    public static void main(String[] ignore) {
        record Arg(Duration interval, long maxEvents) { }
        List<Arg> args = List.of(
                new Arg(Duration.ofNanos(1), 1_000),
                new Arg(Duration.ofMillis(1), 1000),
                new Arg(Duration.ofMillis(1), 1_000_000),
                new Arg(Duration.ofSeconds(1), 1_000_000),
                new Arg(Duration.ofNanos(1), 100));
        for (var arg : args) {
            var wrapAroundYears = ThrottlingFilter.MyCasThrottler.calcIntervalWrapAroundYears(arg.interval.toNanos(), arg.maxEvents);
            System.out.printf("d=%s, maxEvents=%s, wrapAroundYears=%s%n", arg.interval, arg.maxEvents, wrapAroundYears);
        }
    }
}
