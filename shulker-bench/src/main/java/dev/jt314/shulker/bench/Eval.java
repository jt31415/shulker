package dev.jt314.shulker.bench;

import com.github.luben.zstd.Zstd;
import com.github.luben.zstd.ZstdDictCompress;
import com.github.luben.zstd.ZstdDictDecompress;
import com.github.luben.zstd.ZstdDictTrainer;
import dev.jt314.shulker.codec.CodecPrior;
import dev.jt314.shulker.codec.Options;
import dev.jt314.shulker.codec.Palette;
import dev.jt314.shulker.codec.PreparedPrior;
import dev.jt314.shulker.codec.PriorTrainer;
import dev.jt314.shulker.codec.ShulkerCodec;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Supplier;
import java.util.stream.Stream;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

/**
 * Leave-one-world-out evaluation: for each world, priors and the zstd dictionary are trained
 * on the other worlds only, then every method encodes and decodes that world's chunks.
 * Reports payload (packet) bytes per chunk.
 */
final class Eval {
    interface Codec {
        byte[] encode(int[] blocks);

        int[] decode(byte[] data, int height);
    }

    /** A method under test; {@code options} is non-null for shulker variants. */
    record Variant(String name, Options options, boolean primed) {}

    static final int THREADS = Math.max(1, Runtime.getRuntime().availableProcessors());

    static void run(Map<String, String> opt) throws Exception {
        Path corpusDir = Path.of(opt.getOrDefault("corpus", "data/corpus"));
        int perWorld = Integer.parseInt(opt.getOrDefault("per-world", "2000"));
        int cap = Integer.parseInt(opt.getOrDefault("prior-cap", "512"));
        String[] sh = opt.getOrDefault("shifts", "1,6").split(",");
        int minShift = Integer.parseInt(sh[0]), maxShift = Integer.parseInt(sh[1]);
        int classes = Integer.parseInt(opt.getOrDefault("classes", "32"));
        Path out = Path.of(opt.getOrDefault("out", "results/corpus.md"));

        List<Variant> variants = new ArrayList<>();
        Options basic = Options.basic().withShifts(minShift, maxShift);
        Options rich = Options.defaults().withStage2(Options.Stage2.BELOW).withShifts(minShift, maxShift).withClassCount(classes);
        Options full = Options.defaults().withShifts(minShift, maxShift).withClassCount(classes);
        variants.add(new Variant("vanilla packed + zlib 6", null, false));
        variants.add(new Variant("vanilla packed + zstd 19 + dict", null, false));
        Options pair = full.withCandidates(false);
        variants.add(new Variant("shulker basic, empty", basic, false));
        variants.add(new Variant("shulker basic, primed", basic, true));
        variants.add(new Variant("shulker rich, primed", rich.withCandidates(false), true));
        variants.add(new Variant("shulker rich+pair, primed", pair, true));
        variants.add(new Variant("shulker defaults (rich+pair+candidates), empty", full, false));
        variants.add(new Variant("shulker defaults (rich+pair+candidates), primed", full, true));
        if (opt.containsKey("only")) variants.removeIf(v -> v.options != null && !v.name.contains(opt.get("only")));

        Corpus corpus = new Corpus();
        List<Path> worldDirs;
        try (Stream<Path> s = Files.list(corpusDir)) {
            worldDirs = s.filter(Files::isDirectory).sorted().toList();
        }
        Map<String, List<Corpus.Chunk>> worlds = new LinkedHashMap<>();
        long t0 = System.nanoTime();
        ExecutorService pool = Executors.newFixedThreadPool(THREADS);
        try {
            List<Future<List<Corpus.Chunk>>> loads = new ArrayList<>();
            for (Path d : worldDirs) loads.add(pool.submit(() -> corpus.loadWorld(d.getFileName().toString(), d, perWorld)));
            for (int i = 0; i < worldDirs.size(); i++) worlds.put(worldDirs.get(i).getFileName().toString(), loads.get(i).get());
            Palette palette = corpus.palette();
            System.err.printf("loaded %d worlds in %.1fs; palette %d (%d registry + %d appended)%n",
                    worlds.size(), (System.nanoTime() - t0) / 1e9, palette.size(), corpus.registrySize, corpus.appended.size());

            // results[variant][world] = per-chunk sizes
            Map<String, Map<String, int[]>> sizes = new LinkedHashMap<>();
            Map<String, double[]> speed = new LinkedHashMap<>();
            for (Variant v : variants) sizes.put(v.name, new LinkedHashMap<>());
            StringBuilder priorInfo = new StringBuilder();
            boolean first = true;
            for (String test : worlds.keySet()) {
                List<Corpus.Chunk> train = new ArrayList<>();
                worlds.forEach((w, cs) -> {
                    if (!w.equals(test)) train.addAll(cs);
                });
                List<Corpus.Chunk> testChunks = worlds.get(test);
                System.err.printf("fold %s: train %d chunks, test %d%n", test, train.size(), testChunks.size());

                Map<Options, PreparedPrior> priors = new HashMap<>();
                for (Variant v : variants) {
                    if (v.primed && !priors.containsKey(v.options)) {
                        long tt = System.nanoTime();
                        CodecPrior p = train(pool, palette, v.options, train).build(cap);
                        byte[] bytes = p.toBytes();
                        priors.put(v.options, CodecPrior.fromBytes(bytes).prepare(palette));
                        if (first) {
                            priorInfo.append(String.format(Locale.ROOT, "| %s | %,d | %,d | %s |%n",
                                    v.options, bytes.length, p.compressedSize(), p.describe()));
                        }
                        System.err.printf("  prior %s trained in %.1fs (%,d bytes)%n", v.options, (System.nanoTime() - tt) / 1e9, bytes.length);
                    }
                }
                byte[] dict = trainDict(palette.size(), train);

                for (Variant v : variants) {
                    Supplier<Codec> factory = factory(v, palette, priors.get(v.options), dict);
                    int[] sz = measure(pool, factory, testChunks);
                    sizes.get(v.name).put(test, sz);
                    if (first) speed.put(v.name, throughput(factory, testChunks));
                }
                first = false;
            }
            Files.createDirectories(out.toAbsolutePath().getParent());
            String report = report(worlds, variants, sizes, speed, priorInfo.toString(), corpus, palette, cap, minShift, maxShift, classes, perWorld);
            Files.writeString(out, report);
            System.out.println(report);
        } finally {
            pool.shutdown();
        }
    }

