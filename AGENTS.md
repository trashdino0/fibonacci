# AGENTS.md

## Project layout
- Single Maven module in this directory (`pom.xml` here). Parent `fibonacciV2/` is a wrapper with no build file — run all `mvn`/`java` commands with `fibonacci/` as cwd.
- Sources: 4 files in `src/main/java/org/`: `HugeFibonacciMutable.java` (picocli CLI, fast-doubling loop, `ToStringTask`, warmup/stats), `MutableBigInt.java` (limb array `int[] mag` LE, schoolbook/NTT multiply, `fibDoubleNTT`, Garner CRT, `Unsafe` → `BigInteger`), `NTT.java` (3-prime DIT NTT, Barrett `mulmod`, layered roots), `Workspace.java` (pooled `int[]`/`long[]`/`MutableBigInt` by pow2 class).
- No `src/test`, no CI workflows, no formatter/linter/typecheck config, no `opencode.json`.

## Build & run
- Requirements: Java 21 ( `maven.compiler.source/target=21`, `.idea/misc.xml` languageLevel `JDK_21`), Maven 3.9+.
- Build: `mvn clean package` — produces `target/fibonacci-1.0-SNAPSHOT.jar` (shaded fat jar, `Main-Class: org.HugeFibonacciMutable` via `maven-shade-plugin:3.5.2`) plus `original-*.jar`. `dependency-reduced-pom.xml` is a shade side-effect — do not commit.
- Run: `java -jar target/fibonacci-1.0-SNAPSHOT.jar [options] <n>`
  - `-a N --average N`  stat run, `-w [RUNS,N] --warmup` default `50,10000` when bare, `-p --print`, `-s FILE --save`, `-h/--help`, `-V/--version`.
  - Sanity check: `java -jar target/fibonacci-1.0-SNAPSHOT.jar 100000 -p | head`
- There are no tests to run. Verify changes with `mvn clean package` and a small compute (e.g. `10000` or `100000`); large `n` (10M+) is expensive and dominated by `ToStringTask`.

## Architecture gotchas
- `MutableBigInt` uses `sun.misc.Unsafe` (`src/main/java/org/MutableBigInt.java:11`) to `allocateInstance(BigInteger.class)` and poke `mag`/`signum`/`bitCount`/`bitLength`/`lowestSetBit`/`firstNonzeroIntNum` via `objectFieldOffset`. Brittle across JDK releases — test on JDK 21.0.8 before changing.
- NTT uses 3 primes `<2^30` (`998244353`, `167772161`, `469762049`, primitive root 3) so `a*b <2^60` fits in `long`. `mulmod` (`NTT.java:67`) is Barrett via `double` (`1.0/p`), off by ≤1, corrected with one `if`. All `% p` in butterfly replaced. Bottleneck prime is P1 (max transform 2^23) → exact for NTT sizes ≤ 2^23 (≈ F(n) up to ~190M).
- Two `ForkJoinPool`s: `HugeFibonacciMutable.POOL` (`availableProcessors`) for `ToStringTask` and `MutableBigInt.POOL` (default) for NTT. `NTT` root tables (`FWD_CACHE`/`INV_CACHE`/`NINV_CACHE`) are `ConcurrentHashMap` keyed `logN*3+pi`; `HugeFibonacciMutable` static block pre-warms `logN 1..20` for all 3 primes — do not remove.
- Cutoffs: `MutableBigInt.NTT_THRESHOLD=64` limbs, `PARALLEL_NTT_MIN_N=4096`, `HugeFibonacciMutable.TO_STRING_THRESHOLD=30000` bits (README says 50000 — code is 30000 at `HugeFibonacciMutable.java:22`).
- `Workspace` pools by pow2 index `32-numberOfLeadingZeros(size-1)` (`Workspace.java:23`). `getLongArray`/`getIntArray` zero only `0..size`; `getLongArrayNoClear` leaves garbage — callers must `fillLong`/overwrite. Always pair `get*` with `release`; leaked buffers are silent until next large `n`.
- `fibDoubleNTT` (`MutableBigInt.java:263`) reuses forward transforms: computes `a²`,`b²`,`a·b` from same `fa`/`fb` then `F(2k)=2ab-a²`, `F(2k+1)=a²+b²`. Parallel fork is `forward fb` + inline `forward fa`, and `inverse rA2`/`rB2` forked + inline `rAB`.

## Conventions
- `mag` is little-endian `int[]`, `length` is used limbs; arrays sized to next pow2 for NTT alignment. `shiftLeftOne`/`add`/`subtract` throw `IllegalStateException: overflow` if dest too small — caller (`HugeFibonacciMutable.computeFib`) pre-computes `need = (1<<logN)+4` rounded to pow2.
- No codegen/migrations/env files. Do not add `target/`, `out/`, `dependency-reduced-pom.xml`, `qodana.yaml`, or `.idea/libraries/` (see `.gitignore:1`).
