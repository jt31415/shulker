package dev.jt314.shulker.codec;

import java.util.Arrays;

/**
 * Per-chunk global order-0 model over the palette. Frequencies are stored densely by
 * symbol; the set of present symbols is kept as an ascending list, which doubles as the
 * "known" set that the raw-index escape excludes.
 *
 * <p>It is updated on every stage-2 symbol (miss), whichever level ended up coding it.
 */
final class Order0Model {
    private final int[] freq;
    int[] present = new int[64];
    int n;
    private int esc;
    private int total;

    Order0Model(int paletteSize) {
        freq = new int[paletteSize];
    }

    void clear() {
        for (int i = 0; i < n; i++) freq[present[i]] = 0;
        n = 0;
        esc = 0;
        total = 0;
    }

    /** Loads a prior; {@code s} must be ascending. */
    void load(int[] s, int[] f, int e) {
        clear();
        if (present.length < s.length) present = new int[Math.max(s.length, present.length * 2)];
        System.arraycopy(s, 0, present, 0, s.length);
        n = s.length;
        int t = e;
        for (int i = 0; i < s.length; i++) {
            freq[s[i]] = f[i];
            t += f[i];
        }
        esc = e;
        total = t;
    }

    boolean contains(int s) {
        return freq[s] != 0;
    }

    /** Records an occurrence of {@code s}, adding it if novel. */
    void update(int s) {
        if (freq[s] == 0) {
            int pos = Arrays.binarySearch(present, 0, n, s);
            int ins = -pos - 1;
            if (n == present.length) present = Arrays.copyOf(present, n * 2);
            System.arraycopy(present, ins, present, ins + 1, n - ins);
            present[ins] = s;
            n++;
            esc += FreqModel.ESC_INC;
            total += FreqModel.ESC_INC;
        }
        freq[s] += FreqModel.INC;
        total += FreqModel.INC;
        if (total > FreqModel.LIMIT) {
            int t = 0;
            for (int i = 0; i < n; i++) {
                int sy = present[i];
                int f = (freq[sy] + 1) >>> 1;
                freq[sy] = f;
                t += f;
            }
            esc = (esc + 1) >>> 1;
            total = t + esc;
        }
    }

    /** Like {@link FreqModel#encode} but does not update; caller calls {@link #update}. */
    boolean encode(RangeEncoder rc, int s, int[] ex, int stamp) {
        int tot = 0, symCum = -1;
        for (int i = 0; i < n; i++) {
            int sy = present[i];
            if (ex[sy] == stamp) continue;
            if (sy == s) symCum = tot;
            tot += freq[sy];
        }
        if (symCum >= 0) {
            rc.encodeFreq(symCum, freq[s], tot + esc);
            return true;
        }
        if (tot > 0) rc.encodeFreq(tot, esc, tot + esc);
        return false;
    }

    int decode(RangeDecoder rd, int[] ex, int stamp) {
        int tot = 0;
        for (int i = 0; i < n; i++) {
            int sy = present[i];
            if (ex[sy] != stamp) tot += freq[sy];
        }
        if (tot == 0) return -1;
        int v = rd.getFreq(tot + esc);
        if (v >= tot) {
            rd.consume(tot, esc);
            return -1;
        }
        int cum = 0;
        for (int i = 0; ; i++) {
            int sy = present[i];
            if (ex[sy] == stamp) continue;
            int f = freq[sy];
            if (v < cum + f) {
                rd.consume(cum, f);
                return sy;
            }
            cum += f;
        }
    }

    /** Rank of an unknown symbol among all symbols not present. */
    int rankUnknown(int s) {
        int pos = Arrays.binarySearch(present, 0, n, s);
        return s - (-pos - 1);
    }

    /** Inverse of {@link #rankUnknown}. */
    int unrankUnknown(int rank) {
        int s = rank;
        for (int i = 0; i < n; i++) {
            if (present[i] <= s) s++;
            else break;
        }
        return s;
    }
}
