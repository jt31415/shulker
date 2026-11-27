package dev.jt314.shulker.codec;

import java.util.Arrays;
import java.util.HashMap;

/**
 * Context-modeled lossless compressor for one chunk column of block IDs.
 *
 * <p>Blocks are palette IDs in {@code [0, palette.size())}, laid out Y-major, index
 * {@code (y * 16 + z) * 16 + x}; height is {@code blocks.length / 256}. Every payload decodes
 * on its own (given the palette, prior and height; a delta payload also needs the previous
 * version it was made against). Nothing about height or palette is stored in the output.
 *
 * <p>Per block, in traversal order (y, z, x ascending):
 * <ol>
 *   <li>Predict from the already-coded neighbors below/west/north (out of chunk = BOUNDARY)
 *       and code a hit/miss flag with an adaptive binary model (see {@link Options.FlagContext}).</li>
 *   <li>On a miss, code the symbol with frequency models of decreasing specificity
 *       ((below, prediction) then below, see {@link Options.Stage2}), each excluding the symbols
 *       already ruled out; then a per-chunk order-0 model; then a uniform index over states
 *       not yet known.</li>
 * </ol>
 *
 * <p>Instances hold mutable scratch state and are not thread-safe; use one per thread. The
 * {@link PreparedPrior} can be shared.
 */
public final class ShulkerCodec {
    public static final int LAYER = 256;
    /** Chunks with more distinct states than this use the linear-time fallback coder. */
    static final int MAX_MODELED_DISTINCT = 1024;
    /** P(0) for rare-branch header bits (normal mode, delta chosen), out of 65536. */
    private static final int HEADER_P = 65535;
    /** P(delta) for the delta/full choice bit: 0.006 bits for delta, 8 bits for full. */
    private static final int DELTA_P = 65536 - 256;
    private static final int DELTA_FLAGS = 3 * 2;
    private static final int DELTA_PRED_FLAGS = 5 * 2;
    private static final int L2_RESET_SIZE = 1 << 16;

    /** Candidate neighbors, all already coded in y-z-x order: w, n, b, ne, nw, be, bs, bb, ww, nn, bse, bw, bn, bnw. */
    static final int NB = 14;
    static final int[] NB_DX = {-1, 0, 0, 1, -1, 1, 0, 0, -2, 0, 1, -1, 0, -1};
    static final int[] NB_DY = {0, 0, -1, 0, 0, -1, -1, -2, 0, 0, -1, -1, -1, -1};
    static final int[] NB_DZ = {0, -1, 0, -1, -1, 0, 1, 0, 0, -2, 1, 0, -1, -1};
    private static final int[] NB_OFF = new int[NB];
    static {
        for (int o = 0; o < NB; o++) NB_OFF[o] = NB_DX[o] + 16 * NB_DZ[o] + LAYER * NB_DY[o];
    }
    /** At most this many candidates are tried per miss. */
    static final int MAX_CAND = 4;
    static final int CAND_CONTEXTS = 3 * 4 * NB;

    private final Palette palette;
    private final Options opt;
    private final PreparedPrior prior;
    private final int n;
    private final int boundary;
    private final boolean[] air;
    private final int[] cls;
    private final byte[] rate;
    private final boolean rich;

    private final int[] flagP;
    private final int[] flagC;
    private final FreqModel[] l1;
    private final HashMap<Long, FreqModel> l2 = new HashMap<>();
    private int epoch;
    private final Order0Model order0;
    private final int[] ex;
    private int stamp;
    private byte[] mark = new byte[0];

    private final int[] candP = new int[CAND_CONTEXTS];
    private final int[] candC = new int[CAND_CONTEXTS];
    private final int[] candVal = new int[NB];
    private final int[] candSup = new int[NB];
    private final int[] candSrc = new int[NB];

    private final int[] dP = new int[DELTA_FLAGS];
    private final int[] dC = new int[DELTA_FLAGS];
    private final int[] dpP = new int[DELTA_PRED_FLAGS];
    private final int[] dpC = new int[DELTA_PRED_FLAGS];

    private final RangeEncoder enc = new RangeEncoder(1 << 14);

    /**
     * Benchmark-only cost breakdown in bits, accumulated over all encodes when
     * {@code -Dshulker.stats=true}: hit flags, miss flags, then stage-2 symbols coded at the
     * pair, below, order-0 and raw levels, then by a neighbor candidate (all candidate flags of
     * that miss included); plus event counts.
     */
    public final double[] statBits = new double[7];
    public final long[] statCount = new long[7];
    private final RangeDecoder dec = new RangeDecoder();

