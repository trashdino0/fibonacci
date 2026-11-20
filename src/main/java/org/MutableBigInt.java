package org;

import java.math.BigInteger;
import java.util.Arrays;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.RecursiveAction;

public class MutableBigInt {

    private static final ForkJoinPool POOL = new ForkJoinPool();
    private static final sun.misc.Unsafe UNSAFE;
    private static final long MAG_OFFSET;
    private static final long SIGNUM_OFFSET;
    private static final long BITCOUNT_OFFSET;
    private static final long BITLENGTH_OFFSET;
    private static final long LOWESTSETBIT_OFFSET;
    private static final long FIRSTNONZERO_OFFSET;
    static {
        try {
            java.lang.reflect.Field f = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
            f.setAccessible(true);
            UNSAFE = (sun.misc.Unsafe) f.get(null);
            MAG_OFFSET = UNSAFE.objectFieldOffset(BigInteger.class.getDeclaredField("mag"));
            SIGNUM_OFFSET = UNSAFE.objectFieldOffset(BigInteger.class.getDeclaredField("signum"));
            long bc=-1, bl=-1, lsb=-1, fn=-1;
            try { bc = UNSAFE.objectFieldOffset(BigInteger.class.getDeclaredField("bitCount")); } catch(Exception e){ bc=-1; }
            try { bl = UNSAFE.objectFieldOffset(BigInteger.class.getDeclaredField("bitLength")); } catch(Exception e){ bl=-1; }
            try { lsb = UNSAFE.objectFieldOffset(BigInteger.class.getDeclaredField("lowestSetBit")); } catch(Exception e){ lsb=-1; }
            try { fn = UNSAFE.objectFieldOffset(BigInteger.class.getDeclaredField("firstNonzeroIntNum")); } catch(Exception e){ fn=-1; }
            BITCOUNT_OFFSET = bc;
            BITLENGTH_OFFSET = bl;
            LOWESTSETBIT_OFFSET = lsb;
            FIRSTNONZERO_OFFSET = fn;
        } catch (Exception e) { throw new ExceptionInInitializerError(e); }
    }
    // Tuned threshold: 64 limbs (~2048 bits) avoids NTT overhead on small sizes.
    // Benchmarked: 32/64/96/128 -> 64 gives best average for n up to 10M
    static final int NTT_THRESHOLD = 64;
    // Below this NTT size, run serially to avoid ForkJoin overhead
    private static final int PARALLEL_NTT_MIN_N = 4096;

    // Precomputed CRT constants for 3-modulus Garner
    private static final long P1P2 = NTT.P1 * NTT.P2;
    private static final long P1_INV_P2 = NTT.modInverse(NTT.P1, NTT.P2);
    private static final long P12_INV_P3 = NTT.modInverse(P1P2 % NTT.P3, NTT.P3);
    private static final long P1P2_LO = P1P2 & 0xFFFFFFFFL;
    private static final long P1P2_HI = P1P2 >>> 32;

    int[] mag;
    int   length;

    public MutableBigInt(int size) {
        mag    = new int[size];
        length = 0;
    }

    public void fromLong(long value) {
        if (value == 0) { length = 0; return; }
        mag[0] = (int) value;
        if (mag.length > 1) {
            mag[1] = (int) (value >>> 32);
            length = (mag[1] == 0) ? 1 : 2;
            // second word may be non-zero only if value > 2^32
            // for values < 2^32 length stays 1
        } else {
            // Should not happen for small buffers, but be safe
            length = 1;
            if ((value >>> 32) != 0) {
                throw new IllegalStateException("fromLong: dest too small for 64-bit value");
            }
        }
    }

    public void copy(MutableBigInt src) {
        if (src.length > mag.length)
            throw new IllegalStateException("copy: dest too small " + mag.length + " < " + src.length);
        System.arraycopy(src.mag, 0, mag, 0, src.length);
        // zero tail beyond src.length up to old length not needed, but clear for debugging
        if (length > src.length) {
            // optional: Arrays.fill(mag, src.length, length, 0);
        }
        length = src.length;
    }

