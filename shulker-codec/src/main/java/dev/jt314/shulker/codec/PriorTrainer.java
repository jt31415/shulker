package dev.jt314.shulker.codec;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Collects statistics over sample chunks and builds a portable {@link CodecPrior}.
 * Not thread-safe; use one trainer per thread and {@link #merge} them.
 *
 * <p>Frequency tables use the adaptive models' units (INC per occurrence, ESC_INC per
 * distinct symbol for the escape) and are scaled so each table's total is at most
 * {@code totalCap}: the cap sets how strongly the prior resists a chunk's own statistics.
 */
public final class PriorTrainer {
    /** Caps keep primed models small enough for the linear-scan coders. */
    static final int MAX_CTX_SYMBOLS = 256;
    static final int MAX_O0_SYMBOLS = 1024;
    /** (below, prediction) contexts seen fewer times than this are left out of the prior. */
    static final int MIN_L2_OBSERVATIONS = 4;
    /** Flag probabilities are clamped to [2^15, 2^31 - 2^15] (31-bit scale). */
    private static final int FLAG_CLAMP = 1 << 15;
    private static final int FLAG_COUNT_CAP = 255;

    private final Palette palette;
    private final Options opt;
    private final int n;
    private final boolean[] air;
    /** key(pred, pattern, missCount, lowerAgree) -> {total, misses} */
    private final HashMap<Long, long[]> flagStats = new HashMap<>();
    private final HashMap<Integer, HashMap<Integer, long[]>> l1Counts = new HashMap<>();
    private final HashMap<Long, HashMap<Integer, long[]>> l2Counts = new HashMap<>();
    private final long[] o0Counts;
    /** Candidate flag contexts -> {total, misses}. */
    private final long[] candTotal = new long[ShulkerCodec.CAND_CONTEXTS];
    private final long[] candMiss = new long[ShulkerCodec.CAND_CONTEXTS];
    private final int[] ex;
    private int stamp;
    private final int[] cv = new int[ShulkerCodec.NB], cs = new int[ShulkerCodec.NB], cr = new int[ShulkerCodec.NB];
    private byte[] missed = new byte[0];
    private long chunks;

    public PriorTrainer(Palette palette, Options options) {
        this.palette = palette;
        this.opt = options;
        this.n = palette.size();
        this.air = java.util.Arrays.copyOf(palette.airTable(), n + 1);
        this.o0Counts = new long[n];
        this.ex = new int[n + 1];
    }

    public long chunks() {
        return chunks;
    }

    public void add(int[] blocks) {
        chunks++;
        final int B = n;
        if (missed.length < blocks.length) missed = new byte[blocks.length];
        boolean rich = opt.flagContext == Options.FlagContext.RICH;
        boolean useL2 = opt.stage2 == Options.Stage2.BELOW_AND_PREDICTION;
        for (int i = 0; i < blocks.length; i++) {
            int b = i >= ShulkerCodec.LAYER ? blocks[i - ShulkerCodec.LAYER] : B;
            int w = (i & 15) != 0 ? blocks[i - 1] : B;
            int no = (i & 0xF0) != 0 ? blocks[i - 16] : B;
            int s = blocks[i];
            int pred = ShulkerCodec.predict(opt.predictor, b, w, no, B);
            if (pred >= 0) {
                int pat = ShulkerCodec.pattern(opt.predictor, b, w, no);
                int mc = rich ? ShulkerCodec.missCount(missed, i) : 0;
                int la = rich ? ShulkerCodec.lowerAgree(blocks, i, pred) : 0;
                long key = ((long) pred << 8) | (pat << 4) | (mc << 2) | la;
                long[] st = flagStats.computeIfAbsent(key, k -> new long[2]);
                st[0]++;
                if (s == pred) {
                    missed[i] = 0;
                    continue;
                }
                st[1]++;
            }
            missed[i] = 1;
            if (opt.candidates) {
                if (++stamp == Integer.MAX_VALUE) {
                    java.util.Arrays.fill(ex, 0);
                    stamp = 1;
                }
                if (pred >= 0) ex[pred] = stamp;
                int k = Math.min(ShulkerCodec.MAX_CAND, ShulkerCodec.gather(blocks, i, ex, stamp, cv, cs, cr));
                boolean matched = false;
                for (int r = 0; r < k && !matched; r++) {
                    int ctx = ShulkerCodec.candContext(r, cs[r], cr[r]);
                    candTotal[ctx]++;
                    if (cv[r] == s) matched = true;
                    else candMiss[ctx]++;
                }
                if (matched) continue;
            }
            l1Counts.computeIfAbsent(b, k -> new HashMap<>()).computeIfAbsent(s, k -> new long[1])[0]++;
            if (useL2) {
                l2Counts.computeIfAbsent(ShulkerCodec.l2Key(b, pred), k -> new HashMap<>())
                        .computeIfAbsent(s, k -> new long[1])[0]++;
            }
            o0Counts[s]++;
        }
    }