    /** A codec without a prior: every chunk starts from empty models. */
    public ShulkerCodec(Palette palette, Options options) {
        this(palette, options, null);
    }

    /** A codec primed with {@code prior}; palette and options come from it. */
    public ShulkerCodec(PreparedPrior prior) {
        this(prior.palette, prior.options, prior);
    }

    private ShulkerCodec(Palette palette, Options options, PreparedPrior prior) {
        this.palette = palette;
        this.opt = options;
        this.prior = prior;
        this.n = palette.size();
        this.boundary = n;
        this.air = Arrays.copyOf(palette.airTable(), n + 1);
        this.rich = options.flagContext == Options.FlagContext.RICH;
        if (prior != null) {
            this.cls = prior.cls;
        } else {
            this.cls = new int[n + 1];
            for (int i = 0; i < n; i++) cls[i] = air[i] ? 1 : 0;
        }
        this.rate = options.rateTable();
        this.flagP = new int[options.flagCount()];
        this.flagC = new int[options.flagCount()];
        this.l1 = new FreqModel[n + 1];
        this.order0 = new Order0Model(n);
        this.ex = new int[n + 1];
    }

    public Palette palette() {
        return palette;
    }

    public Options options() {
        return opt;
    }

    // ---- shared context functions (also used by PriorTrainer) ----

    /** Predicted symbol, or -1 if all usable neighbors are BOUNDARY. Ties go to below. */
    static int predict(Options.Predictor p, int b, int w, int no, int boundary) {
        if (p == Options.Predictor.BELOW) return b == boundary ? -1 : b;
        if (b != boundary && (b == w || b == no)) return b;
        if (w != boundary && w == no) return w;
        if (b != boundary) return b;
        if (w != boundary) return w;
        if (no != boundary) return no;
        return -1;
    }

    static int pattern(Options.Predictor p, int b, int w, int no) {
        if (p == Options.Predictor.BELOW) return 0;
        return b == w ? (b == no ? 0 : 1) : b == no ? 2 : w == no ? 3 : 4;
    }

    /** Misses among the coded neighbors below/west/north, capped at 2. */
    static int missCount(byte[] missed, int i) {
        int mc = 0;
        if (i >= LAYER) mc += missed[i - LAYER];
        if ((i & 15) != 0) mc += missed[i - 1];
        if ((i & 0xF0) != 0) mc += missed[i - 16];
        return Math.min(mc, 2);
    }

    /**
     * Disagreement of the extended neighborhood with the prediction: how many of the 11
     * candidate neighbors other than below/west/north (inside the chunk) differ from it,
     * bucketed 0 / 1 / 2-3 / 4+ as 3 / 2 / 1 / 0.
     */
    static int lowerAgree(int[] blk, int i, int pred) {
        int x = i & 15, z = (i >>> 4) & 15, y = i >>> 8;
        if (x >= 2 && x <= 14 && z >= 2 && z <= 14 && y >= 2) {
            // Interior: every neighbor exists. Offsets match NB_OFF[3..13].
            int d = (blk[i - 15] != pred ? 1 : 0) + (blk[i - 17] != pred ? 1 : 0) + (blk[i - 255] != pred ? 1 : 0)
                    + (blk[i - 240] != pred ? 1 : 0) + (blk[i - 512] != pred ? 1 : 0);
            if (d < 4) {
                d += (blk[i - 2] != pred ? 1 : 0) + (blk[i - 32] != pred ? 1 : 0) + (blk[i - 239] != pred ? 1 : 0)
                        + (blk[i - 257] != pred ? 1 : 0) + (blk[i - 272] != pred ? 1 : 0) + (blk[i - 273] != pred ? 1 : 0);
            }
            return d == 0 ? 3 : d == 1 ? 2 : d <= 3 ? 1 : 0;
        }
        int d = 0;
        for (int o = 3; o < NB; o++) {
            int nx = x + NB_DX[o], nz = z + NB_DZ[o];
            if (nx < 0 || nx > 15 || nz < 0 || nz > 15 || y + NB_DY[o] < 0) continue;
            if (blk[i + NB_OFF[o]] != pred) d++;
        }
        return d == 0 ? 3 : d == 1 ? 2 : d <= 3 ? 1 : 0;
    }