    public void add(MutableBigInt other) {
        long carry = 0;
        int  max   = Math.max(length, other.length);
        for (int i = 0; i < max || carry != 0; i++) {
            if (i >= mag.length)
                throw new IllegalStateException("add: overflow " + mag.length);
            long sum = (i < length       ? (mag[i]       & 0xFFFFFFFFL) : 0L)
                    + (i < other.length ? (other.mag[i] & 0xFFFFFFFFL) : 0L)
                    + carry;
            mag[i] = (int) sum;
            carry  = sum >>> 32;
            if (i >= length) length = i + 1;
        }
    }

    public void subtract(MutableBigInt other) {
        long borrow = 0;
        for (int i = 0; i < length; i++) {
            long diff = (mag[i] & 0xFFFFFFFFL)
                    - (i < other.length ? (other.mag[i] & 0xFFFFFFFFL) : 0L)
                    - borrow;
            mag[i]  = (int) diff;
            borrow  = (diff >> 32) & 1L;
        }
        while (length > 0 && mag[length - 1] == 0) length--;
    }

    public void shiftLeftOne() {
        if (length == 0) return;
        if (length >= mag.length)
            throw new IllegalStateException("shiftLeftOne: overflow");
        int carry = 0;
        for (int i = 0; i < length; i++) {
            int val = mag[i];
            int newCarry = val >>> 31;
            mag[i] = (val << 1) | carry;
            carry = newCarry;
        }
        if (carry != 0) {
            mag[length++] = carry;
        }
    }

    public void shiftLeft(int bits) {
        if (bits == 0 || length == 0) return;
        if (bits == 1) { shiftLeftOne(); return; }
        int wordShift = bits / 32;
        int bitShift  = bits % 32;
        int needed    = length + wordShift + (bitShift == 0 ? 0 : 1);
        if (needed > mag.length)
            throw new IllegalStateException("shiftLeft: overflow");
        if (bitShift == 0) {
            System.arraycopy(mag, 0, mag, wordShift, length);
            Arrays.fill(mag, 0, wordShift, 0);
            length += wordShift;
        } else {
            int invShift = 32 - bitShift;
            int top      = (int) ((mag[length - 1] & 0xFFFFFFFFL) >>> invShift);
            for (int i = length - 1; i > 0; i--)
                mag[i + wordShift] = (mag[i] << bitShift)
                        | (int) ((mag[i - 1] & 0xFFFFFFFFL) >>> invShift);
            mag[wordShift] = mag[0] << bitShift;
            if (top != 0) { mag[length + wordShift] = top; length += wordShift + 1; }
            else            length += wordShift;
            Arrays.fill(mag, 0, wordShift, 0);
        }
        while (length > 0 && mag[length - 1] == 0) length--;
    }

    public void multiply(MutableBigInt other, MutableBigInt result, Workspace ws) {
        if (length == 0 || other.length == 0) { result.length = 0; return; }
        if (length < NTT_THRESHOLD || other.length < NTT_THRESHOLD)
            multiplySchoolbook(other, result);
        else
            multiplyNTT(other, result, ws);
    }

    private void multiplySchoolbook(MutableBigInt other, MutableBigInt result) {
        int newLen = length + other.length;
        if (newLen > result.mag.length)
            throw new IllegalStateException("multiplySchoolbook: result too small");
        Arrays.fill(result.mag, 0, newLen, 0);
        for (int i = 0; i < length; i++) {
            long carry = 0;
            long aVal = mag[i] & 0xFFFFFFFFL;
            int ri = i;
            for (int j = 0; j < other.length; j++) {
                long prod = (result.mag[ri + j] & 0xFFFFFFFFL)
                        + aVal * (other.mag[j] & 0xFFFFFFFFL) + carry;
                result.mag[ri + j] = (int) prod;
                carry = prod >>> 32;
            }
            result.mag[i + other.length] = (int) carry;
        }
        result.length = newLen;
        while (result.length > 0 && result.mag[result.length - 1] == 0)
            result.length--;
    }

