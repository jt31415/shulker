package dev.jt314.shulker.bench;

import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Research probe: on a miss, how often is the actual block one of the other nearby blocks? */
final class Analyze {
    static void run(Map<String, String> opt) throws Exception {
        Path dir = Path.of(Main.required(opt, "world"));
        Corpus corpus = new Corpus();
        List<Corpus.Chunk> chunks = corpus.loadWorld("w", dir, Integer.parseInt(opt.getOrDefault("chunks", "500")));
        int B = Integer.MAX_VALUE;
        // Neighbor offsets in (dx, dy, dz), all causal in y-z-x order.
        int[][] offs = {{-1, 0, 0}, {0, 0, -1}, {0, -1, 0}, {-1, 0, -1}, {1, 0, -1}, {0, -2, 0}, {1, -1, 0}, {0, -1, 1},
                {-1, -1, 0}, {0, -1, -1}, {-2, 0, 0}, {0, 0, -2}, {1, -1, 1}, {-1, -1, -1}};
        String[] names = {"w", "n", "b", "nw", "ne", "bb", "be", "bs", "bw", "bn", "ww", "nn", "bse", "bnw"};
        long misses = 0, inAny = 0, listLen = 0;
        long[] firstAt = new long[offs.length];
        long[] inEach = new long[offs.length];
        for (Corpus.Chunk c : chunks) {
            int[] blk = c.ints();
            int[] cand = new int[offs.length];
            for (int i = 0; i < blk.length; i++) {
                int x = i & 15, z = (i >> 4) & 15, y = i >> 8;
                int b = y > 0 ? blk[i - 256] : B, w = x > 0 ? blk[i - 1] : B, no = z > 0 ? blk[i - 16] : B;
                int pred;
                if (b != B && (b == w || b == no)) pred = b;
                else if (w != B && w == no) pred = w;
                else if (b != B) pred = b;
                else if (w != B) pred = w;
                else pred = no;
                int s = blk[i];
                if (pred == B || s == pred) continue;
                misses++;
                int k = 0;
                boolean found = false;
                for (int o = 0; o < offs.length; o++) {
                    int nx = x + offs[o][0], ny = y + offs[o][1], nz = z + offs[o][2];
                    if (nx < 0 || nx > 15 || nz < 0 || nz > 15 || ny < 0) continue;
                    int v = blk[(ny * 16 + nz) * 16 + nx];
                    if (v == s) inEach[o]++;
                    if (v == pred) continue;
                    boolean dup = false;
                    for (int j = 0; j < k; j++) if (cand[j] == v) dup = true;
                    if (dup) continue;
                    cand[k++] = v;
                    if (v == s && !found) {
                        found = true;
                        firstAt[o]++;
                    }
                }
                if (found) inAny++;
                listLen += k;
            }
        }
        System.out.printf(Locale.ROOT, "%d chunks, %d misses (%.0f/chunk); actual block is a non-predicted neighbor in %.1f%% of misses; mean distinct candidates %.2f%n",
                chunks.size(), misses, misses / (double) chunks.size(), 100.0 * inAny / misses, listLen / (double) misses);
        for (int o = 0; o < offs.length; o++) {
            System.out.printf(Locale.ROOT, "  %-4s equals actual %.1f%%, first matching candidate %.1f%%%n",
                    names[o], 100.0 * inEach[o] / misses, 100.0 * firstAt[o] / misses);
        }
    }
}