    /**
     * Collects the distinct values among the {@link #NB} candidate neighbors of position
     * {@code i}, skipping excluded ones ({@code ex[v] == stamp}), ordered by how many neighbors
     * hold the value (descending), then by neighbor order. Returns the count.
     */
    static int gather(int[] blk, int i, int[] ex, int stamp, int[] val, int[] sup, int[] src) {
        int x = i & 15, z = (i >>> 4) & 15, y = i >>> 8;
        int k = 0;
        for (int o = 0; o < NB; o++) {
            int nx = x + NB_DX[o], nz = z + NB_DZ[o];
            if (nx < 0 || nx > 15 || nz < 0 || nz > 15 || y + NB_DY[o] < 0) continue;
            int v = blk[i + NB_OFF[o]];
            int j = 0;
            while (j < k && val[j] != v) j++;
            if (j < k) {
                sup[j]++;
                continue;
            }
            if (ex[v] == stamp) continue;
            val[k] = v;
            sup[k] = 1;
            src[k] = o;
            k++;
        }
        for (int a = 1; a < k; a++) {
            int v = val[a], su = sup[a], sr = src[a];
            int j = a - 1;
            while (j >= 0 && sup[j] < su) {
                val[j + 1] = val[j];
                sup[j + 1] = sup[j];
                src[j + 1] = src[j];
                j--;
            }
            val[j + 1] = v;
            sup[j + 1] = su;
            src[j + 1] = sr;
        }
        return k;
    }

    static int candContext(int rank, int support, int source) {
        int sb = support <= 1 ? 0 : support == 2 ? 1 : support <= 4 ? 2 : 3;
        return (Math.min(rank, 2) * 4 + sb) * NB + source;
    }

    static long l2Key(int b, int pred) {
        return ((long) b << 32) | (pred & 0xFFFFFFFFL);
    }

    // ---- per-chunk model state ----

    private void beginChunk(int len) {
        if (++epoch == Integer.MAX_VALUE) {
            for (FreqModel m : l1) if (m != null) m.epoch = 0;
            l2.clear();
            epoch = 1;
        }
        if (l2.size() > L2_RESET_SIZE) l2.clear();
        if (prior != null) {
            System.arraycopy(prior.flagP, 0, flagP, 0, flagP.length);
            for (int i = 0; i < flagC.length; i++) flagC[i] = Math.min(prior.flagC[i], rate.length - 1);
            order0.load(prior.o0.syms(), prior.o0.freqs(), prior.o0.esc());
            if (prior.candP.length == CAND_CONTEXTS) {
                System.arraycopy(prior.candP, 0, candP, 0, CAND_CONTEXTS);
                for (int i = 0; i < CAND_CONTEXTS; i++) candC[i] = Math.min(prior.candC[i], rate.length - 1);
            } else {
                Arrays.fill(candP, RangeEncoder.PHALF);
                Arrays.fill(candC, 0);
            }
        } else {
            Arrays.fill(flagP, RangeEncoder.PHALF);
            Arrays.fill(flagC, 0);
            Arrays.fill(candP, RangeEncoder.PHALF);
            Arrays.fill(candC, 0);
            order0.clear();
        }
        if (mark.length < len) mark = new byte[len];
    }

    private FreqModel l1Model(int c) {
        FreqModel m = l1[c];
        if (m == null) l1[c] = m = new FreqModel();
        if (m.epoch != epoch) {
            m.epoch = epoch;
            if (prior != null && prior.l1Syms[c] != null) m.load(prior.l1Syms[c], prior.l1Freqs[c], prior.l1Esc[c]);
            else m.clear();
        }
        return m;
    }

    private FreqModel l2Model(int b, int pred) {
        long key = l2Key(b, pred);
        FreqModel m = l2.get(key);
        if (m == null) l2.put(key, m = new FreqModel());
        if (m.epoch != epoch) {
            m.epoch = epoch;
            CodecPrior.Table t = prior == null ? null : prior.l2.get(key);
            if (t != null) m.load(t.syms(), t.freqs(), t.esc());
            else m.clear();
        }
        return m;
    }

    private void nextStamp() {
        if (++stamp == Integer.MAX_VALUE) {
            Arrays.fill(ex, 0);
            stamp = 1;
        }
    }

    /** Validates IDs and returns the number of distinct states. */
    private int distinct(int[] blocks) {
        if ((blocks.length & (LAYER - 1)) != 0) throw new IllegalArgumentException("length must be a multiple of 256");
        nextStamp();
        int d = 0;
        for (int s : blocks) {
            if (s < 0 || s >= n) throw new IllegalArgumentException("block id out of range: " + s);
            if (ex[s] != stamp) {
                ex[s] = stamp;
                d++;
            }
        }
        return d;
    }

