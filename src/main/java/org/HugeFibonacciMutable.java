package org;

import org.apache.commons.math3.distribution.TDistribution;
import org.apache.commons.math3.stat.descriptive.DescriptiveStatistics;
import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;

import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.RecursiveTask;

@Command(name = "HugeFibonacciMutable", mixinStandardHelpOptions = true)
public class HugeFibonacciMutable implements Runnable {

    // Lower threshold means less parallel splitting overhead for moderate sizes
    // 30k bits ~ 9k digits; above that parallel divide pays off
    private static final int TO_STRING_THRESHOLD = 30_000;
    private static final ForkJoinPool POOL = new ForkJoinPool(Runtime.getRuntime().availableProcessors());
    static {
        // Pre-warm NTT roots for common sizes synchronously (avoid ForkJoin contention)
        for (int logN = 1; logN <= 20; logN++) {
            for (int pi = 0; pi < 3; pi++) {
                try { NTT.fwdRoots(logN, pi); NTT.invRoots(logN, pi); NTT.nInv(logN, pi); } catch (Exception ignored) {}
            }
        }
    }

    // Cache for powers of 10 used in parallel decimal conversion
    private static final ConcurrentHashMap<Integer, BigInteger> POW10_CACHE = new ConcurrentHashMap<>();

    private static BigInteger pow10(int exp) {
        return POW10_CACHE.computeIfAbsent(exp, e -> BigInteger.TEN.pow(e));
    }

    // Precomputed Base Cases (First 17 Fibs 0..987) - covers 4 bits seed (0..15)
    private static final int[] FIB_BASE = {
            0, 1, 1, 2, 3, 5, 8, 13, 21, 34, 55, 89, 144, 233, 377, 610, 987
    };

    @Parameters(index = "0", description = "The nth Fibonacci number to calculate.")
    private int n;

    @Option(names = {"-a", "--average"}, description = "Number of runs for averaging (default = 1)")
    private int runs = 1;

    @Option(names = {"-w", "--warmup"}, description = "Warmup: RUNS,N (default 50,10000)", arity = "0..1", fallbackValue = "50,10000")
    private String warmupConfig = null;

    @Option(names = {"-p", "--print"}, description = "Print F(n) to the console after calculation.")
    private boolean print = false;

    @Option(names = {"-s", "--save"}, description = "Save F(n) as decimal text to the given file.")
    private String saveFile = null;

    public static void main(String[] args) {
        new CommandLine(new HugeFibonacciMutable()).execute(args);
    }

    @Override
    public void run() {
        if (warmupConfig != null) {
            String[] parts = warmupConfig.split(",");
            int warmupRuns = Integer.parseInt(parts[0].trim());
            int warmupN = Integer.parseInt(parts[1].trim());
            System.out.printf("Warming up: %d x F(%d)%n", warmupRuns, warmupN);
            for (int w = 0; w < warmupRuns; w++) computeFib(warmupN);
            System.out.println("Warmup complete.");
        }

        System.out.println("Calculating F(" + n + ") with Parallel Mutable NTT...");

        DescriptiveStatistics stats = new DescriptiveStatistics();
        MutableBigInt lastResult = null;

        for (int x = 0; x < runs; x++) {
            long start = System.nanoTime();
            lastResult = computeFib(n);
            long end = System.nanoTime();

            double secs = (end - start) / 1e9;
            stats.addValue(secs);
            if (runs > 1) System.out.printf("  Run %d: %.4f s%n", x + 1, secs);
        }

        double mean = stats.getMean();
        if (runs > 1) {
            TDistribution td = new TDistribution(stats.getN() - 1);
            double crit = td.inverseCumulativeProbability(1.0 - 0.05 / 2.0);
            double moe = crit * (stats.getStandardDeviation() / Math.sqrt(stats.getN()));
            System.out.println("\\n--- Statistical Analysis ---");
            System.out.printf("Runs:     %d%n", stats.getN());
            System.out.printf("Mean:     %.4f s%n", mean);
            System.out.printf("95%% CI:  [%.4f s, %.4f s]%n", mean - moe, mean + moe);
            System.out.printf("StdDev:   %.4f s%n", stats.getStandardDeviation());
            System.out.printf("Skewness: %.4f%n", stats.getSkewness());
        } else {
            System.out.printf("F(%d) calculated in %.4f s%n", n, mean);
        }

        if ((print || saveFile != null) && lastResult != null) {
            System.out.print("Converting to decimal...");
            long cs = System.nanoTime();
            String s = parallelToString(lastResult.toBigInteger());
            long ce = System.nanoTime();
            System.out.printf(" (%.3f s)%n", (ce - cs) / 1e9);

            if (print) System.out.println(s);

            if (saveFile != null) {
                try {
                    Files.writeString(Path.of(saveFile), s);
                    System.out.println("Saved to " + saveFile);
                } catch (Exception e) {
                    System.err.println("Failed to save: " + e.getMessage());
                }
            }
        }
    }

    private String parallelToString(BigInteger value) {
        return POOL.invoke(new ToStringTask(value));
    }

    static class ToStringTask extends RecursiveTask<String> {
        private final BigInteger n;
        ToStringTask(BigInteger n) { this.n = n; }

