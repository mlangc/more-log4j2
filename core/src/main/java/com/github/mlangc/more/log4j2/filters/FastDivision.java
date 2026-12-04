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

import java.math.BigInteger;

/**
 * Division of a {@code long} by a positive divisor that is only known at runtime, using a multiplication by a
 * precomputed magic number instead of a (slow) hardware division.
 *
 * <p>Adapted from the signed 64-bit division of the C library libdivide
 * ({@literal https://github.com/ridiculousfish/libdivide}), via its Java port libdivide4j
 * ({@literal https://github.com/PoslavskySV/libdivide4j}).
 */
final class FastDivision {
    private static final int SHIFT_MASK = 0x3F;
    private static final int ADD_MARKER = 0x40;

    private FastDivision() {
    }

    /**
     * Precomputed data for dividing by a fixed divisor; see {@link #magicFor(long)} and {@link #divide(long, long, int)}.
     *
     * @param magic the magic number, or 0 if the divisor is a power of two
     * @param more  the shift amount in the lower 6 bits, plus {@code ADD_MARKER} if the dividend must be added
     */
    record Magic(long magic, int more) { }

    /**
     * Computes the magic for dividing by {@code d}.
     *
     * @param d the divisor, must be positive
     * @return the magic to pass to {@link #divide(long, long, int)}
     */
    static Magic magicFor(long d) {
        if (d <= 0) {
            throw new IllegalArgumentException("divisor must be positive, but got " + d);
        }

        int floorLog2D = 63 - Long.numberOfLeadingZeros(d);
        if ((d & (d - 1)) == 0) {
            return new Magic(0, floorLog2D);
        }

        var divisor = BigInteger.valueOf(d);
        var quotientAndRemainder = BigInteger.ONE.shiftLeft(63 + floorLog2D).divideAndRemainder(divisor);
        long e = d - quotientAndRemainder[1].longValue();
        if (e < (1L << floorLog2D)) {
            // The smaller power of two works
            return new Magic(quotientAndRemainder[0].longValue() + 1, floorLog2D - 1);
        }

        // The magic number for the larger power needs 65 bits; its lowest 64 bits are stored, and the missing top bit
        // is compensated by adding the dividend (ADD_MARKER)
        long magic = BigInteger.ONE.shiftLeft(64 + floorLog2D).divide(divisor).longValue() + 1;
        return new Magic(magic, floorLog2D | ADD_MARKER);
    }

    /**
     * Returns {@code dividend / d}, rounded towards zero like Java's {@code /}.
     *
     * @param dividend the dividend
     * @param magic    {@link Magic#magic()} for {@code d}
     * @param more     {@link Magic#more()} for {@code d}
     * @return {@code dividend / d}
     */
    static long divide(long dividend, long magic, int more) {
        int shift = more & SHIFT_MASK;
        if (magic == 0) {
            // d is a power of two; add d - 1 to negative dividends to round towards zero
            return (dividend + ((dividend >> 63) & ((1L << shift) - 1))) >> shift;
        }

        long q = Math.multiplyHigh(magic, dividend);
        if ((more & ADD_MARKER) != 0) {
            q += dividend;
        }

        q >>= shift;
        if (q < 0) {
            // Round towards zero
            q += 1;
        }
        return q;
    }
}