    // ---- stage 2 (shared by full and delta coding) ----

    /**
     * Codes miss symbol {@code s} at position {@code i} of {@code blk}; symbols ruled out for
     * this miss are already stamped. Candidates first, then the frequency tables, which are
     * only used and updated when no candidate matched.
     */
    private void stage2Encode(int[] blk, int i, int s, int b, int pred) {
        double c0 = RangeEncoder.STATS ? enc.cost : 0;
        if (opt.candidates) {
            int k = Math.min(MAX_CAND, gather(blk, i, ex, stamp, candVal, candSup, candSrc));
            for (int r = 0; r < k; r++) {
                int ctx = candContext(r, candSup[r], candSrc[r]);
                if (candVal[r] == s) {
                    enc.encodeBit(candP, candC, ctx, 0, rate);
                    if (RangeEncoder.STATS) {
                        statBits[6] += enc.cost - c0;
                        statCount[6]++;
                    }
                    return;
                }
                enc.encodeBit(candP, candC, ctx, 1, rate);
                ex[candVal[r]] = stamp;
            }
        }
        int level = 2;
        FreqModel m2 = null;
        boolean done = false;
        if (opt.stage2 == Options.Stage2.BELOW_AND_PREDICTION) {
            m2 = l2Model(b, pred);
            if (m2.encode(enc, s, ex, stamp) >= 0) done = true;
            else m2.exclude(ex, stamp);
        }
        FreqModel m1 = l1Model(b);
        if (!done) {
            level = 3;
            if (m1.encode(enc, s, ex, stamp) < 0) {
                level = 4;
                m1.exclude(ex, stamp);
                if (!order0.encode(enc, s, ex, stamp)) {
                    level = 5;
                    enc.encodeUniform(order0.rankUnknown(s), n - order0.n);
                }
            }
        }
        if (RangeEncoder.STATS) {
            statBits[level] += enc.cost - c0;
            statCount[level]++;
        }
        if (m2 != null) m2.update(s);
        m1.update(s);
        order0.update(s);
    }

    private int stage2Decode(int[] blk, int i, int b, int pred) {
        if (opt.candidates) {
            int k = Math.min(MAX_CAND, gather(blk, i, ex, stamp, candVal, candSup, candSrc));
            for (int r = 0; r < k; r++) {
                if (dec.decodeBit(candP, candC, candContext(r, candSup[r], candSrc[r]), rate) == 0) return candVal[r];
                ex[candVal[r]] = stamp;
            }
        }
        FreqModel m2 = null;
        int s = -1;
        if (opt.stage2 == Options.Stage2.BELOW_AND_PREDICTION) {
            m2 = l2Model(b, pred);
            int k = m2.decode(dec, ex, stamp);
            if (k >= 0) s = m2.syms[k];
            else m2.exclude(ex, stamp);
        }
        FreqModel m1 = l1Model(b);
        if (s < 0) {
            int k = m1.decode(dec, ex, stamp);
            if (k >= 0) {
                s = m1.syms[k];
            } else {
                m1.exclude(ex, stamp);
                s = order0.decode(dec, ex, stamp);
                if (s < 0) s = order0.unrankUnknown(dec.decodeUniform(n - order0.n));
            }
        }
        if (m2 != null) m2.update(s);
        m1.update(s);
        order0.update(s);
        return s;
    }

    // ---- full chunk ----

    public byte[] encode(int[] blocks) {
        int d = distinct(blocks);
        enc.reset();
        writeFull(blocks, d);
        return enc.finish();
    }

    public int[] decode(byte[] data, int height) {
        int[] out = new int[height * LAYER];
        decode(data, 0, data.length, out);
        return out;
    }

    /** Decodes into {@code out}, whose length (a multiple of 256) gives the height. */
    public void decode(byte[] data, int off, int len, int[] out) {
        dec.init(data, off, len);
        readFull(out);
    }

