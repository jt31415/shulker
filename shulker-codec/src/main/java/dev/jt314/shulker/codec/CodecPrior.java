package dev.jt314.shulker.codec;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.zip.Deflater;

/**
 * Portable trained model state: initial flag probabilities, prediction classes, stage-2
 * frequency tables and the order-0 table, all keyed by block-state <em>strings</em> so a
 * prior trained on one world or registry works with any other. Shipped once; call
 * {@link #prepare(Palette)} to bind it to the palette in use. Build with {@link PriorTrainer}.
 */
public final class CodecPrior {
    record Table(int[] syms, int[] freqs, int esc) {}

    static final int VERSION = 3;

    final Options options;
    /** Prior-local state table; all symbol references below index into it. */
    final String[] states;
    final int[] flagP;
    final int[] flagC;
    /** Candidate match flags (empty unless options.candidates). */
    final int[] candP;
    final int[] candC;
    /** RICH: class 2 + j is states[classSyms[j]]. */
    final int[] classSyms;
    /** Stage-2 below contexts: local id, or -1 for BOUNDARY. */
    final int[] l1Ctx;
    final Table[] l1Tab;
    /** Stage-2 (below, prediction) contexts: below as in l1Ctx, prediction local id or -1 for none. */
    final int[] l2B;
    final int[] l2Pred;
    final Table[] l2Tab;
    final Table o0;

    CodecPrior(Options options, String[] states, int[] flagP, int[] flagC, int[] candP, int[] candC, int[] classSyms,
               int[] l1Ctx, Table[] l1Tab, int[] l2B, int[] l2Pred, Table[] l2Tab, Table o0) {
        this.options = options;
        this.states = states;
        this.flagP = flagP;
        this.flagC = flagC;
        this.candP = candP;
        this.candC = candC;
        this.classSyms = classSyms;
        this.l1Ctx = l1Ctx;
        this.l1Tab = l1Tab;
        this.l2B = l2B;
        this.l2Pred = l2Pred;
        this.l2Tab = l2Tab;
        this.o0 = o0;
    }

    public Options options() {
        return options;
    }

    /** Binds this prior to a palette. The result is immutable and can be shared across threads. */
    public PreparedPrior prepare(Palette palette) {
        int n = palette.size();
        int[] map = new int[states.length];
        for (int i = 0; i < states.length; i++) map[i] = palette.id(states[i]);
        int[] cls = new int[n + 1];
        for (int id = 0; id < n; id++) cls[id] = palette.isAir(id) ? 1 : 0;
        if (options.flagContext == Options.FlagContext.RICH) {
            for (int j = 0; j < classSyms.length; j++) {
                int m = map[classSyms[j]];
                if (m >= 0) cls[m] = 2 + j;
            }
        }
        int[][] l1Syms = new int[n + 1][];
        int[][] l1Freqs = new int[n + 1][];
        int[] l1Esc = new int[n + 1];
        for (int k = 0; k < l1Ctx.length; k++) {
            int c = l1Ctx[k] < 0 ? n : map[l1Ctx[k]];
            if (c < 0) continue;
            Table t = remap(l1Tab[k], map, false);
            l1Syms[c] = t.syms;
            l1Freqs[c] = t.freqs;
            l1Esc[c] = t.esc;
        }
        HashMap<Long, Table> l2 = new HashMap<>(l2B.length * 2);
        for (int k = 0; k < l2B.length; k++) {
            int b = l2B[k] < 0 ? n : map[l2B[k]];
            int p = l2Pred[k] < 0 ? -1 : map[l2Pred[k]];
            if (b < 0 || (l2Pred[k] >= 0 && p < 0)) continue;
            l2.put(ShulkerCodec.l2Key(b, p), remap(l2Tab[k], map, false));
        }
        Table o = remap(o0, map, true);
        return new PreparedPrior(palette, options, flagP.clone(), flagC.clone(), candP.clone(), candC.clone(), cls, l1Syms, l1Freqs, l1Esc, l2, o);
    }

    private static Table remap(Table t, int[] map, boolean sortBySymbol) {
        int k = 0;
        int[] s = new int[t.syms.length];
        int[] f = new int[t.syms.length];
        for (int i = 0; i < t.syms.length; i++) {
            int m = map[t.syms[i]];
            if (m < 0) continue;
            s[k] = m;
            f[k++] = t.freqs[i];
        }
        s = Arrays.copyOf(s, k);
        f = Arrays.copyOf(f, k);
        if (sortBySymbol) {
            Integer[] order = new Integer[k];
            for (int i = 0; i < k; i++) order[i] = i;
            final int[] ss = s;
            Arrays.sort(order, (a, b) -> Integer.compare(ss[a], ss[b]));
            int[] s2 = new int[k], f2 = new int[k];
            for (int i = 0; i < k; i++) {
                s2[i] = s[order[i]];
                f2[i] = f[order[i]];
            }
            s = s2;
            f = f2;
        }
        return new Table(s, f, Math.max(1, t.esc));
    }

