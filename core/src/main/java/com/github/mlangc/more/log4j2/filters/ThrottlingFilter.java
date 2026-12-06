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

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.Marker;
import org.apache.logging.log4j.core.Filter;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.config.Node;
import org.apache.logging.log4j.core.config.plugins.Plugin;
import org.apache.logging.log4j.core.config.plugins.PluginAttribute;
import org.apache.logging.log4j.core.config.plugins.PluginFactory;
import org.apache.logging.log4j.core.filter.AbstractFilter;
import org.apache.logging.log4j.core.util.NanoClock;
import org.apache.logging.log4j.message.Message;
import org.apache.logging.log4j.util.PerformanceSensitive;

import java.math.BigInteger;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static java.lang.Long.numberOfLeadingZeros;

@Plugin(name = "ThrottlingFilter", category = Node.CATEGORY, elementType = Filter.ELEMENT_TYPE, printObject = true)
@PerformanceSensitive("allocation")
public class ThrottlingFilter extends AbstractFilter {
    private final Throttler throttler;
    private final Level level;

    ThrottlingFilter(Result onMatch, Result onMismatch, Level level, long intervalNanos, long maxEvents) {
        this(onMatch, onMismatch, level, intervalNanos, maxEvents, System::nanoTime);
    }

    ThrottlingFilter(Result onMatch, Result onMismatch, Level level, long intervalNanos, long maxEvents, NanoClock nanoClock) {
        super(onMatch, onMismatch);

        this.level = level;

        Throttler throttlerToUse;
        try {
            throttlerToUse = new CasThrottler(intervalNanos, maxEvents, nanoClock);
        } catch (ThrottlerSettingsNotSupported e) {
            getStatusLogger().info("Falling back to synchronized throttler", e);
            throttlerToUse = new SynchronizingThrottler(intervalNanos, maxEvents, nanoClock);
        }

        this.throttler = throttlerToUse;
    }

    @Override
    public Result filter(Logger logger, Level level, Marker marker, String msg, Object p0) {
        return filter(level);
    }

    @Override
    public Result filter(Logger logger, Level level, Marker marker, String msg, Object p0, Object p1) {
        return filter(level);
    }

    @Override
    public Result filter(Logger logger, Level level, Marker marker, String msg, Object p0, Object p1, Object p2) {
        return filter(level);
    }

    @Override
    public Result filter(Logger logger, Level level, Marker marker, String msg, Object p0, Object p1, Object p2, Object p3) {
        return filter(level);
    }

    @Override
    public Result filter(Logger logger, Level level, Marker marker, String msg, Object p0, Object p1, Object p2, Object p3, Object p4) {
        return filter(level);
    }

    @Override
    public Result filter(Logger logger, Level level, Marker marker, String msg, Object p0, Object p1, Object p2, Object p3, Object p4, Object p5) {
        return filter(level);
    }

    @Override
    public Result filter(Logger logger, Level level, Marker marker, String msg, Object p0, Object p1, Object p2, Object p3, Object p4, Object p5, Object p6) {
        return filter(level);
    }

    @Override
    public Result filter(Logger logger, Level level, Marker marker, String msg, Object p0, Object p1, Object p2, Object p3, Object p4, Object p5, Object p6, Object p7) {
        return filter(level);
    }

    @Override
    public Result filter(Logger logger, Level level, Marker marker, String msg, Object p0, Object p1, Object p2, Object p3, Object p4, Object p5, Object p6, Object p7, Object p8) {
        return filter(level);
    }

    @Override
    public Result filter(Logger logger, Level level, Marker marker, String msg, Object p0, Object p1, Object p2, Object p3, Object p4, Object p5, Object p6, Object p7, Object p8, Object p9) {
        return filter(level);
    }

    @Override
    public Result filter(Logger logger, Level level, Marker marker, Object msg, Throwable t) {
        return filter(level);
    }

    @Override
    public Result filter(Logger logger, Level level, Marker marker, Message msg, Throwable t) {
        return filter(level);
    }

    @Override
    public Result filter(Logger logger, Level level, Marker marker, String msg) {
        return filter(level);
    }