        @Override
        protected String compute() {
            if (n.bitLength() < TO_STRING_THRESHOLD) return n.toString();
            int digits = (int)(n.bitLength() * 0.30103) + 1;
            int half = digits / 2;
            BigInteger divisor = pow10(half);
            BigInteger[] parts = n.divideAndRemainder(divisor);
            ToStringTask leftTask = new ToStringTask(parts[0]);
            leftTask.fork();
            // FIX: parallelize right half recursively instead of single-threaded BigInteger.toString().
            // Previously right = parts[1].toString() never split, leaving half the work sequential.
            // By computing right via ToStringTask, both halves recursively split and utilize the ForkJoinPool.
            String right = new ToStringTask(parts[1]).compute();
            if (right.length() < half) {
                int padLen = half - right.length();
                // Use StringBuilder with exact capacity to avoid double allocation of repeat+concat
                StringBuilder sb = new StringBuilder(half);
                sb.append("0".repeat(padLen));
                sb.append(right);
                right = sb.toString();
            }
            String left = leftTask.join();
            // Final concat via StringBuilder with pre-sized capacity avoids intermediate StringConcatFactory overhead for huge strings
            return new StringBuilder(left.length() + right.length()).append(left).append(right).toString();
        }
    }

    private MutableBigInt computeFib(int target) {
        // Early exit for base cases - allocate at least 2 limbs to hold up to 988
        if (target < FIB_BASE.length) {
            MutableBigInt z = new MutableBigInt(2);
            z.fromLong(FIB_BASE[target]);
            return z;
        }

        // Estimate limbs needed: log_phi(n) approx n*log10(phi)/log10(2) bits -> limbs = bits/32
        // Use 0.6942419134 = log2(phi) ; bits = n * log2(phi) ; limbs = bits/32 + slack
        // Approx: limbs ~ n * 0.02165 ; add 16 slack
        // Use 0.022 as conservative previous estimate
        int estLimbs = (int)(target * 0.022) + 32;
        // bufSize is max needed, rounded to next pow2 *2 for extra headroom (for garner carry + shift)
        int bufSize = Integer.highestOneBit(Math.max(estLimbs * 2 - 1, 31)) << 1;
        if (bufSize < 64) bufSize = 64;

        Workspace ws = new Workspace();
        int msb = 31 - Integer.numberOfLeadingZeros(target);

        int prefixBits = Math.min(msb + 1, 4);
        int prefixVal = target >>> (msb + 1 - prefixBits);

        // Allocate initial a,b with enough capacity but not necessarily full bufSize for small prefix
        // Use bufSize for simplicity, but ensure at least 2 limbs for prefix values
        MutableBigInt a = ws.getMutable(Math.max(bufSize, 2));  a.fromLong(FIB_BASE[prefixVal]);
        MutableBigInt b = ws.getMutable(Math.max(bufSize, 2));  b.fromLong(FIB_BASE[prefixVal + 1]);

        for (int i = msb - prefixBits; i >= 0; i--) {
            // Estimate needed size for this iteration: doubling produces ~2*maxLen limbs
            // Compute NTT size n exactly as fibDoubleNTT does, then allocate n+2 rounded to next pow2
            int curMax = Math.max(a.length, b.length);
            int rawSize = Math.max(curMax * 2, 2);
            int logN = 32 - Integer.numberOfLeadingZeros(rawSize - 1);
            if (logN < 1) logN = 1;
            int n = 1 << logN;
            int need = n + 4; // +4 for carry from add/shift and Garner overflow
            int allocSize = Integer.highestOneBit(Math.max(need - 1, 1)) << 1;
            if (allocSize > bufSize) allocSize = bufSize;
            if (allocSize < 16) allocSize = 16;

            MutableBigInt newA = ws.getMutable(allocSize);
            MutableBigInt newB = ws.getMutable(allocSize);

            if (a.length < MutableBigInt.NTT_THRESHOLD &&
                    b.length < MutableBigInt.NTT_THRESHOLD) {
                schoolbookDouble(a, b, newA, newB, ws);
            } else {
                MutableBigInt.fibDoubleNTT(a, b, newA, newB, ws);
            }

            ws.release(a); ws.release(b);
            a = newA; b = newB;

            if (((target >> i) & 1) != 0) {
                // Advance step: (a,b) -> (b, a+b)
                // Need size for a+b: max(a.length,b.length)+1
                int addNeed = Math.max(a.length, b.length) + 2;
                int addAlloc = Integer.highestOneBit(Math.max(addNeed -1, 1)) << 1;
                if (addAlloc > bufSize) addAlloc = bufSize;
                if (addAlloc < 16) addAlloc = 16;
                MutableBigInt nextB = ws.getMutable(addAlloc);
                nextB.copy(a);
                nextB.add(b);

                MutableBigInt oldA = a;
                a = b;
                b = nextB;
                ws.release(oldA);
            }
        }
        // Return a without releasing b (caller will hold; b can be GC'd or consider pooling)
        ws.release(b);
        return a;
    }

    private static void schoolbookDouble(MutableBigInt a, MutableBigInt b,
                                         MutableBigInt outA, MutableBigInt outB, Workspace ws) {
        // Ensure temporary allocations are appropriately sized (small size for schoolbook)
        int tmpSizeA = Math.max(4, Integer.highestOneBit(Math.max(a.length *2, 4)-1)<<1);
        int tmpSizeB = Math.max(4, Integer.highestOneBit(Math.max(b.length *2, 4)-1)<<1);
        int tmpSizeAB = Math.max(4, Integer.highestOneBit(Math.max(a.length + b.length +1, 4)-1)<<1);

        MutableBigInt a2 = ws.getMutable(tmpSizeA);
        a.multiply(a, a2, ws);

        MutableBigInt b2 = ws.getMutable(tmpSizeB);
        b.multiply(b, b2, ws);

        outB.copy(a2);
        outB.add(b2);

        MutableBigInt ab = ws.getMutable(tmpSizeAB);
        a.multiply(b, ab, ws);
        ab.shiftLeftOne();
        ab.subtract(a2);
        outA.copy(ab);

        ws.release(a2); ws.release(b2); ws.release(ab);
    }
}







