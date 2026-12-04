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

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.stream.LongStream;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

class FastDivisionTest {
    static LongStream divisors() {
        var rng = new Random(313);
        return Stream.of(
                        LongStream.rangeClosed(1, 1000),
                        LongStream.range(0, 63).map(i -> 1L << i),
                        LongStream.range(1, 63).map(i -> (1L << i) - 1),
                        LongStream.range(1, 63).map(i -> (1L << i) + 1),
                        LongStream.of(1_000, 1_000_000, 1_000_000_000, 60_000_000_000L, 3_600_000_000_000L, Long.MAX_VALUE),
                        rng.longs(200, 1, Integer.MAX_VALUE),
                        rng.longs(200, 1, Long.MAX_VALUE))
                .flatMapToLong(s -> s);
    }

    @ParameterizedTest
    @MethodSource("divisors")
    void divideShouldBehaveLikeDivisionOperator(long d) {
        var magic = FastDivision.magicFor(d);
        var rng = new Random(d);

        var dividends = new ArrayList<>(List.of(0L, 1L, -1L, d - 1, d, d + 1, -d, Long.MAX_VALUE, Long.MIN_VALUE, Long.MIN_VALUE + 1));
        rng.longs(100, 0, Long.MAX_VALUE).forEach(dividends::add);
        rng.longs(100).forEach(dividends::add);
        rng.longs(100, -1000, 1000).forEach(k -> dividends.add(d * k + rng.nextLong(-1, 2)));

        assertThat(dividends).allSatisfy(x ->
                assertThat(FastDivision.divide(x, magic.magic(), magic.more())).as("%s / %s", x, d).isEqualTo(x / d));
    }

    @ParameterizedTest
    @ValueSource(longs = {0, -1, -1000, Long.MIN_VALUE})
    void magicForShouldRejectNonPositiveDivisors(long d) {
        assertThatIllegalArgumentException().isThrownBy(() -> FastDivision.magicFor(d));
    }
}
