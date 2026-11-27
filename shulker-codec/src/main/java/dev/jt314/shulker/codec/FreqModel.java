package dev.jt314.shulker.codec;

import java.util.Arrays;

/**
 * Small adaptive frequency model with an escape symbol, used for the per-context
 * (below-block) stage-2 models. Symbols are stored in a short list kept roughly
 * frequency-sorted (one adjacent swap per update) so the linear scans stay short.
 *
 * <p>Counts increment by {@link #INC}; a novel symbol also adds {@link #ESC_INC} to the
 * escape count (PPM method C). All counts are halved once the total exceeds {@link #LIMIT}.
 */
final class FreqModel {
    static final int INC = 32;
    static final int ESC_INC = 32;
    static final int LIMIT = 1 << 16;

    int[] syms = new int[4];
    int[] freqs = new int[4];
    int n;
    int esc;
    int total;
    /** Chunk epoch in which this model was last reset (managed by ShulkerCodec). */
    int epoch;

    void clear() {
        n = 0;
        esc = 0;
        total = 0;
    }

    void load(int[] s, int[] f, int e) {
        if (syms.length < s.length) {
            syms = new int[s.length];
            freqs = new int[s.length];
        }
        System.arraycopy(s, 0, syms, 0, s.length);
        System.arraycopy(f, 0, freqs, 0, f.length);
        n = s.length;
        esc = e;
        int t = e;
        for (int x : f) t += x;
        total = t;
    }

    int find(int s) {
        for (int i = 0; i < n; i++) if (syms[i] == s) return i;
        return -1;
    }

    /** Records an occurrence of {@code s}, adding it if novel. */
    void update(int s) {
        int i = find(s);
        if (i >= 0) bumpAt(i);
        else add(s);
    }

    void add(int s) {
        if (n == syms.length) {
            syms = Arrays.copyOf(syms, n * 2);
            freqs = Arrays.copyOf(freqs, n * 2);
        }
        syms[n] = s;
        freqs[n] = INC;
        n++;
        esc += ESC_INC;
        total += INC + ESC_INC;
        if (total > LIMIT) rescale();
    }

    void bumpAt(int i) {
        freqs[i] += INC;
        total += INC;
        if (i > 0 && freqs[i] > freqs[i - 1]) {
            int s = syms[i]; syms[i] = syms[i - 1]; syms[i - 1] = s;
            int f = freqs[i]; freqs[i] = freqs[i - 1]; freqs[i - 1] = f;
        }
        if (total > LIMIT) rescale();
    }

    private void rescale() {
        int t = 0;
        for (int i = 0; i < n; i++) {
            int f = (freqs[i] + 1) >>> 1;
            freqs[i] = f;
            t += f;
        }
        esc = (esc + 1) >>> 1;
        total = t + esc;
    }

    /**
     * Codes {@code s} if present and not excluded, returning its index; otherwise codes an
     * escape and returns -1. Symbols with {@code ex[sym] == stamp} are excluded. Does not
     * update the model.
     */
    int encode(RangeEncoder rc, int s, int[] ex, int stamp) {
        int tot = 0, idx = -1, symCum = 0;
        for (int i = 0; i < n; i++) {
            int sy = syms[i];
            if (ex[sy] == stamp) continue;
            if (sy == s) {
                idx = i;
                symCum = tot;
            }
            tot += freqs[i];
        }
        if (idx >= 0) {
            rc.encodeFreq(symCum, freqs[idx], tot + esc);
            return idx;
        }
        if (tot > 0) rc.encodeFreq(tot, esc, tot + esc);
        return -1;
    }

    /** Returns the decoded symbol's index, or -1 for an escape. Does not update the model. */
    int decode(RangeDecoder rd, int[] ex, int stamp) {
        int tot = 0;
        for (int i = 0; i < n; i++) {
            if (ex[syms[i]] != stamp) tot += freqs[i];
        }
        if (tot == 0) return -1;
        int v = rd.getFreq(tot + esc);
        if (v >= tot) {
            rd.consume(tot, esc);
            return -1;
        }
        int cum = 0;
        for (int i = 0; ; i++) {
            if (ex[syms[i]] == stamp) continue;
            int f = freqs[i];
            if (v < cum + f) {
                rd.consume(cum, f);
                return i;
            }
            cum += f;
        }
    }

    /** Marks all symbols of this model as excluded under {@code stamp}. */
    void exclude(int[] ex, int stamp) {
        for (int i = 0; i < n; i++) ex[syms[i]] = stamp;
    }
}