    public byte[] toBytes() {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write('S');
        out.write('P');
        Varint.write(out, VERSION);
        int[] o = options.toInts();
        Varint.write(out, o.length);
        for (int v : o) Varint.write(out, v);
        Varint.write(out, states.length);
        for (String s : states) {
            byte[] b = s.getBytes(StandardCharsets.UTF_8);
            Varint.write(out, b.length);
            out.write(b, 0, b.length);
        }
        Varint.write(out, flagP.length);
        for (int i = 0; i < flagP.length; i++) {
            Varint.write(out, flagP[i]);
            Varint.write(out, flagC[i]);
        }
        Varint.write(out, candP.length);
        for (int i = 0; i < candP.length; i++) {
            Varint.write(out, candP[i]);
            Varint.write(out, candC[i]);
        }
        Varint.write(out, classSyms.length);
        for (int s : classSyms) Varint.write(out, s);
        Varint.write(out, l1Ctx.length);
        for (int k = 0; k < l1Ctx.length; k++) {
            Varint.write(out, l1Ctx[k] + 1);
            writeTable(out, l1Tab[k]);
        }
        Varint.write(out, l2B.length);
        for (int k = 0; k < l2B.length; k++) {
            Varint.write(out, l2B[k] + 1);
            Varint.write(out, l2Pred[k] + 1);
            writeTable(out, l2Tab[k]);
        }
        writeTable(out, o0);
        return out.toByteArray();
    }

    private static void writeTable(ByteArrayOutputStream out, Table t) {
        Varint.write(out, t.syms.length);
        Varint.write(out, t.esc);
        for (int i = 0; i < t.syms.length; i++) {
            Varint.write(out, t.syms[i]);
            Varint.write(out, t.freqs[i]);
        }
    }

    public static CodecPrior fromBytes(byte[] data) {
        if (data.length < 3 || data[0] != 'S' || data[1] != 'P') throw new IllegalArgumentException("not a shulker prior");
        int[] pos = {2};
        int version = Varint.read(data, pos);
        if (version != VERSION) throw new IllegalArgumentException("unsupported prior version " + version);
        int[] o = new int[Varint.read(data, pos)];
        for (int i = 0; i < o.length; i++) o[i] = Varint.read(data, pos);
        Options options = Options.fromInts(o);
        String[] states = new String[Varint.read(data, pos)];
        for (int i = 0; i < states.length; i++) {
            int len = Varint.read(data, pos);
            states[i] = new String(data, pos[0], len, StandardCharsets.UTF_8);
            pos[0] += len;
        }
        int fc = Varint.read(data, pos);
        int[] fp = new int[fc], fcount = new int[fc];
        for (int i = 0; i < fc; i++) {
            fp[i] = Varint.read(data, pos);
            fcount[i] = Varint.read(data, pos);
        }
        int cc = Varint.read(data, pos);
        int[] cp = new int[cc], ccount = new int[cc];
        for (int i = 0; i < cc; i++) {
            cp[i] = Varint.read(data, pos);
            ccount[i] = Varint.read(data, pos);
        }
        int[] cls = new int[Varint.read(data, pos)];
        for (int i = 0; i < cls.length; i++) cls[i] = Varint.read(data, pos);
        int n1 = Varint.read(data, pos);
        int[] l1c = new int[n1];
        Table[] l1t = new Table[n1];
        for (int k = 0; k < n1; k++) {
            l1c[k] = Varint.read(data, pos) - 1;
            l1t[k] = readTable(data, pos);
        }
        int n2 = Varint.read(data, pos);
        int[] l2b = new int[n2], l2p = new int[n2];
        Table[] l2t = new Table[n2];
        for (int k = 0; k < n2; k++) {
            l2b[k] = Varint.read(data, pos) - 1;
            l2p[k] = Varint.read(data, pos) - 1;
            l2t[k] = readTable(data, pos);
        }
        Table o0 = readTable(data, pos);
        return new CodecPrior(options, states, fp, fcount, cp, ccount, cls, l1c, l1t, l2b, l2p, l2t, o0);
    }

    private static Table readTable(byte[] data, int[] pos) {
        int n = Varint.read(data, pos);
        int esc = Varint.read(data, pos);
        int[] s = new int[n], f = new int[n];
        for (int i = 0; i < n; i++) {
            s[i] = Varint.read(data, pos);
            f[i] = Varint.read(data, pos);
        }
        return new Table(s, f, esc);
    }

    /** Size of {@link #toBytes()} after DEFLATE at max level. */
    public int compressedSize() {
        byte[] raw = toBytes();
        Deflater d = new Deflater(Deflater.BEST_COMPRESSION);
        d.setInput(raw);
        d.finish();
        byte[] buf = new byte[raw.length + 1024];
        int n = 0;
        while (!d.finished()) n += d.deflate(buf, n, buf.length - n);
        d.end();
        return n;
    }

    /** One-line summary of the table counts. */
    public String describe() {
        return String.format("%d states, %d flag contexts, %d below tables, %d below+prediction tables, %d order-0 symbols",
                states.length, flagP.length, l1Ctx.length, l2B.length, o0.syms.length);
    }
}