    private void writeFull(int[] blocks, int distinct) {
        boolean fallback = distinct > MAX_MODELED_DISTINCT;
        enc.encodeBitFixed(HEADER_P, fallback ? 1 : 0);
        beginChunk(blocks.length);
        if (fallback) {
            encodeFallback(blocks);
            return;
        }
        final int B = boundary;
        final byte[] missed = mark;
        for (int i = 0; i < blocks.length; i++) {
            int b = i >= LAYER ? blocks[i - LAYER] : B;
            int w = (i & 15) != 0 ? blocks[i - 1] : B;
            int no = (i & 0xF0) != 0 ? blocks[i - 16] : B;
            int s = blocks[i];
            int pred = predict(opt.predictor, b, w, no, B);
            if (pred >= 0) {
                int fc = rich
                        ? opt.flagIndex(pattern(opt.predictor, b, w, no), cls[pred], missCount(missed, i), lowerAgree(blocks, i, pred))
                        : opt.flagIndex(pattern(opt.predictor, b, w, no), cls[pred], 0, 0);
                double c0 = RangeEncoder.STATS ? enc.cost : 0;
                if (s == pred) {
                    enc.encodeBit(flagP, flagC, fc, 0, rate);
                    if (RangeEncoder.STATS) {
                        statBits[0] += enc.cost - c0;
                        statCount[0]++;
                    }
                    missed[i] = 0;
                    continue;
                }
                enc.encodeBit(flagP, flagC, fc, 1, rate);
                if (RangeEncoder.STATS) {
                    statBits[1] += enc.cost - c0;
                    statCount[1]++;
                }
            }
            missed[i] = 1;
            nextStamp();
            if (pred >= 0) ex[pred] = stamp;
            stage2Encode(blocks, i, s, b, pred);
        }
    }

    private void readFull(int[] out) {
        boolean fallback = dec.decodeBitFixed(HEADER_P) == 1;
        beginChunk(out.length);
        if (fallback) {
            decodeFallback(out);
            return;
        }
        final int B = boundary;
        final byte[] missed = mark;
        for (int i = 0; i < out.length; i++) {
            int b = i >= LAYER ? out[i - LAYER] : B;
            int w = (i & 15) != 0 ? out[i - 1] : B;
            int no = (i & 0xF0) != 0 ? out[i - 16] : B;
            int pred = predict(opt.predictor, b, w, no, B);
            if (pred >= 0) {
                int fc = rich
                        ? opt.flagIndex(pattern(opt.predictor, b, w, no), cls[pred], missCount(missed, i), lowerAgree(out, i, pred))
                        : opt.flagIndex(pattern(opt.predictor, b, w, no), cls[pred], 0, 0);
                if (dec.decodeBit(flagP, flagC, fc, rate) == 0) {
                    out[i] = pred;
                    missed[i] = 0;
                    continue;
                }
            }
            missed[i] = 1;
            nextStamp();
            if (pred >= 0) ex[pred] = stamp;
            out[i] = stage2Decode(out, i, b, pred);
        }
    }

    /**
     * Linear-time path for pathological chunks with too many distinct states for the
     * linear-scan frequency models: basic flag contexts, and a miss is a uniform index over
     * the palette minus the prediction.
     */
    private void encodeFallback(int[] blocks) {
        Arrays.fill(dpP, RangeEncoder.PHALF);
        Arrays.fill(dpC, 0);
        final int B = boundary;
        for (int i = 0; i < blocks.length; i++) {
            int b = i >= LAYER ? blocks[i - LAYER] : B;
            int w = (i & 15) != 0 ? blocks[i - 1] : B;
            int no = (i & 0xF0) != 0 ? blocks[i - 16] : B;
            int s = blocks[i];
            int pred = predict(opt.predictor, b, w, no, B);
            if (pred >= 0) {
                int fc = pattern(opt.predictor, b, w, no) * 2 + (air[pred] ? 1 : 0);
                if (s == pred) {
                    enc.encodeBit(dpP, dpC, fc, 0, rate);
                    continue;
                }
                enc.encodeBit(dpP, dpC, fc, 1, rate);
                enc.encodeUniform(s > pred ? s - 1 : s, n - 1);
            } else {
                enc.encodeUniform(s, n);
            }
        }
    }

    private void decodeFallback(int[] out) {
        Arrays.fill(dpP, RangeEncoder.PHALF);
        Arrays.fill(dpC, 0);
        final int B = boundary;
        for (int i = 0; i < out.length; i++) {
            int b = i >= LAYER ? out[i - LAYER] : B;
            int w = (i & 15) != 0 ? out[i - 1] : B;
            int no = (i & 0xF0) != 0 ? out[i - 16] : B;
            int pred = predict(opt.predictor, b, w, no, B);
            if (pred >= 0) {
                int fc = pattern(opt.predictor, b, w, no) * 2 + (air[pred] ? 1 : 0);
                if (dec.decodeBit(dpP, dpC, fc, rate) == 0) {
                    out[i] = pred;
                } else {
                    int s = dec.decodeUniform(n - 1);
                    out[i] = s >= pred ? s + 1 : s;
                }
            } else {
                out[i] = dec.decodeUniform(n);
            }
        }
    }

