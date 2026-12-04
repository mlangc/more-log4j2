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
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.assertj.core.api.Assertions.assertThat;

public class ThrottlingFilterRaceExperiment {
    private static final Logger LOG = LogManager.getLogger(ThrottlingFilterRaceExperiment.class);

    public static void main(String[] args) throws ExecutionException, InterruptedException, TimeoutException {
        LOG.printf(Level.INFO, "Warmup round:");
        runRaceExperiment(1, 100, 1, 50, ThrottlingFilterTest.LoadPattern.ALTERNATE, ThrottlingFilterTest.Implementation.SYNCHRONIZED, "  ");
        runRaceExperiment(1, 1000, 2, 200, ThrottlingFilterTest.LoadPattern.ALTERNATE, ThrottlingFilterTest.Implementation.SYNCHRONIZED, "  ");
        runRaceExperiment(1, 1000, 4, 200, ThrottlingFilterTest.LoadPattern.SATURATE, ThrottlingFilterTest.Implementation.BEST_EFFORT, "  ");
        runRaceExperiment(1, 1000, 4, 200, ThrottlingFilterTest.LoadPattern.ALTERNATE, ThrottlingFilterTest.Implementation.CAS, "  ");

        LOG.printf(Level.INFO, "=============");

        var intervalMs = 1;
        var numIntervals = 2000;
        for (var numThreads : List.of(4, 16, 100)) {
            for (var maxEvents : List.of(10, 1000)) {
                LOG.printf(Level.INFO, "Using %3d threads and %6d events and %4d intervals of %4dms each:", numThreads, maxEvents, numIntervals, intervalMs);
                for (var loadPattern : List.of(ThrottlingFilterTest.LoadPattern.SATURATE, ThrottlingFilterTest.LoadPattern.ALTERNATE)) {
                    for (var implementation : ThrottlingFilterTest.Implementation.values()) {
                        LOG.printf(Level.INFO, "    loadPattern=%s, implementation=%s:", loadPattern, implementation);
                        runRaceExperiment(intervalMs, maxEvents, numThreads, numIntervals, loadPattern, implementation, "      ");
                    }
                }
            }
        }
    }

    static void runRaceExperiment(int intervalMs, long maxEvents, int numThreads, int numIntervals, ThrottlingFilterTest.LoadPattern loadPattern, ThrottlingFilterTest.Implementation implementation, String prefix) throws InterruptedException, ExecutionException, TimeoutException {
        var executor = Executors.newFixedThreadPool(numThreads, ThrottlingFilterTest.ZeroShiftedMemorizingNanoClock.ThreadWithLastResultNanos::new);
        try {
            var result = ThrottlingFilterTest.runRaceExperiment(executor, implementation, numThreads, intervalMs, maxEvents, numIntervals, loadPattern)
                    .get(30, TimeUnit.SECONDS);

            result.lines(prefix).forEach(LOG::info);
        } finally {
            executor.shutdown();
            assertThat(executor.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        }
    }
}