    /** Adds another trainer's statistics (same palette and options) into this one. */
    public void merge(PriorTrainer o) {
        if (o.palette != palette || !o.opt.equals(opt)) throw new IllegalArgumentException("mismatched trainer");
        chunks += o.chunks;
        o.flagStats.forEach((k, v) -> {
            long[] t = flagStats.computeIfAbsent(k, x -> new long[2]);
            t[0] += v[0];
            t[1] += v[1];
        });
        o.l1Counts.forEach((k, m) -> mergeCounts(l1Counts.computeIfAbsent(k, x -> new HashMap<>()), m));
        o.l2Counts.forEach((k, m) -> mergeCounts(l2Counts.computeIfAbsent(k, x -> new HashMap<>()), m));
        for (int i = 0; i < n; i++) o0Counts[i] += o.o0Counts[i];
        for (int i = 0; i < candTotal.length; i++) {
            candTotal[i] += o.candTotal[i];
            candMiss[i] += o.candMiss[i];
        }
    }

    private static void mergeCounts(HashMap<Integer, long[]> into, HashMap<Integer, long[]> from) {
        from.forEach((s, c) -> into.computeIfAbsent(s, x -> new long[1])[0] += c[0]);
    }

    public CodecPrior build(int totalCap) {
        // Local state table: every palette ID the prior refers to.
        LinkedHashMap<Integer, Integer> local = new LinkedHashMap<>();
        List<String> states = new ArrayList<>();
        java.util.function.IntUnaryOperator loc = id -> {
            if (id < 0 || id == n) return -1;
            return local.computeIfAbsent(id, k -> {
                states.add(palette.state(k));
                return states.size() - 1;
            });
        };

        // Prediction classes: 0 = other, 1 = air, 2.. = most frequent non-air predictions.
        int[] clsOf = new int[n + 1];
        for (int id = 0; id < n; id++) clsOf[id] = air[id] ? 1 : 0;
        int[] classSyms = new int[0];
        if (opt.flagContext == Options.FlagContext.RICH) {
            HashMap<Integer, Long> byPred = new HashMap<>();
            flagStats.forEach((k, v) -> byPred.merge((int) (k >>> 8), v[0], Long::sum));
            List<Map.Entry<Integer, Long>> top = new ArrayList<>(byPred.entrySet());
            top.removeIf(e -> air[e.getKey()]);
            top.sort((a, b) -> Long.compare(b.getValue(), a.getValue()));
            int k = Math.min(top.size(), opt.classCount - 2);
            classSyms = new int[k];
            for (int j = 0; j < k; j++) {
                int id = top.get(j).getKey();
                clsOf[id] = 2 + j;
                classSyms[j] = loc.applyAsInt(id);
            }
        }

        int fc = opt.flagCount();
        long[] tot = new long[fc], miss = new long[fc];
        flagStats.forEach((k, v) -> {
            int pred = (int) (k >>> 8);
            int idx = opt.flagIndex((int) (k >>> 4) & 7, clsOf[pred], (int) (k >>> 2) & 3, (int) (k & 3));
            tot[idx] += v[0];
            miss[idx] += v[1];
        });
        int[] flagP = new int[fc], flagC = new int[fc];
        binaryPrior(tot, miss, flagP, flagC);
        int cc = opt.candidates ? ShulkerCodec.CAND_CONTEXTS : 0;
        int[] candP = new int[cc], candC = new int[cc];
        if (cc > 0) binaryPrior(candTotal, candMiss, candP, candC);

        List<Integer> l1c = new ArrayList<>();
        List<CodecPrior.Table> l1t = new ArrayList<>();
        for (Map.Entry<Integer, HashMap<Integer, long[]>> e : l1Counts.entrySet()) {
            l1c.add(e.getKey() == n ? -1 : loc.applyAsInt(e.getKey()));
            l1t.add(table(e.getValue(), totalCap, MAX_CTX_SYMBOLS, false, loc));
        }
        List<int[]> l2k = new ArrayList<>();
        List<CodecPrior.Table> l2t = new ArrayList<>();
        for (Map.Entry<Long, HashMap<Integer, long[]>> e : l2Counts.entrySet()) {
            long obs = 0;
            for (long[] c : e.getValue().values()) obs += c[0];
            if (obs < MIN_L2_OBSERVATIONS) continue;
            int b = (int) (e.getKey() >>> 32);
            int pred = (int) (long) e.getKey();
            l2k.add(new int[] {b == n ? -1 : loc.applyAsInt(b), pred < 0 ? -1 : loc.applyAsInt(pred)});
            l2t.add(table(e.getValue(), totalCap, MAX_CTX_SYMBOLS, false, loc));
        }
        HashMap<Integer, long[]> o0 = new HashMap<>();
        for (int s = 0; s < n; s++) if (o0Counts[s] > 0) o0.put(s, new long[] {o0Counts[s]});
        CodecPrior.Table o0t = table(o0, totalCap, MAX_O0_SYMBOLS, true, loc);

        int[] l1cA = l1c.stream().mapToInt(Integer::intValue).toArray();
        int[] l2b = new int[l2k.size()], l2p = new int[l2k.size()];
        for (int i = 0; i < l2b.length; i++) {
            l2b[i] = l2k.get(i)[0];
            l2p[i] = l2k.get(i)[1];
        }
        return new CodecPrior(opt, states.toArray(new String[0]), flagP, flagC, candP, candC, classSyms,
                l1cA, l1t.toArray(new CodecPrior.Table[0]), l2b, l2p, l2t.toArray(new CodecPrior.Table[0]), o0t);
    }