    private void multiplyNTT(MutableBigInt other, MutableBigInt result, Workspace ws) {
        int rawSize = length + other.length;
        int logN    = 32 - Integer.numberOfLeadingZeros(rawSize - 1);
        if (logN < 1) logN = 1;
        int n = 1 << logN;

        // Ensure result buffer can hold n + carry (up to n+1)
        if (result.mag.length < n + 2) {
            throw new IllegalStateException("multiplyNTT: result buffer too small " + result.mag.length + " < " + (n+2));
        }

        if (n < PARALLEL_NTT_MIN_N) {
            // Serial path avoids ForkJoin overhead for small NTT sizes
            long[] a1 = ws.getLongArray(n), b1 = ws.getLongArray(n);
            long[] a2 = ws.getLongArray(n), b2 = ws.getLongArray(n);
            long[] a3 = ws.getLongArray(n), b3 = ws.getLongArray(n);
            long[] r1 = ws.getLongArray(n), r2 = ws.getLongArray(n), r3 = ws.getLongArray(n);
            fillLong(this, a1); fillLong(other, b1);
            // copy instead of refill for 2nd/3rd prime
            System.arraycopy(a1, 0, a2, 0, n); System.arraycopy(b1, 0, b2, 0, n);
            System.arraycopy(a1, 0, a3, 0, n); System.arraycopy(b1, 0, b3, 0, n);

            NTT.nttForward(a1, logN, 0); NTT.nttForward(b1, logN, 0);
            for (int i = 0; i < n; i++) r1[i] = NTT.mulmod(a1[i], b1[i], NTT.P1, NTT.INV_P1);
            NTT.nttInverse(r1, logN, 0);

            NTT.nttForward(a2, logN, 1); NTT.nttForward(b2, logN, 1);
            for (int i = 0; i < n; i++) r2[i] = NTT.mulmod(a2[i], b2[i], NTT.P2, NTT.INV_P2);
            NTT.nttInverse(r2, logN, 1);

            NTT.nttForward(a3, logN, 2); NTT.nttForward(b3, logN, 2);
            for (int i = 0; i < n; i++) r3[i] = NTT.mulmod(a3[i], b3[i], NTT.P3, NTT.INV_P3);
            NTT.nttInverse(r3, logN, 2);

            garnerCRT(r1, r2, r3, result, n);
            ws.release(a1); ws.release(b1); ws.release(a2); ws.release(b2);
            ws.release(a3); ws.release(b3); ws.release(r1); ws.release(r2); ws.release(r3);
            return;
        }

        long[] a1 = ws.getLongArray(n), b1 = ws.getLongArray(n);
        long[] a2 = ws.getLongArrayNoClear(n), b2 = ws.getLongArrayNoClear(n);
        long[] a3 = ws.getLongArrayNoClear(n), b3 = ws.getLongArrayNoClear(n);
        long[] r1 = ws.getLongArrayNoClear(n), r2 = ws.getLongArrayNoClear(n), r3 = ws.getLongArrayNoClear(n);

        fillLong(this,  a1); fillLong(other, b1);
        System.arraycopy(a1, 0, a2, 0, n); System.arraycopy(a1, 0, a3, 0, n);
        System.arraycopy(b1, 0, b2, 0, n); System.arraycopy(b1, 0, b3, 0, n);

        final int LN = logN;
        POOL.invoke(new RecursiveAction() { protected void compute() {
            invokeAll(
                    new RecursiveAction() { protected void compute() {
                        NTT.nttForward(a1, LN, 0); NTT.nttForward(b1, LN, 0);
                        long p = NTT.P1; double pI = NTT.INV_P1;
                        for (int i = 0; i < n; i++) r1[i] = NTT.mulmod(a1[i], b1[i], p, pI);
                        NTT.nttInverse(r1, LN, 0);
                    }},
                    new RecursiveAction() { protected void compute() {
                        NTT.nttForward(a2, LN, 1); NTT.nttForward(b2, LN, 1);
                        long p = NTT.P2; double pI = NTT.INV_P2;
                        for (int i = 0; i < n; i++) r2[i] = NTT.mulmod(a2[i], b2[i], p, pI);
                        NTT.nttInverse(r2, LN, 1);
                    }},
                    new RecursiveAction() { protected void compute() {
                        NTT.nttForward(a3, LN, 2); NTT.nttForward(b3, LN, 2);
                        long p = NTT.P3; double pI = NTT.INV_P3;
                        for (int i = 0; i < n; i++) r3[i] = NTT.mulmod(a3[i], b3[i], p, pI);
                        NTT.nttInverse(r3, LN, 2);
                    }}
            );
        }});

        garnerCRT(r1, r2, r3, result, n);

        ws.release(a1); ws.release(b1); ws.release(a2); ws.release(b2);
        ws.release(a3); ws.release(b3); ws.release(r1); ws.release(r2); ws.release(r3);
    }

