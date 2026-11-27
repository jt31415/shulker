package dev.jt314.shulker.bench;

import java.io.ByteArrayOutputStream;
import java.util.Arrays;
import java.util.PriorityQueue;

/**
 * Per-chunk canonical Huffman over global palette IDs. Output: varint symbol count,
 * ascending symbols as delta varints, 5-bit code lengths, then the bitstream.
 * A single-symbol chunk stores only the table.
 */
final class HuffmanCoder {
    private final int[] counts;

    HuffmanCoder(int paletteSize) {
        counts = new int[paletteSize];
    }

    byte[] encode(int[] blocks) {
        for (int b : blocks) counts[b]++;
        int k = 0;
        for (int c : counts) if (c > 0) k++;
        int[] syms = new int[k];
        for (int s = 0, i = 0; s < counts.length; s++) if (counts[s] > 0) syms[i++] = s;
        int[] lens = codeLengths(syms);
        ByteArrayOutputStream out = new ByteArrayOutputStream(blocks.length / 4);
        VanillaFormat.writeVarint(out, k);
        int prev = -1;
        for (int s : syms) {
            VanillaFormat.writeVarint(out, s - prev - 1);
            prev = s;
        }
        BitWriter bw = new BitWriter(out);
        if (k > 1) {
            for (int l : lens) bw.write(l, 5);
            int[] codes = canonicalCodes(syms, lens);
            int[] codeOf = new int[counts.length];
            int[] lenOf = new int[counts.length];
            for (int i = 0; i < k; i++) {
                codeOf[syms[i]] = codes[i];
                lenOf[syms[i]] = lens[i];
            }
            for (int b : blocks) bw.write(codeOf[b], lenOf[b]);
        }
        bw.flush();
        for (int s : syms) counts[s] = 0;
        return out.toByteArray();
    }

    static int[] decode(byte[] data, int height) {
        int[] blocks = new int[height * 256];
        int[] pos = {0};
        int k = VanillaFormat.readVarint(data, pos);
        int[] syms = new int[k];
        int prev = -1;
        for (int i = 0; i < k; i++) syms[i] = prev = prev + 1 + VanillaFormat.readVarint(data, pos);
        if (k == 1) {
            Arrays.fill(blocks, syms[0]);
            return blocks;
        }
        BitReader br = new BitReader(data, pos[0]);
        int[] lens = new int[k];
        for (int i = 0; i < k; i++) lens[i] = br.read(5);
        // Canonical decode tables: symbols ordered by (len, sym).
        Integer[] order = sortedOrder(syms, lens);
        int[] countPerLen = new int[33];
        for (int l : lens) countPerLen[l]++;
        int[] firstCode = new int[33];
        int[] firstIdx = new int[33];
        int code = 0, idx = 0;
        for (int l = 1; l <= 32; l++) {
            code = (code + countPerLen[l - 1]) << 1;
            if (l == 1) code = 0;
            firstCode[l] = code;
            firstIdx[l] = idx;
            idx += countPerLen[l];
        }
        int[] sortedSyms = new int[k];
        for (int i = 0; i < k; i++) sortedSyms[i] = syms[order[i]];
        for (int i = 0; i < blocks.length; i++) {
            int c = 0;
            for (int l = 1; ; l++) {
                c = (c << 1) | br.read(1);
                int off = c - firstCode[l];
                if (off < countPerLen[l]) {
                    blocks[i] = sortedSyms[firstIdx[l] + off];
                    break;
                }
            }
        }
        return blocks;
    }

    private int[] codeLengths(int[] syms) {
        int k = syms.length;
        int[] lens = new int[k];
        if (k <= 1) return lens;
        // Nodes 0..k-1 are leaves; internal nodes get parent links.
        int[] parent = new int[2 * k];
        long[] weight = new long[2 * k];
        PriorityQueue<long[]> pq = new PriorityQueue<>((a, b) -> a[0] != b[0] ? Long.compare(a[0], b[0]) : Long.compare(a[1], b[1]));
        for (int i = 0; i < k; i++) {
            weight[i] = counts[syms[i]];
            pq.add(new long[] {weight[i], i});
        }
        int next = k;
        while (pq.size() > 1) {
            long[] a = pq.poll(), b = pq.poll();
            parent[(int) a[1]] = next;
            parent[(int) b[1]] = next;
            weight[next] = a[0] + b[0];
            pq.add(new long[] {weight[next], next});
            next++;
        }
        int root = next - 1;
        for (int i = 0; i < k; i++) {
            int d = 0;
            for (int n = i; n != root; n = parent[n]) d++;
            if (d > 31) throw new IllegalStateException("code too long");
            lens[i] = d;
        }
        return lens;
    }

    private static Integer[] sortedOrder(int[] syms, int[] lens) {
        Integer[] order = new Integer[syms.length];
        for (int i = 0; i < order.length; i++) order[i] = i;
        Arrays.sort(order, (a, b) -> lens[a] != lens[b] ? Integer.compare(lens[a], lens[b]) : Integer.compare(syms[a], syms[b]));
        return order;
    }

    private static int[] canonicalCodes(int[] syms, int[] lens) {
        Integer[] order = sortedOrder(syms, lens);
        int[] codes = new int[syms.length];
        int code = 0, prevLen = lens[order[0]];
        for (int i = 0; i < order.length; i++) {
            int l = lens[order[i]];
            code <<= (l - prevLen);
            prevLen = l;
            codes[order[i]] = code++;
        }
        return codes;
    }

    private static final class BitWriter {
        private final ByteArrayOutputStream out;
        private long acc;
        private int n;

        BitWriter(ByteArrayOutputStream out) {
            this.out = out;
        }

        void write(int v, int bits) {
            acc = (acc << bits) | (v & ((1L << bits) - 1));
            n += bits;
            while (n >= 8) {
                n -= 8;
                out.write((int) (acc >>> n));
            }
        }

        void flush() {
            if (n > 0) out.write((int) (acc << (8 - n)));
            n = 0;
        }
    }

    private static final class BitReader {
        private final byte[] data;
        private int pos;
        private long acc;
        private int n;

        BitReader(byte[] data, int pos) {
            this.data = data;
            this.pos = pos;
        }

        int read(int bits) {
            while (n < bits) {
                acc = (acc << 8) | (pos < data.length ? data[pos++] & 0xFF : 0);
                n += 8;
            }
            n -= bits;
            return (int) ((acc >>> n) & ((1L << bits) - 1));
        }
    }
}
