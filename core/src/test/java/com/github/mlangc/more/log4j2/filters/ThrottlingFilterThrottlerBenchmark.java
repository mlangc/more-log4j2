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

import org.openjdk.jmh.annotations.*;

import java.util.concurrent.TimeUnit;

@Fork(5)
@Warmup(iterations = 5, time = 100, timeUnit = TimeUnit.MILLISECONDS)
@Measurement(iterations = 5, time = 200, timeUnit = TimeUnit.MILLISECONDS)
@BenchmarkMode(Mode.Throughput)
@State(Scope.Benchmark)
public class ThrottlingFilterThrottlerBenchmark {
    public enum Implementation {
        MY_CAS(ThrottlingFilter.Implementation.MY_CAS),
        SYNCHRONIZED(ThrottlingFilter.Implementation.SYNCHRONIZED),
        BEST_EFFORT(ThrottlingFilter.Implementation.BEST_EFFORT),
        CAS(ThrottlingFilter.Implementation.CAS),
        LIGHT_SYNCHRONIZED(ThrottlingFilter.Implementation.LIGHT_SYNCHRONIZED);

        Implementation(ThrottlingFilter.Implementation delegate) {
            this.delegate = delegate;
        }

        final ThrottlingFilter.Implementation delegate;
    }

    @Param
    Implementation implementation;

    @Param(value = {"1"})
    int intervalMs;

    @Param(value = {"1", "10000", "50000"})
    int maxEvents;

    ThrottlingFilter.Throttler throttler;

    @Setup
    public void setup() {
        throttler = implementation.delegate.newThrottler(TimeUnit.MILLISECONDS.toNanos(intervalMs), maxEvents, System::nanoTime);
    }

    @Benchmark
    public boolean throttle() {
        return throttler.throttle();
    }
}