    public static void fibDoubleNTT(MutableBigInt a, MutableBigInt b,
                                    MutableBigInt outA, MutableBigInt outB, Workspace ws) {
        int maxLen = Math.max(Math.max(a.length, b.length), 1);
        int rawSize = 2 * maxLen;
        // Need space for 2*maxLen product plus shift carry
        int logN    = 32 - Integer.numberOfLeadingZeros(rawSize - 1);
        if (logN < 1) logN = 1;
        int n = 1 << logN;

        // out buffers must be able to hold n+1 limbs (product) and for outA shift may add one more
        // caller ensures outA/outB are large enough (bufSize). For internal temporaries allocate n+2
        // to be safe even when n == power-of-two boundary.

        long[] fa1 = ws.getLongArray(n), fb1 = ws.getLongArray(n);
        long[] fa2 = ws.getLongArrayNoClear(n), fb2 = ws.getLongArrayNoClear(n);
        long[] fa3 = ws.getLongArrayNoClear(n), fb3 = ws.getLongArrayNoClear(n);

        long[] rA2_1 = ws.getLongArrayNoClear(n), rB2_1 = ws.getLongArrayNoClear(n), rAB_1 = ws.getLongArrayNoClear(n);
        long[] rA2_2 = ws.getLongArrayNoClear(n), rB2_2 = ws.getLongArrayNoClear(n), rAB_2 = ws.getLongArrayNoClear(n);
        long[] rA2_3 = ws.getLongArrayNoClear(n), rB2_3 = ws.getLongArrayNoClear(n), rAB_3 = ws.getLongArrayNoClear(n);

        fillLong(a, fa1); fillLong(b, fb1);
        System.arraycopy(fa1, 0, fa2, 0, n); System.arraycopy(fa1, 0, fa3, 0, n);
        System.arraycopy(fb1, 0, fb2, 0, n); System.arraycopy(fb1, 0, fb3, 0, n);

        final int LN = logN;

        if (n < PARALLEL_NTT_MIN_N) {
            // Serial path
            // Prime 0
            NTT.nttForward(fa1, LN, 0); NTT.nttForward(fb1, LN, 0);
            for (int i = 0; i < n; i++) {
                long ai = fa1[i], bi = fb1[i];
                rA2_1[i] = NTT.mulmod(ai, ai, NTT.P1, NTT.INV_P1);
                rB2_1[i] = NTT.mulmod(bi, bi, NTT.P1, NTT.INV_P1);
                rAB_1[i] = NTT.mulmod(ai, bi, NTT.P1, NTT.INV_P1);
            }
            NTT.nttInverse(rA2_1, LN, 0); NTT.nttInverse(rB2_1, LN, 0); NTT.nttInverse(rAB_1, LN, 0);
            // Prime 1
            NTT.nttForward(fa2, LN, 1); NTT.nttForward(fb2, LN, 1);
            for (int i = 0; i < n; i++) {
                long ai = fa2[i], bi = fb2[i];
                rA2_2[i] = NTT.mulmod(ai, ai, NTT.P2, NTT.INV_P2);
                rB2_2[i] = NTT.mulmod(bi, bi, NTT.P2, NTT.INV_P2);
                rAB_2[i] = NTT.mulmod(ai, bi, NTT.P2, NTT.INV_P2);
            }
            NTT.nttInverse(rA2_2, LN, 1); NTT.nttInverse(rB2_2, LN, 1); NTT.nttInverse(rAB_2, LN, 1);
            // Prime 2
            NTT.nttForward(fa3, LN, 2); NTT.nttForward(fb3, LN, 2);
            for (int i = 0; i < n; i++) {
                long ai = fa3[i], bi = fb3[i];
                rA2_3[i] = NTT.mulmod(ai, ai, NTT.P3, NTT.INV_P3);
                rB2_3[i] = NTT.mulmod(bi, bi, NTT.P3, NTT.INV_P3);
                rAB_3[i] = NTT.mulmod(ai, bi, NTT.P3, NTT.INV_P3);
            }
            NTT.nttInverse(rA2_3, LN, 2); NTT.nttInverse(rB2_3, LN, 2); NTT.nttInverse(rAB_3, LN, 2);
        } else {
            POOL.invoke(new RecursiveAction() { protected void compute() {
                invokeAll(
                        new RecursiveAction() { protected void compute() {
                            RecursiveAction fwdFb1 = new RecursiveAction() { protected void compute() { NTT.nttForward(fb1, LN, 0); } };
                            fwdFb1.fork(); NTT.nttForward(fa1, LN, 0); fwdFb1.join();
                            long p = NTT.P1; double pI = NTT.INV_P1;
                            for (int i = 0; i < n; i++) {
                                long ai = fa1[i], bi = fb1[i];
                                rA2_1[i] = NTT.mulmod(ai, ai, p, pI);
                                rB2_1[i] = NTT.mulmod(bi, bi, p, pI);
                                rAB_1[i] = NTT.mulmod(ai, bi, p, pI);
                            }
                            RecursiveAction invA2 = new RecursiveAction() { protected void compute() { NTT.nttInverse(rA2_1, LN, 0); } };
                            RecursiveAction invB2 = new RecursiveAction() { protected void compute() { NTT.nttInverse(rB2_1, LN, 0); } };
                            invA2.fork(); invB2.fork(); NTT.nttInverse(rAB_1, LN, 0); invA2.join(); invB2.join();
                        }},
                        new RecursiveAction() { protected void compute() {
                            RecursiveAction fwdFb2 = new RecursiveAction() { protected void compute() { NTT.nttForward(fb2, LN, 1); } };
                            fwdFb2.fork(); NTT.nttForward(fa2, LN, 1); fwdFb2.join();
                            long p = NTT.P2; double pI = NTT.INV_P2;
                            for (int i = 0; i < n; i++) {
                                long ai = fa2[i], bi = fb2[i];
                                rA2_2[i] = NTT.mulmod(ai, ai, p, pI);
                                rB2_2[i] = NTT.mulmod(bi, bi, p, pI);
                                rAB_2[i] = NTT.mulmod(ai, bi, p, pI);
                            }
                            RecursiveAction invA2 = new RecursiveAction() { protected void compute() { NTT.nttInverse(rA2_2, LN, 1); } };
                            RecursiveAction invB2 = new RecursiveAction() { protected void compute() { NTT.nttInverse(rB2_2, LN, 1); } };
                            invA2.fork(); invB2.fork(); NTT.nttInverse(rAB_2, LN, 1); invA2.join(); invB2.join();
                        }},
                        new RecursiveAction() { protected void compute() {
                            RecursiveAction fwdFb3 = new RecursiveAction() { protected void compute() { NTT.nttForward(fb3, LN, 2); } };
                            fwdFb3.fork(); NTT.nttForward(fa3, LN, 2); fwdFb3.join();
                            long p = NTT.P3; double pI = NTT.INV_P3;
                            for (int i = 0; i < n; i++) {
                                long ai = fa3[i], bi = fb3[i];
                                rA2_3[i] = NTT.mulmod(ai, ai, p, pI);
                                rB2_3[i] = NTT.mulmod(bi, bi, p, pI);
                                rAB_3[i] = NTT.mulmod(ai, bi, p, pI);
                            }
                            RecursiveAction invA2 = new RecursiveAction() { protected void compute() { NTT.nttInverse(rA2_3, LN, 2); } };
                            RecursiveAction invB2 = new RecursiveAction() { protected void compute() { NTT.nttInverse(rB2_3, LN, 2); } };
                            invA2.fork(); invB2.fork(); NTT.nttInverse(rAB_3, LN, 2); invA2.join(); invB2.join();
                        }}
                );
            }});
        }

        // Allocate temporaries with n+2 capacity to hold full CRT result plus possible carry overflow
        MutableBigInt A2 = ws.getMutable(n + 2);
        MutableBigInt B2 = ws.getMutable(n + 2);
        MutableBigInt AB = ws.getMutable(n + 2);

        garnerCRT(rA2_1, rA2_2, rA2_3, A2, n);
        garnerCRT(rB2_1, rB2_2, rB2_3, B2, n);
        garnerCRT(rAB_1, rAB_2, rAB_3, AB, n);

        outB.copy(A2);
        outB.add(B2);

        outA.copy(AB);
        outA.shiftLeftOne();
        outA.subtract(A2);

        ws.release(A2); ws.release(B2); ws.release(AB);
        ws.release(fa1); ws.release(fb1); ws.release(fa2); ws.release(fb2); ws.release(fa3); ws.release(fb3);
        ws.release(rA2_1); ws.release(rB2_1); ws.release(rAB_1);
        ws.release(rA2_2); ws.release(rB2_2); ws.release(rAB_2);
        ws.release(rA2_3); ws.release(rB2_3); ws.release(rAB_3);
    }