    @Override
    public Result filter(LogEvent event) {
        return filter(event.getLevel());
    }

    @Override
    public Result filter(Logger logger, Level level, Marker marker, String msg, Object... params) {
        return filter(level);
    }

    @PluginFactory
    public static ThrottlingFilter create(
            @PluginAttribute("onMatch") Result onMatch,
            @PluginAttribute("onMismatch") Result onMismatch,
            @PluginAttribute("level") Level level,
            @PluginAttribute("interval") Long interval,
            @PluginAttribute("timeUnit") TimeUnit timeUnit,
            @PluginAttribute("maxEvents") Long maxEvents) {
        return new ThrottlingFilter(
                onMatch == null ? Result.NEUTRAL : onMatch,
                onMismatch == null ? Result.DENY : onMismatch,
                level == null ? Level.WARN : level,
                timeUnit.toNanos(interval),
                maxEvents
        );
    }

    private Result filter(Level level) {
        if (!this.level.isMoreSpecificThan(level)) {
            return onMatch;
        }

        return throttler.throttle() ? onMismatch : onMatch;
    }

    long intervalNanos() {
        return throttler.intervalNanos;
    }

    long maxEvents() {
        return throttler.maxEvents;
    }

    @Override
    public String toString() {
        return "ThrottlingFilter{" +
               "level=" + level +
               ", interval=" + Duration.ofNanos(throttler.intervalNanos) +
               ", eventsPerInterval=" + throttler.maxEvents +
               ", onMatch=" + onMatch +
               ", onMismatch=" + onMismatch +
               '}';
    }

    abstract static class Throttler {
        final long intervalNanos;
        final long maxEvents;
        final NanoClock nanoClock;

        Throttler(long intervalNanos, long maxEvents, NanoClock nanoClock) {
            if (intervalNanos <= 0) {
                throw new IllegalArgumentException("interval must be positive");
            }

            if (maxEvents <= 0) {
                throw new IllegalArgumentException("maxEvents must be positive");
            }

            this.intervalNanos = intervalNanos;
            this.maxEvents = maxEvents;
            this.nanoClock = nanoClock;
        }

        abstract boolean throttle();

        long startOfCurrentInterval() {
            // Note: Aligning intervals along multiples of `intervalNanos` makes the behaviour of the filter more predictable for tests.
            return Math.floorDiv(nanoClock.nanoTime(), intervalNanos) * intervalNanos;
        }
    }

    static class SynchronizingThrottler extends Throttler {
        long startNanos;
        long eventCounter;

        SynchronizingThrottler(long intervalNanos, long maxEvents, NanoClock nanoClock) {
            super(intervalNanos, maxEvents, nanoClock);

            this.startNanos = startOfCurrentInterval();
        }

        @Override
        boolean throttle() {
            while (true) {
                long t = nanoClock.nanoTime();

                synchronized (this) {
                    if (t < startNanos) {
                        // This can happen if another thread manages to advance startNanos before this thread acquires the lock.
                        continue;
                    }

                    if (t - startNanos < intervalNanos) {
                        if (eventCounter >= maxEvents) {
                            return true;
                        }

                        return ++eventCounter > maxEvents;
                    } else {
                        long intoNewIntervalNanos = (t - startNanos) % intervalNanos;
                        startNanos = t - intoNewIntervalNanos;
                        eventCounter = 1;
                        return false;
                    }
                }
            }
        }
    }

    static class ThrottlerSettingsNotSupported extends RuntimeException {
        private ThrottlerSettingsNotSupported(String message) {
            super(message, null, true, false);
        }
    }