    static PriorTrainer train(ExecutorService pool, Palette palette, Options options, List<Corpus.Chunk> chunks) throws Exception {
        List<Future<PriorTrainer>> fs = new ArrayList<>();
        for (int t = 0; t < THREADS; t++) {
            final int tt = t;
            fs.add(pool.submit(() -> {
                PriorTrainer tr = new PriorTrainer(palette, options);
                for (int i = tt; i < chunks.size(); i += THREADS) tr.add(chunks.get(i).ints());
                return tr;
            }));
        }
        PriorTrainer all = fs.get(0).get();
        for (int t = 1; t < fs.size(); t++) all.merge(fs.get(t).get());
        return all;
    }

    static byte[] trainDict(int paletteSize, List<Corpus.Chunk> train) {
        VanillaFormat vf = new VanillaFormat(paletteSize);
        List<byte[]> samples = new ArrayList<>();
        int bytes = 0;
        for (int i = 0; i < train.size(); i += Math.max(1, train.size() / 2000)) {
            byte[] s = vf.serialize(train.get(i).ints());
            samples.add(s);
            bytes += s.length;
        }
        ZstdDictTrainer t = new ZstdDictTrainer(bytes, 112 * 1024);
        for (byte[] s : samples) t.addSample(s);
        return t.trainSamples();
    }

    static Supplier<Codec> factory(Variant v, Palette palette, PreparedPrior prior, byte[] dict) {
        if (v.options != null) {
            return () -> {
                ShulkerCodec c = v.primed ? new ShulkerCodec(prior) : new ShulkerCodec(palette, v.options);
                return new Codec() {
                    public byte[] encode(int[] b) { return c.encode(b); }
                    public int[] decode(byte[] d, int h) { return c.decode(d, h); }
                };
            };
        }
        if (v.name.contains("zlib")) {
            return () -> {
                VanillaFormat vf = new VanillaFormat(palette.size());
                Deflater def = new Deflater();
                Inflater inf = new Inflater();
                return new Codec() {
                    public byte[] encode(int[] b) {
                        def.reset();
                        return Main.deflate(def, vf.serialize(b));
                    }
                    public int[] decode(byte[] d, int h) {
                        inf.reset();
                        return VanillaFormat.deserialize(Main.inflate(inf, d), h);
                    }
                };
            };
        }
        ZstdDictCompress dc = new ZstdDictCompress(dict, 19);
        ZstdDictDecompress dd = new ZstdDictDecompress(dict);
        return () -> {
            VanillaFormat vf = new VanillaFormat(palette.size());
            return new Codec() {
                public byte[] encode(int[] b) { return Zstd.compress(vf.serialize(b), dc); }
                public int[] decode(byte[] d, int h) {
                    return VanillaFormat.deserialize(Zstd.decompress(d, dd, (int) Zstd.getFrameContentSize(d)), h);
                }
            };
        };
    }