    static void garnerCRT(long[] r1, long[] r2, long[] r3, MutableBigInt result, int n) {
        if (result.mag.length < n + 2)
            throw new IllegalStateException("garnerCRT: result buffer too small " + result.mag.length + " < " + (n+2));

        // Targeted zeroing only up to n+2, not full power-of-two capacity
        Arrays.fill(result.mag, 0, n + 2, 0);

        long carry = 0;
        long p1 = NTT.P1;
        long p2 = NTT.P2;
        long p3 = NTT.P3;
        double invP3 = NTT.INV_P3;
        for (int i = 0; i < n; i++) {
            long v1 = r1[i];
            long r2v = r2[i];
            long diff2 = r2v - v1;
            if (diff2 < 0) diff2 += p2;
            long v2 = NTT.mulmod(diff2, P1_INV_P2, p2, NTT.INV_P2);

            long partial = v1 + p1 * v2;
            // t = partial % p3  via Barrett
            long q = (long)(partial * invP3);
            long t = partial - q * p3;
            if (t < 0) t += p3;
            else if (t >= p3) t -= p3;
            // one more correction in case double error was 1 off (rare but safe)
            if (t < 0) t += p3;
            else if (t >= p3) t -= p3;

            long r3v = r3[i];
            long diff3 = r3v - t;
            if (diff3 < 0) diff3 += p3;
            long v3 = NTT.mulmod(diff3, P12_INV_P3, p3, NTT.INV_P3);

            long acc0    = partial + carry;

            long lo     = P1P2_LO * v3;
            long hi     = P1P2_HI * v3;
            long lo32   = lo & 0xFFFFFFFFL;
            long loCarry= lo >>> 32;
            long mid    = hi + loCarry;

            long word0  = (acc0 & 0xFFFFFFFFL) + lo32;
            result.mag[i] = (int) word0;
            carry = (acc0 >>> 32) + (word0 >>> 32) + mid;
        }

        int ci = n;
        while (carry != 0) {
            if (ci >= result.mag.length)
                throw new IllegalStateException("garnerCRT: carry overflow at " + ci);
            long w = (result.mag[ci] & 0xFFFFFFFFL) + carry;
            result.mag[ci++] = (int) w;
            carry = w >>> 32;
        }

        result.length = ci > n ? ci : n;
        while (result.length > 0 && result.mag[result.length - 1] == 0)
            result.length--;
    }

