package dev.jt314.shulker.codec;

import static dev.jt314.shulker.codec.RangeEncoder.PMAX;
import static dev.jt314.shulker.codec.RangeEncoder.TOP;

/** Decoder matching {@link RangeEncoder}. */
public final class RangeDecoder {
    private byte[] buf;
    private int pos;
    private int end;
    private long range;
    private long code;
    private long r;

    public void init(byte[] data, int off, int len) {
        buf = data;
        pos = off;
        end = off + len;
        range = 0xFFFFFFFFL;
        code = 0;
        for (int i = 0; i < 4; i++) code = (code << 8) | next();
    }

    private int next() {
        return pos < end ? buf[pos++] & 0xFF : 0;
    }

    public int decodeBit(int[] P, int[] C, int idx, byte[] rate) {
        int st = P[idx];
        long bound = (range >>> 16) * RangeEncoder.prob16(st);
        int c = C[idx];
        int sh = rate[c];
        if (c < rate.length - 1) C[idx] = c + 1;
        int bit;
        if (code < bound) {
            range = bound;
            P[idx] = st + ((PMAX - st) >> sh);
            bit = 0;
        } else {
            code -= bound;
            range -= bound;
            P[idx] = st - (st >> sh);
            bit = 1;
        }
        while (range < TOP) {
            range <<= 8;
            code = (code << 8) | next();
        }
        return bit;
    }

    public int decodeBitFixed(int p16) {
        long bound = (range >>> 16) * p16;
        int bit;
        if (code < bound) {
            range = bound;
            bit = 0;
        } else {
            code -= bound;
            range -= bound;
            bit = 1;
        }
        while (range < TOP) {
            range <<= 8;
            code = (code << 8) | next();
        }
        return bit;
    }

    /** Returns the cumulative-frequency target in [0, tot); must be followed by {@link #consume}. */
    public int getFreq(int tot) {
        r = range / tot;
        long v = code / r;
        return (int) Math.min(v, tot - 1);
    }

    public void consume(int cum, int freq) {
        code -= r * cum;
        range = r * freq;
        while (range < TOP) {
            range <<= 8;
            code = (code << 8) | next();
        }
    }

    public int decodeUniform(int n) {
        if (n <= 1) return 0;
        if (n <= 1 << 16) {
            int v = getFreq(n);
            consume(v, 1);
            return v;
        }
        int hiN = ((n - 1) >>> 16) + 1;
        int hi = getFreq(hiN);
        consume(hi, 1);
        int lo = getFreq(1 << 16);
        consume(lo, 1);
        return (hi << 16) | lo;
    }
}
