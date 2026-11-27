package dev.jt314.shulker.bench;

import com.github.luben.zstd.ZstdCompressCtx;
import com.github.luben.zstd.ZstdDecompressCtx;
import dev.jt314.shulker.codec.ChunkHash;
import dev.jt314.shulker.codec.CodecPrior;
import dev.jt314.shulker.codec.Options;
import dev.jt314.shulker.codec.Palette;
import dev.jt314.shulker.codec.PreparedPrior;
import dev.jt314.shulker.codec.ShulkerCodec;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Stream;

/**
 * Evaluates chunk-change payloads: real pairs (an old backup vs the current world) and
 * synthetic clustered player edits. Also checks and times {@link ChunkHash}.
 */
final class DeltaEval {
    static void run(Map<String, String> opt) throws Exception {
        Path oldDir = Path.of(Main.required(opt, "old"));
        Path newDir = Path.of(Main.required(opt, "new"));
        Path corpusDir = Path.of(opt.getOrDefault("corpus", "data/corpus"));
        int cap = Integer.parseInt(opt.getOrDefault("prior-cap", "512"));
        int perWorld = Integer.parseInt(opt.getOrDefault("per-world", "1500"));
        Path out = Path.of(opt.getOrDefault("out", "results/delta.md"));
        Options options = Options.defaults();

        Corpus corpus = new Corpus();
        ExecutorService pool = Executors.newFixedThreadPool(Eval.THREADS);
        try {
            // Prior from the other worlds only.
            List<Corpus.Chunk> train = new ArrayList<>();
            try (Stream<Path> s = Files.list(corpusDir)) {
                for (Path d : s.filter(Files::isDirectory).sorted().toList()) {
                    if (d.toAbsolutePath().normalize().equals(newDir.toAbsolutePath().normalize())) continue;
                    train.addAll(corpus.loadWorld(d.getFileName().toString(), d, perWorld));
                }
            }
            Map<Long, Corpus.Chunk> olds = new HashMap<>();
            for (Corpus.Chunk c : corpus.loadWorld("old", oldDir, Integer.MAX_VALUE)) olds.put(key(c.cx(), c.cz()), c);
            List<Corpus.Chunk> news = new ArrayList<>();
            WorldLoader.load(newDir, Corpus.MIN_SECTION, Corpus.SECTIONS, (x, z) -> olds.containsKey(key(x, z)), c -> {
                char[] b = new char[c.states().length];
                for (int i = 0; i < b.length; i++) b[i] = (char) corpus.id(c.states()[i]);
                news.add(new Corpus.Chunk("new", c.cx(), c.cz(), c.inhabitedTime(), b));
            });
            Palette palette = corpus.palette();
            CodecPrior cp = Eval.train(pool, palette, options, train).build(cap);
            PreparedPrior prior = cp.prepare(palette);
            train = null;
            System.err.printf("pairs: %d old chunks, %d with a current version%n", olds.size(), news.size());

            // Real pairs.
            List<Future<long[]>> fs = new ArrayList<>();
            for (int t = 0; t < Eval.THREADS; t++) {
                final int tt = t;
                fs.add(pool.submit(() -> {
                    ShulkerCodec codec = new ShulkerCodec(prior);
                    VanillaFormat vf = new VanillaFormat(palette.size());
                    List<long[]> rows = new ArrayList<>();
                    for (int i = tt; i < news.size(); i += Eval.THREADS) {
                        Corpus.Chunk nc = news.get(i);
                        int[] cur = nc.ints();
                        int[] prev = olds.get(key(nc.cx(), nc.cz())).ints();
                        int changed = 0;
                        for (int k = 0; k < cur.length; k++) if (cur[k] != prev[k]) changed++;
                        boolean sameHash = Arrays.equals(ChunkHash.of(palette, cur), ChunkHash.of(palette, prev));
                        if (sameHash != (changed == 0)) throw new IllegalStateException("hash disagrees with content");
                        if (changed == 0) {
                            rows.add(new long[] {0, 0, 0, 0, 0});
                            continue;
                        }
                        byte[] full = codec.encode(cur);
                        if (!Arrays.equals(cur, codec.decode(full, Corpus.HEIGHT))) throw new IllegalStateException("full mismatch");
                        byte[] delta = codec.encodeDelta(prev, cur);
                        if (!Arrays.equals(cur, codec.decodeDelta(prev, delta))) throw new IllegalStateException("delta mismatch");
                        int zs = zstdRef(vf.serialize(prev), vf.serialize(cur));
                        rows.add(new long[] {changed, full.length, delta.length, zs, 1});
                    }
                    long[] flat = new long[rows.size() * 5];
                    for (int r = 0; r < rows.size(); r++) System.arraycopy(rows.get(r), 0, flat, r * 5, 5);
                    return flat;
                }));
            }
            List<long[]> rows = new ArrayList<>();
            for (Future<long[]> f : fs) {
                long[] flat = f.get();
                for (int r = 0; r < flat.length; r += 5) rows.add(Arrays.copyOfRange(flat, r, r + 5));
            }

            StringBuilder rep = new StringBuilder("# Shulker chunk-change (delta) benchmark\n\n");
            rep.append(String.format(Locale.ROOT, "- Prior: %s, cap %d, trained on the other corpus worlds (%s)%n", options, cap, cp.describe()));
            long identical = rows.stream().filter(r -> r[4] == 0).count();
            rep.append(String.format(Locale.ROOT, "- Real pairs: `%s` (old backup) vs `%s` (current), %d chunks in both; %d (%.1f%%) identical, which a %d-byte hash would deduplicate%n%n",
                    oldDir, newDir, rows.size(), identical, 100.0 * identical / rows.size(), 16));
            rep.append("Changed chunks, by number of blocks that differ:\n\n");
            rep.append("| Changed blocks | Chunks | Mean changed | Full shulker | Shulker delta | zstd 19 with old as dict | Delta vs full |\n|---|---:|---:|---:|---:|---:|---:|\n");
            long[][] buckets = {{1, 10}, {11, 100}, {101, 1000}, {1001, 10000}, {10001, Long.MAX_VALUE}, {1, Long.MAX_VALUE}};
            for (long[] bk : buckets) {
                List<long[]> in = rows.stream().filter(r -> r[4] == 1 && r[0] >= bk[0] && r[0] <= bk[1]).toList();
                if (in.isEmpty()) continue;
                double ch = in.stream().mapToLong(r -> r[0]).average().orElse(0);
                double fu = in.stream().mapToLong(r -> r[1]).average().orElse(0);
                double de = in.stream().mapToLong(r -> r[2]).average().orElse(0);
                double zs = in.stream().mapToLong(r -> r[3]).average().orElse(0);
                String label = bk[1] == Long.MAX_VALUE ? (bk[0] == 1 ? "**all changed**" : "> " + (bk[0] - 1)) : bk[0] + "-" + bk[1];
                rep.append(String.format(Locale.ROOT, "| %s | %d | %,.0f | %,.0f B | %,.0f B | %,.0f B | %.1f%% |%n", label, in.size(), ch, fu, de, zs, 100 * de / fu));
            }

            // Synthetic clustered edits on current chunks.
            rep.append("\nSynthetic player edits (clustered within a few blocks: placing building blocks on the surface, breaking surface blocks, mining underground), on the current chunks:\n\n");
            rep.append("| Edits | Chunks | Mean blocks changed | Full shulker | Shulker delta | zstd 19 with old as dict |\n|---:|---:|---:|---:|---:|---:|\n");
            int[] build = {
                palette.id("minecraft:oak_planks"), palette.id("minecraft:cobblestone"), palette.id("minecraft:glass"),
                palette.id("minecraft:stone_bricks"), palette.id("minecraft:torch"), palette.id("minecraft:crafting_table"),
                palette.id("minecraft:oak_log[axis=y]"), palette.id("minecraft:white_wool")};
            for (int b : build) if (b < 0) throw new IllegalStateException("missing building block in registry");
            int airId = palette.id("minecraft:air");
            List<Corpus.Chunk> sample = news.subList(0, Math.min(400, news.size()));
            for (int edits : new int[] {1, 10, 100, 1000}) {
                List<Future<double[]>> sf = new ArrayList<>();
                for (int t = 0; t < Eval.THREADS; t++) {
                    final int tt = t;
                    sf.add(pool.submit(() -> {
                        ShulkerCodec codec = new ShulkerCodec(prior);
                        VanillaFormat vf = new VanillaFormat(palette.size());
                        double[] acc = new double[5];
                        for (int i = tt; i < sample.size(); i += Eval.THREADS) {
                            int[] prev = sample.get(i).ints();
                            int[] cur = edit(prev, edits, new Random(i * 31L + edits), build, airId, palette);
                            int changed = 0;
                            for (int k = 0; k < cur.length; k++) if (cur[k] != prev[k]) changed++;
                            byte[] delta = codec.encodeDelta(prev, cur);
                            if (!Arrays.equals(cur, codec.decodeDelta(prev, delta))) throw new IllegalStateException("delta mismatch");
                            acc[0]++;
                            acc[1] += changed;
                            acc[2] += codec.encode(cur).length;
                            acc[3] += delta.length;
                            acc[4] += zstdRef(vf.serialize(prev), vf.serialize(cur));
                        }
                        return acc;
                    }));
                }
                double[] acc = new double[5];
                for (Future<double[]> f : sf) {
                    double[] a = f.get();
                    for (int k = 0; k < 5; k++) acc[k] += a[k];
                }
                rep.append(String.format(Locale.ROOT, "| %d | %.0f | %,.0f | %,.0f B | %,.0f B | %,.0f B |%n",
                        edits, acc[0], acc[1] / acc[0], acc[2] / acc[0], acc[3] / acc[0], acc[4] / acc[0]));
            }

            // Hash speed.
            int[][] hs = new int[Math.min(300, news.size())][];
            for (int i = 0; i < hs.length; i++) hs[i] = news.get(i).ints();
            long best = Long.MAX_VALUE;
            long sink = 0;
            for (int pass = 0; pass < 5; pass++) {
                long t = System.nanoTime();
                for (int[] b : hs) sink += ChunkHash.of(palette, b)[0];
                best = Math.min(best, System.nanoTime() - t);
            }
            rep.append(String.format(Locale.ROOT, "%nChunkHash (128-bit): %.0f µs per chunk, single thread (checksum %d).%n",
                    best / 1e3 / hs.length, sink & 0xFF));
            Files.createDirectories(out.toAbsolutePath().getParent());
            Files.writeString(out, rep.toString());
            System.out.println(rep);
        } finally {
            pool.shutdown();
        }
    }