    /**
     * Lock-free throttler without the rollover race of the legacy approach: the index of the current interval
     * and the number of events counted in it are packed into a single {@code long}, so that switching to a new interval
     * and resetting the counter happen in one CAS.
     * <p>
     * The low {@code eventBits} bits hold the counter (just enough bits to represent {@code maxEvents}), the remaining
     * high bits hold the interval index, counted from {@code originNanos}. Settings for which the interval index could
     * overflow these bits before {@code nanoTime} differences themselves overflow (after about 292 years) are rejected
     * with {@link ThrottlerSettingsNotSupported}. The index therefore never wraps around, which allows deciding whether
     * an event falls into the stored interval with a subtraction and a comparison; a division is only needed when moving
     * to a new interval.
     */
    static class CasThrottler extends Throttler {
        // Note: `state` is deliberately an AtomicLong instead of a field accessed through a VarHandle. Inlining it saved
        // about 1% without contention, but under contention on x86 throughput dropped by up to 10x in many JMH forks,
        // most likely because `state` then shares a cache line with the read-mostly fields of this object (false sharing,
        // depending on where the object lands in memory). Padding `state` onto its own cache line (as the middle element
        // of a long[]) showed no measurable gain over the AtomicLong.
        private final AtomicLong state = new AtomicLong();
        private final long originNanos;
        private final int eventBits;
        private final long divMagic;
        private final int divMore;

        CasThrottler(long intervalNanos, long maxEvents, NanoClock nanoClock) {
            super(intervalNanos, maxEvents, nanoClock);

            if (numberOfLeadingZeros(maxEvents) < 2) {
                throw new ThrottlerSettingsNotSupported("maxEvents=" + maxEvents + " is too large");
            }

            var wrapAroundNanos = calcIntervalWrapAroundNanos(intervalNanos, maxEvents);
            if (wrapAroundNanos.compareTo(BigInteger.valueOf(Long.MAX_VALUE)) <= 0) {
                throw new ThrottlerSettingsNotSupported(
                        "intervalNanos=" + intervalNanos + ",maxEvents=" + maxEvents + " would wrap around after " + wrapAroundNanos + "ns");
            }

            this.originNanos = startOfCurrentInterval();
            this.eventBits = calcEventBits(maxEvents);

            var magic = FastDivision.magicFor(intervalNanos);
            this.divMagic = magic.magic();
            this.divMore = magic.more();
        }

        private static int calcEventBits(long maxEvents) {
            return Long.SIZE - numberOfLeadingZeros(maxEvents);
        }

        @Override
        boolean throttle() {
            var eventMask = (1L << eventBits) - 1;

            while (true) {
                // Reading the clock on every iteration, not just once before the loop, is deliberate: after a failed
                // CAS, the time spent in `nanoTime()` acts as a backoff that reduces contention on `state`. Hoisting
                // the call out of the loop makes threads retry immediately; under contention this cost 17-54%
                // throughput in ThrottlingFilterThrottlerBenchmark (Apple M4 and AMD EPYC). `Thread.onSpinWait()`
                // is no substitute: on AArch64 it compiles to nothing unless -XX:OnSpinWaitInst is set.
                var actualTime = nanoClock.nanoTime();
                var storedState = state.getOpaque();
                var storedEvents = storedState & eventMask;

                var storedInterval = storedState >>> eventBits;
                var storedIntervalStart = originNanos + storedInterval * intervalNanos;
                var elapsedSinceStart = actualTime - storedIntervalStart;

                if (elapsedSinceStart < 0) {
                    // `actualTime` was read before another thread moved `state` to a later interval. Re-read the clock
                    // instead of counting the event against that interval, so events are attributed to the interval
                    // their clock reading falls into. This terminates because the clock is monotonic across threads.
                    continue;
                }

                if (elapsedSinceStart < intervalNanos) {
                    if (storedEvents < maxEvents) {
                        var newState = storedState + 1;
                        if (state.weakCompareAndSetPlain(storedState, newState)) {
                            return false;
                        }
                    } else {
                        return true;
                    }
                } else {
                    var actualInterval = FastDivision.divide((actualTime - originNanos), divMagic, divMore);
                    var newState = (actualInterval << eventBits) | 1;
                    if (state.weakCompareAndSetPlain(storedState, newState)) {
                        return false;
                    }
                }
            }
        }

        static BigInteger calcIntervalWrapAroundNanos(long intervalNanos, long maxEvents) {
            var eventBits = calcEventBits(maxEvents);
            var intervalBits = Long.SIZE - eventBits;
            return BigInteger.ONE.shiftLeft(intervalBits).multiply(BigInteger.valueOf(intervalNanos));
        }
    }
}