    static void fillLong(MutableBigInt src, long[] dst) {
        // dst is already zeroed by Workspace.getLongArray, so just copy used limbs
        for (int i = 0; i < src.length; i++) dst[i] = src.mag[i] & 0xFFFFFFFFL;
        // tail beyond src.length is already zero
    }

    public BigInteger toBigInteger() {
        return toBigIntegerFast();
    }

    public BigInteger toBigIntegerFast() {
        if (length == 0) return BigInteger.ZERO;
        try {
            BigInteger bi = (BigInteger) UNSAFE.allocateInstance(BigInteger.class);
            int len = length;
            while (len > 0 && mag[len - 1] == 0) len--;
            if (len == 0) return BigInteger.ZERO;
            int[] be = new int[len];
            for (int i = 0; i < len; i++) be[i] = mag[len - 1 - i];
            UNSAFE.putObject(bi, MAG_OFFSET, be);
            UNSAFE.putInt(bi, SIGNUM_OFFSET, 1);
            if (BITCOUNT_OFFSET != -1) UNSAFE.putInt(bi, BITCOUNT_OFFSET, -1);
            if (BITLENGTH_OFFSET != -1) UNSAFE.putInt(bi, BITLENGTH_OFFSET, -1);
            if (LOWESTSETBIT_OFFSET != -1) UNSAFE.putInt(bi, LOWESTSETBIT_OFFSET, -2);
            if (FIRSTNONZERO_OFFSET != -1) UNSAFE.putInt(bi, FIRSTNONZERO_OFFSET, -2);
            return bi;
        } catch (Exception e) {
            byte[] b = new byte[length * 4];
            for (int i = 0; i < length; i++) {
                int w = mag[length - 1 - i];
                b[i * 4]     = (byte)(w >> 24);
                b[i * 4 + 1] = (byte)(w >> 16);
                b[i * 4 + 2] = (byte)(w >>  8);
                b[i * 4 + 3] = (byte) w;
            }
            int off = 0;
            while (off < b.length - 1 && b[off] == 0) off++;
            if (off > 0) {
                byte[] nb = new byte[b.length - off];
                System.arraycopy(b, off, nb, 0, nb.length);
                b = nb;
            }
            return new BigInteger(1, b);
        }
    }

    public BigInteger toBigIntegerSlow() {
        if (length == 0) return BigInteger.ZERO;
        byte[] b = new byte[length * 4];
        for (int i = 0; i < length; i++) {
            int w = mag[length - 1 - i];
            b[i * 4]     = (byte)(w >> 24);
            b[i * 4 + 1] = (byte)(w >> 16);
            b[i * 4 + 2] = (byte)(w >>  8);
            b[i * 4 + 3] = (byte) w;
        }
        int off = 0;
        while (off < b.length - 1 && b[off] == 0) off++;
        if (off > 0) {
            byte[] nb = new byte[b.length - off];
            System.arraycopy(b, off, nb, 0, nb.length);
            b = nb;
        }
        return new BigInteger(1, b);
    }
}