    static long key(int x, int z) {
        return ((long) x << 32) | (z & 0xFFFFFFFFL);
    }

    /** zstd -19 of {@code cur} using {@code prev} as a raw-content dictionary; verifies the round trip. */
    static int zstdRef(byte[] prev, byte[] cur) {
        try (ZstdCompressCtx c = new ZstdCompressCtx(); ZstdDecompressCtx d = new ZstdDecompressCtx()) {
            c.setLevel(19);
            c.loadDict(prev);
            byte[] z = c.compress(cur);
            d.loadDict(prev);
            if (!Arrays.equals(cur, d.decompress(z, cur.length))) throw new IllegalStateException("zstd ref mismatch");
            return z.length;
        }
    }

    /** Applies {@code edits} edits clustered around one random column. */
    static int[] edit(int[] prev, int edits, Random r, int[] build, int air, Palette palette) {
        int[] cur = prev.clone();
        int cx = r.nextInt(16), cz = r.nextInt(16);
        int height = cur.length / 256;
        for (int e = 0; e < edits; e++) {
            int radius = 2 + (int) Math.sqrt(edits);
            int x = Math.floorMod(cx + r.nextInt(2 * radius + 1) - radius, 16);
            int z = Math.floorMod(cz + r.nextInt(2 * radius + 1) - radius, 16);
            int top = height - 1;
            while (top > 0 && palette.isAir(cur[(top * 16 + z) * 16 + x])) top--;
            int kind = r.nextInt(10);
            if (kind < 4 && top + 1 < height) {
                cur[((top + 1) * 16 + z) * 16 + x] = build[r.nextInt(build.length)];
            } else if (kind < 7) {
                cur[(top * 16 + z) * 16 + x] = air;
            } else {
                int y = Math.max(1, top - 1 - r.nextInt(Math.max(1, Math.min(top, 40))));
                cur[(y * 16 + z) * 16 + x] = air;
            }
        }
        return cur;
    }
}