    // ---- delta against a previous version of the same chunk ----

    /**
     * Encodes {@code cur} given that the receiver holds {@code prev} (same height). Codes a
     * per-block changed/unchanged flag, then changed blocks like misses (the old value is
     * excluded). Falls back to a full encoding when that is smaller, so the payload is never
     * much larger than {@link #encode}. Decode with {@link #decodeDelta}.
     */
    public byte[] encodeDelta(int[] prev, int[] cur) {
        if (prev.length != cur.length) throw new IllegalArgumentException("height mismatch");
        int dPrev = distinct(prev);
        int dCur = distinct(cur);
        enc.reset();
        enc.encodeBitFixed(DELTA_P, 1);
        writeFull(cur, dCur);
        byte[] full = enc.finish();
        if (dCur > MAX_MODELED_DISTINCT || dPrev > MAX_MODELED_DISTINCT) return full;
        enc.reset();
        enc.encodeBitFixed(DELTA_P, 0);
        writeDelta(prev, cur);
        byte[] delta = enc.finish();
        return delta.length <= full.length ? delta : full;
    }

    public int[] decodeDelta(int[] prev, byte[] data) {
        int[] out = new int[prev.length];
        dec.init(data, 0, data.length);
        if (dec.decodeBitFixed(DELTA_P) == 1) readFull(out);
        else readDelta(prev, out);
        return out;
    }

    private void beginDelta(int len) {
        beginChunk(len);
        Arrays.fill(dP, RangeEncoder.PHALF);
        Arrays.fill(dC, 0);
        Arrays.fill(dpP, RangeEncoder.PHALF);
        Arrays.fill(dpC, 0);
    }

    private void writeDelta(int[] prev, int[] cur) {
        beginDelta(cur.length);
        final int B = boundary;
        final byte[] changed = mark;
        for (int i = 0; i < cur.length; i++) {
            int old = prev[i];
            int s = cur[i];
            int dc = missCount(changed, i) * 2 + (air[old] ? 1 : 0);
            if (s == old) {
                enc.encodeBit(dP, dC, dc, 0, rate);
                changed[i] = 0;
                continue;
            }
            enc.encodeBit(dP, dC, dc, 1, rate);
            changed[i] = 1;
            int b = i >= LAYER ? cur[i - LAYER] : B;
            int w = (i & 15) != 0 ? cur[i - 1] : B;
            int no = (i & 0xF0) != 0 ? cur[i - 16] : B;
            nextStamp();
            ex[old] = stamp;
            int pred = predict(opt.predictor, b, w, no, B);
            if (pred == old) pred = -1;
            if (pred >= 0) {
                int fc = pattern(opt.predictor, b, w, no) * 2 + (air[pred] ? 1 : 0);
                if (s == pred) {
                    enc.encodeBit(dpP, dpC, fc, 0, rate);
                    continue;
                }
                enc.encodeBit(dpP, dpC, fc, 1, rate);
                ex[pred] = stamp;
            }
            stage2Encode(cur, i, s, b, pred);
        }
    }

    private void readDelta(int[] prev, int[] out) {
        beginDelta(out.length);
        final int B = boundary;
        final byte[] changed = mark;
        for (int i = 0; i < out.length; i++) {
            int old = prev[i];
            int dc = missCount(changed, i) * 2 + (air[old] ? 1 : 0);
            if (dec.decodeBit(dP, dC, dc, rate) == 0) {
                out[i] = old;
                changed[i] = 0;
                continue;
            }
            changed[i] = 1;
            int b = i >= LAYER ? out[i - LAYER] : B;
            int w = (i & 15) != 0 ? out[i - 1] : B;
            int no = (i & 0xF0) != 0 ? out[i - 16] : B;
            nextStamp();
            ex[old] = stamp;
            int pred = predict(opt.predictor, b, w, no, B);
            if (pred == old) pred = -1;
            if (pred >= 0) {
                int fc = pattern(opt.predictor, b, w, no) * 2 + (air[pred] ? 1 : 0);
                if (dec.decodeBit(dpP, dpC, fc, rate) == 0) {
                    out[i] = pred;
                    continue;
                }
                ex[pred] = stamp;
            }
            out[i] = stage2Decode(out, i, b, pred);
        }
    }
}