    /** Encodes and decodes every chunk (in parallel), verifies, returns payload sizes. */
    static int[] measure(ExecutorService pool, Supplier<Codec> factory, List<Corpus.Chunk> chunks) throws Exception {
        int[] sizes = new int[chunks.size()];
        List<Future<Integer>> fs = new ArrayList<>();
        for (int t = 0; t < THREADS; t++) {
            final int tt = t;
            fs.add(pool.submit(() -> {
                Codec c = factory.get();
                int bad = 0;
                for (int i = tt; i < chunks.size(); i += THREADS) {
                    int[] b = chunks.get(i).ints();
                    byte[] d = c.encode(b);
                    sizes[i] = d.length;
                    if (!Arrays.equals(b, c.decode(d, Corpus.HEIGHT))) bad++;
                }
                return bad;
            }));
        }
        int bad = 0;
        for (Future<Integer> f : fs) bad += f.get();
        if (bad > 0) throw new IllegalStateException(bad + " round-trip mismatches");
        return sizes;
    }

    /** Single-threaded {encode, decode} Mblocks/s, best of 3 over up to 300 chunks. */
    static double[] throughput(Supplier<Codec> factory, List<Corpus.Chunk> chunks) {
        Codec c = factory.get();
        int k = Math.min(300, chunks.size());
        int[][] in = new int[k][];
        for (int i = 0; i < k; i++) in[i] = chunks.get(i).ints();
        for (int i = 0; i < Math.min(100, k); i++) c.decode(c.encode(in[i]), Corpus.HEIGHT);
        byte[][] enc = new byte[k][];
        long te = Long.MAX_VALUE, td = Long.MAX_VALUE;
        for (int pass = 0; pass < 3; pass++) {
            long t = System.nanoTime();
            for (int i = 0; i < k; i++) enc[i] = c.encode(in[i]);
            te = Math.min(te, System.nanoTime() - t);
            t = System.nanoTime();
            for (int i = 0; i < k; i++) c.decode(enc[i], Corpus.HEIGHT);
            td = Math.min(td, System.nanoTime() - t);
        }
        double blocks = (double) k * Corpus.HEIGHT * 256;
        return new double[] {blocks / (te / 1e3), blocks / (td / 1e3)};
    }

    static String report(Map<String, List<Corpus.Chunk>> worlds, List<Variant> variants, Map<String, Map<String, int[]>> sizes,
                         Map<String, double[]> speed, String priorInfo, Corpus corpus, Palette palette,
                         int cap, int minShift, int maxShift, int classes, int perWorld) {
        StringBuilder r = new StringBuilder("# Shulker cross-world benchmark (leave one world out)\n\n");
        r.append(String.format(Locale.ROOT, "- Palette: vanilla 26.2 block-state registry, %,d states (+%d states from older worlds missing from it)%n",
                corpus.registrySize, corpus.appended.size()));
        r.append(String.format(Locale.ROOT, "- Up to %d chunks sampled per world by coordinate hash; each world is tested with priors/dictionary trained only on the other worlds%n", perWorld));
        r.append(String.format(Locale.ROOT, "- Prior cap %d, binary adaptation shifts %d..%d, %d prediction classes%n", cap, minShift, maxShift, classes));
        r.append("- Every chunk of every method was decoded and compared exactly (any mismatch aborts the run)\n\n");
        r.append("| World | Chunks |\n|---|---:|\n");
        worlds.forEach((w, cs) -> r.append(String.format(Locale.ROOT, "| %s | %d |%n", w, cs.size())));

        r.append("\n## Mean payload bytes per chunk\n\n| Method |");
        for (String w : worlds.keySet()) r.append(' ').append(w).append(" |");
        r.append(" **All** | vs zlib | p50 | p90 | p99 | Enc Mblk/s | Dec Mblk/s |\n|---|");
        for (int i = 0; i < worlds.size(); i++) r.append("---:|");
        r.append("---:|---:|---:|---:|---:|---:|---:|\n");
        double zlibMean = -1;
        for (Variant v : variants) {
            Map<String, int[]> byWorld = sizes.get(v.name);
            r.append("| ").append(v.name).append(" |");
            List<Integer> all = new ArrayList<>();
            for (String w : worlds.keySet()) {
                int[] s = byWorld.get(w);
                r.append(String.format(Locale.ROOT, " %,.0f |", Arrays.stream(s).average().orElse(0)));
                for (int x : s) all.add(x);
            }
            double mean = all.stream().mapToInt(Integer::intValue).average().orElse(0);
            if (zlibMean < 0) zlibMean = mean;
            int[] sorted = all.stream().mapToInt(Integer::intValue).sorted().toArray();
            double[] sp = speed.get(v.name);
            r.append(String.format(Locale.ROOT, " **%,.0f** | %.1f%% | %,d | %,d | %,d | %.0f | %.0f |%n", mean, 100 * mean / zlibMean,
                    sorted[sorted.length / 2], sorted[(int) (sorted.length * 0.9)], sorted[(int) (sorted.length * 0.99)], sp[0], sp[1]));
        }
        r.append("\nThroughput: single thread, best of 3 over 300 chunks of the first world.\n");
        r.append("\n## Priors (trained on the first fold; shipped once, not part of any payload)\n\n");
        r.append("| Options | Bytes | Deflated | Contents |\n|---|---:|---:|---|\n").append(priorInfo);
        return r.toString();
    }
}
