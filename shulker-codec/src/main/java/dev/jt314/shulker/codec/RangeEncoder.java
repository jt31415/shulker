package dev.jt314.shulker.codec;

import java.util.Arrays;

/**
 * Range encoder with LZMA-style carry propagation. Supports both adaptive binary
 * coding (31-bit adaptive state, 16-bit coding precision) and multi-symbol coding from
 * cumulative frequencies.
 *
 * <p>The always-zero leading byte of the LZMA scheme and any trailing zero bytes are
 * stripped from the output; {@link RangeDecoder} reads past-the-end bytes as zero.
 */
public final class RangeEncoder {
    static final long TOP = 1L << 24;
    /** Binary model state: probability of 0 in 31-bit fixed point. */
    static final int PMAX = 0x7FFFFFFF;
    static final int PHALF = 1 << 30;

    /** Benchmark-only cost accounting (-Dshulker.stats=true); compiled out otherwise. */
    static final boolean STATS = Boolean.getBoolean("shulker.stats");
    /** Ideal code length of everything coded so far, in bits (only with STATS). */
    double cost;

    private byte[] buf;
    private int pos;
    private long low;
    private long range;
    private int cache;
    private long cacheSize;

    public RangeEncoder(int initialCapacity) {
        buf = new byte[Math.max(16, initialCapacity)];
        reset();
    }

    public void reset() {
        cost = 0;
        pos = 0;
        low = 0;
        range = 0xFFFFFFFFL;
        cache = 0;
        cacheSize = 1;
    }

    private void put(int b) {
        if (pos == buf.length) buf = Arrays.copyOf(buf, buf.length * 2);
        buf[pos++] = (byte) b;
    }

    private void shiftLow() {
        if (low < 0xFF000000L || low > 0xFFFFFFFFL) {
            int carry = (int) (low >>> 32);
            int temp = cache;
            do {
                put(temp + carry);
                temp = 0xFF;
            } while (--cacheSize != 0);
            cache = (int) ((low >>> 24) & 0xFF);
        }
        cacheSize++;
        low = (low & 0x00FFFFFFL) << 8;
    }

    /**
     * Codes {@code bit} with an adaptive binary model. {@code P[idx]} is the probability of
     * 0 in 31-bit fixed point, coded at 16-bit precision; {@code C[idx]} counts updates and
     * selects the adaptation shift from {@code rate} (fast at first, then steady).
     */
    public void encodeBit(int[] P, int[] C, int idx, int bit, byte[] rate) {
        int st = P[idx];
        long bound = (range >>> 16) * prob16(st);
        if (STATS) {
            double p0 = prob16(st) / 65536.0;
            cost -= Math.log(bit == 0 ? p0 : 1 - p0) / Math.log(2);
        }
        int c = C[idx];
        int sh = rate[c];
        if (c < rate.length - 1) C[idx] = c + 1;
        if (bit == 0) {
            range = bound;
            P[idx] = st + ((PMAX - st) >> sh);
        } else {
            low += bound;
            range -= bound;
            P[idx] = st - (st >> sh);
        }
        while (range < TOP) {
            range <<= 8;
            shiftLow();
        }
    }

    /** Codes a bit with a fixed probability of 0 of {@code p16 / 65536}. */
    public void encodeBitFixed(int p16, int bit) {
        long bound = (range >>> 16) * p16;
        if (bit == 0) {
            range = bound;
        } else {
            low += bound;
            range -= bound;
        }
        while (range < TOP) {
            range <<= 8;
            shiftLow();
        }
    }

    static int prob16(int st) {
        int p = st >>> 15;
        return p < 1 ? 1 : p;
    }

    /** Codes the interval [cum, cum+freq) out of tot. Requires tot &lt;= 2^16. */
    public void encodeFreq(int cum, int freq, int tot) {
        if (STATS) cost -= Math.log((double) freq / tot) / Math.log(2);
        long r = range / tot;
        low += r * cum;
        range = r * freq;
        while (range < TOP) {
            range <<= 8;
            shiftLow();
        }
    }

    /** Codes {@code value} uniformly in [0, n). */
    public void encodeUniform(int value, int n) {
        if (n <= 1) return;
        if (n <= 1 << 16) {
            encodeFreq(value, 1, n);
        } else {
            encodeFreq(value >>> 16, 1, ((n - 1) >>> 16) + 1);
            encodeFreq(value & 0xFFFF, 1, 1 << 16);
        }
    }

    /** Flushes and returns the coded bytes. The encoder can be reused after {@link #reset()}. */
    public byte[] finish() {
        for (int i = 0; i < 5; i++) shiftLow();
        int end = pos;
        while (end > 1 && buf[end - 1] == 0) end--;
        // buf[0] is always 0 in this scheme; drop it.
        return Arrays.copyOfRange(buf, 1, Math.max(1, end));
    }
}