    /** P(bit 0) per context from {total, ones} counts, clamped, with the observation count capped. */
    private static void binaryPrior(long[] tot, long[] ones, int[] p, int[] c) {
        for (int i = 0; i < p.length; i++) {
            double p0 = (tot[i] - ones[i] + 0.5) / (tot[i] + 1.0);
            long v = Math.round(p0 * RangeEncoder.PMAX);
            p[i] = (int) Math.max(FLAG_CLAMP, Math.min(RangeEncoder.PMAX - FLAG_CLAMP, v));
            c[i] = (int) Math.min(tot[i], FLAG_COUNT_CAP);
        }
    }

    /**
     * Keeps the {@code maxSymbols} most frequent symbols, scales to the cap, and returns local
     * IDs ordered by descending frequency (or ascending local ID if {@code bySymbol}; the
     * order-0 table is re-sorted by palette ID at prepare time anyway).
     */
    private static CodecPrior.Table table(Map<Integer, long[]> counts, int cap, int maxSymbols, boolean bySymbol,
                                          java.util.function.IntUnaryOperator loc) {
        List<long[]> e = new ArrayList<>();
        counts.forEach((s, c) -> e.add(new long[] {s, c[0]}));
        e.sort((a, b) -> a[1] != b[1] ? Long.compare(b[1], a[1]) : Long.compare(a[0], b[0]));
        int k = Math.min(e.size(), maxSymbols);
        double total = FreqModel.ESC_INC * (double) k;
        for (int i = 0; i < k; i++) total += FreqModel.INC * (double) e.get(i)[1];
        double f = Math.min(1.0, cap / total);
        int[] s = new int[k], fr = new int[k];
        for (int i = 0; i < k; i++) {
            s[i] = loc.applyAsInt((int) e.get(i)[0]);
            fr[i] = (int) Math.max(1, Math.round(FreqModel.INC * e.get(i)[1] * f));
        }
        int esc = (int) Math.max(1, Math.round(FreqModel.ESC_INC * k * f));
        return new CodecPrior.Table(s, fr, esc);
    }
}
