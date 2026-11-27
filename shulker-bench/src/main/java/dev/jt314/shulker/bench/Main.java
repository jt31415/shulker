package dev.jt314.shulker.bench;

import com.github.luben.zstd.Zstd;
import com.github.luben.zstd.ZstdCompressCtx;
import com.github.luben.zstd.ZstdDecompressCtx;
import com.github.luben.zstd.ZstdDictCompress;
import com.github.luben.zstd.ZstdDictDecompress;
import com.github.luben.zstd.ZstdDictTrainer;
import dev.jt314.shulker.codec.CodecPrior;
import dev.jt314.shulker.codec.Options;
import dev.jt314.shulker.codec.Palette;
import dev.jt314.shulker.codec.PriorTrainer;
import dev.jt314.shulker.codec.ShulkerCodec;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeSet;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

public final class Main {
    record Chunk(int cx, int cz, long inhabited, int[] blocks, boolean train, int bucket, int playerBlocks) {}

    interface Method {
        String name();

        byte[] encode(int[] blocks);

        int[] decode(byte[] data, int height);
    }

    static final int TIMING_PASSES = 3;
    static final String[] BUCKETS = {"untouched", "visited", "most inhabited"};

    public static void main(String[] args) throws Exception {
        if (args.length > 0 && args[0].equals("corpus")) {
            Eval.run(parseArgs(Arrays.copyOfRange(args, 1, args.length)));
            return;
        }
        if (args.length > 0 && args[0].equals("analyze")) {
            Analyze.run(parseArgs(Arrays.copyOfRange(args, 1, args.length)));
            return;
        }
        if (args.length > 0 && args[0].equals("breakdown")) {
            Breakdown.run(parseArgs(Arrays.copyOfRange(args, 1, args.length)));
            return;
        }
        if (args.length > 0 && args[0].equals("delta")) {
            DeltaEval.run(parseArgs(Arrays.copyOfRange(args, 1, args.length)));
            return;
        }
        if (args.length > 0 && args[0].equals("world")) args = Arrays.copyOfRange(args, 1, args.length);
        Map<String, String> opt = parseArgs(args);
        Path regionDir = Path.of(opt.getOrDefault("region", "data/world/dimensions/minecraft/overworld/region"));
        String dim = opt.getOrDefault("dim", "overworld");
        int minSection = dim.equals("overworld") ? -4 : 0;
        int sectionCount = dim.equals("overworld") ? 24 : 16;
        int height = sectionCount * 16;
        int trainMod = Integer.parseInt(opt.getOrDefault("train-every", "10"));
        int priorCap = Integer.parseInt(opt.getOrDefault("prior-cap", "512"));
        long visitedTicks = Long.parseLong(opt.getOrDefault("visited-ticks", "1"));
        long heavyTicks = Long.parseLong(opt.getOrDefault("heavy-ticks", "12000"));
        int dictSize = Integer.parseInt(opt.getOrDefault("dict-size", "65536"));
        Path outDir = Path.of(opt.getOrDefault("out", "results"));

        long t0 = System.nanoTime();
        List<WorldLoader.RawChunk> raw = WorldLoader.load(regionDir, minSection, sectionCount);
        System.err.printf("parse: %.1fs%n", (System.nanoTime() - t0) / 1e9);

        // Global palette, sorted for determinism.
        TreeSet<String> all = new TreeSet<>();
        for (WorldLoader.RawChunk c : raw) all.addAll(Arrays.asList(c.states()));
        String[] palette = all.toArray(new String[0]);
        Map<String, Integer> ids = new HashMap<>();
        for (int i = 0; i < palette.length; i++) ids.put(palette[i], i);
        boolean[] playerish = new boolean[palette.length];
        for (int i = 0; i < palette.length; i++) {
            String name = palette[i].replaceFirst("\\[.*", "");
            playerish[i] = isPlayerish(name);
        }
        byte[] paletteBytes = String.join("\n", palette).getBytes(StandardCharsets.UTF_8);
        int paletteDeflated = deflate(paletteBytes, 9).length;

        List<Chunk> chunks = new ArrayList<>();
        for (WorldLoader.RawChunk c : raw) {
            int[] b = new int[c.states().length];
            int pb = 0;
            for (int i = 0; i < b.length; i++) {
                b[i] = ids.get(c.states()[i]);
                if (playerish[b[i]]) pb++;
            }
            boolean train = Math.floorMod(mix(c.cx(), c.cz()), trainMod) == 0;
            int bucket = c.inhabitedTime() < visitedTicks ? 0 : c.inhabitedTime() < heavyTicks ? 1 : 2;
            chunks.add(new Chunk(c.cx(), c.cz(), c.inhabitedTime(), b, train, bucket, pb));
        }
        raw = null;
        List<Chunk> trainSet = chunks.stream().filter(Chunk::train).toList();
        List<Chunk> testSet = chunks.stream().filter(c -> !c.train()).toList();

        StringBuilder report = new StringBuilder();
        report.append("# Shulker block-compression benchmark\n\n");
        report.append(String.format(Locale.ROOT, "- Region dir: `%s` (%s, height %d)%n", regionDir, dim, height));
        report.append(String.format(Locale.ROOT, "- Chunks: %d full chunks; %d train (held out, every ~1/%d by coordinate hash), %d test%n",
                chunks.size(), trainSet.size(), trainMod, testSet.size()));
        report.append(String.format(Locale.ROOT, "- Global palette: %d block states, %,d bytes raw / %,d bytes deflated (stored once, excluded below)%n",
                palette.length, paletteBytes.length, paletteDeflated));
        report.append(inhabitedStats(chunks, visitedTicks, heavyTicks));

        // Priors and dictionary from the training set.
        Palette pal = Palette.of(palette);
        Map<Options, CodecPrior> priors = new LinkedHashMap<>();
        for (Options o : SHULKER_CONFIGS.values()) {
            PriorTrainer tr = new PriorTrainer(pal, o);
            for (Chunk c : trainSet) tr.add(c.blocks());
            CodecPrior p = tr.build(priorCap);
            CodecPrior round = CodecPrior.fromBytes(p.toBytes());
            if (!Arrays.equals(round.toBytes(), p.toBytes())) throw new IllegalStateException("prior serialization mismatch");
            priors.put(o, round);
        }
        VanillaFormat vfTrain = new VanillaFormat(palette.length);
        int sampleBytes = 0;
        List<byte[]> samples = new ArrayList<>();
        for (Chunk c : trainSet) {
            byte[] s = vfTrain.serialize(c.blocks());
            samples.add(s);
            sampleBytes += s.length;
        }
        ZstdDictTrainer trainer = new ZstdDictTrainer(sampleBytes, dictSize);
        for (byte[] s : samples) trainer.addSample(s);
        byte[] dict = trainer.trainSamples();
        samples = null;

        report.append("\n## Shared side data (stored once per dataset, not counted per chunk)\n\n");
        report.append("| Item | Raw bytes | Deflated bytes |\n|---|---:|---:|\n");
        report.append(String.format(Locale.ROOT, "| Global palette | %,d | %,d |%n", paletteBytes.length, paletteDeflated));
        for (Map.Entry<Options, CodecPrior> e : priors.entrySet()) {
            report.append(String.format(Locale.ROOT, "| Prior (%s, cap %d) | %,d | %,d |%n",
                    e.getKey(), priorCap, e.getValue().toBytes().length, e.getValue().compressedSize()));
        }
        report.append(String.format(Locale.ROOT, "| zstd dictionary | %,d | n/a |%n", dict.length));

        List<Method> methods = new ArrayList<>(buildMethods(pal, priors, dict));
        if (opt.containsKey("only")) methods.removeIf(m -> !m.name().contains(opt.get("only")));

        long testBlocks = 0;
        long[] bucketBlocks = new long[BUCKETS.length];
        int[] bucketChunks = new int[BUCKETS.length];
        for (Chunk c : testSet) {
            testBlocks += c.blocks().length;
            bucketBlocks[c.bucket()] += c.blocks().length;
            bucketChunks[c.bucket()]++;
        }

        report.append(String.format(Locale.ROOT, "%n## Results on the %d test chunks (%,d blocks)%n%n", testSet.size(), testBlocks));
        StringBuilder head = new StringBuilder("| Method | Total bytes | Bits/block | vs zlib |");
        StringBuilder sep = new StringBuilder("|---|---:|---:|---:|");
        for (int b = 0; b < BUCKETS.length; b++) {
            head.append(String.format(Locale.ROOT, " %s bpb (%d) |", BUCKETS[b], bucketChunks[b]));
            sep.append("---:|");
        }
        head.append(" Encode Mblk/s | Decode Mblk/s | Round-trip |");
        sep.append("---:|---:|---|");
        report.append(head).append('\n').append(sep).append('\n');

        StringBuilder csv = new StringBuilder("method,cx,cz,inhabited,bucket,player_blocks,bytes\n");
        long zlibTotal = -1;
        for (Method m : methods) {
            System.err.println("running " + m.name());
            // Warm-up for the JIT.
            for (int i = 0; i < Math.min(150, testSet.size()); i++) {
                Chunk c = testSet.get(i);
                m.decode(m.encode(c.blocks()), height);
            }
            // Best of TIMING_PASSES passes; every pass's output is the same, the last is verified.
            byte[][] enc = new byte[testSet.size()][];
            int[][] dec = new int[testSet.size()][];
            long te = Long.MAX_VALUE, td = Long.MAX_VALUE;
            for (int pass = 0; pass < TIMING_PASSES; pass++) {
                long t = System.nanoTime();
                for (int i = 0; i < testSet.size(); i++) enc[i] = m.encode(testSet.get(i).blocks());
                te = Math.min(te, System.nanoTime() - t);
                t = System.nanoTime();
                for (int i = 0; i < testSet.size(); i++) dec[i] = m.decode(enc[i], height);
                td = Math.min(td, System.nanoTime() - t);
            }

            long total = 0;
            long[] bucketBytes = new long[BUCKETS.length];
            int failures = 0;
            for (int i = 0; i < testSet.size(); i++) {
                Chunk c = testSet.get(i);
                if (!Arrays.equals(dec[i], c.blocks())) {
                    failures++;
                    if (failures <= 3) System.err.printf("  MISMATCH %s chunk %d,%d%n", m.name(), c.cx(), c.cz());
                }
                total += enc[i].length;
                bucketBytes[c.bucket()] += enc[i].length;
                csv.append(String.format(Locale.ROOT, "\"%s\",%d,%d,%d,%s,%d,%d%n", m.name(), c.cx(), c.cz(), c.inhabited(), BUCKETS[c.bucket()], c.playerBlocks(), enc[i].length));
            }
            if (zlibTotal < 0) zlibTotal = total;
            StringBuilder row = new StringBuilder(String.format(Locale.ROOT, "| %s | %,d | %.4f | %.1f%% |",
                    m.name(), total, total * 8.0 / testBlocks, 100.0 * total / zlibTotal));
            for (int b = 0; b < BUCKETS.length; b++) {
                row.append(bucketBlocks[b] == 0 ? " - |" : String.format(Locale.ROOT, " %.4f |", bucketBytes[b] * 8.0 / bucketBlocks[b]));
            }
            row.append(String.format(Locale.ROOT, " %.1f | %.1f | %s |",
                    testBlocks / (te / 1e3), testBlocks / (td / 1e3),
                    failures == 0 ? "OK (" + testSet.size() + "/" + testSet.size() + ")" : "**FAIL " + failures + "**"));
            report.append(row).append('\n');
            System.err.println("  " + row);
        }
        report.append("\nThroughput is single-threaded, best of 3 passes after a JIT warm-up, in millions of blocks per second.\n");

        Files.createDirectories(outDir);
        Files.writeString(outDir.resolve("results-" + dim + ".md"), report.toString());
        Files.writeString(outDir.resolve("per-chunk-" + dim + ".csv"), csv.toString());
        System.out.println(report);
    }

    static final Map<String, Options> SHULKER_CONFIGS = new LinkedHashMap<>();
    static {
        SHULKER_CONFIGS.put("below only (basic)", Options.basic().withPredictor(Options.Predictor.BELOW));
        SHULKER_CONFIGS.put("below+west+north (basic)", Options.basic());
        SHULKER_CONFIGS.put("defaults (rich + pair + candidates)", Options.defaults());
    }

    static List<Method> buildMethods(Palette pal, Map<Options, CodecPrior> priors, byte[] dict) {
        int paletteSize = pal.size();
        List<Method> ms = new ArrayList<>();
        VanillaFormat vf = new VanillaFormat(paletteSize);
        Deflater deflater = new Deflater();
        Inflater inflater = new Inflater();
        ms.add(new Method() {
            public String name() { return "vanilla packed + zlib (level 6)"; }
            public byte[] encode(int[] b) {
                deflater.reset();
                return deflate(deflater, vf.serialize(b));
            }
            public int[] decode(byte[] d, int h) {
                inflater.reset();
                return VanillaFormat.deserialize(inflate(inflater, d), h);
            }
        });
        for (int level : new int[] {3, 19}) {
            ZstdCompressCtx cctx = new ZstdCompressCtx().setLevel(level);
            ZstdDecompressCtx dctx = new ZstdDecompressCtx();
            ms.add(new Method() {
                public String name() { return "vanilla packed + zstd " + level; }
                public byte[] encode(int[] b) { return cctx.compress(vf.serialize(b)); }
                public int[] decode(byte[] d, int h) {
                    return VanillaFormat.deserialize(dctx.decompress(d, (int) Zstd.getFrameContentSize(d)), h);
                }
            });
        }
        ZstdDictCompress dc = new ZstdDictCompress(dict, 19);
        ZstdDictDecompress dd = new ZstdDictDecompress(dict);
        ms.add(new Method() {
            public String name() { return "vanilla packed + zstd 19 + dict"; }
            public byte[] encode(int[] b) { return Zstd.compress(vf.serialize(b), dc); }
            public int[] decode(byte[] d, int h) {
                return VanillaFormat.deserialize(Zstd.decompress(d, dd, (int) Zstd.getFrameContentSize(d)), h);
            }
        });
        HuffmanCoder huff = new HuffmanCoder(paletteSize);
        ms.add(new Method() {
            public String name() { return "per-chunk Huffman (table incl.)"; }
            public byte[] encode(int[] b) { return huff.encode(b); }
            public int[] decode(byte[] d, int h) { return HuffmanCoder.decode(d, h); }
        });
        for (boolean primed : new boolean[] {false, true}) {
            for (Map.Entry<String, Options> cfg : SHULKER_CONFIGS.entrySet()) {
                ShulkerCodec codec = primed ? new ShulkerCodec(priors.get(cfg.getValue()).prepare(pal)) : new ShulkerCodec(pal, cfg.getValue());
                String name = "shulker " + cfg.getKey() + (primed ? ", primed" : ", empty");
                ms.add(new Method() {
                    public String name() { return name; }
                    public byte[] encode(int[] b) { return codec.encode(b); }
                    public int[] decode(byte[] d, int h) { return codec.decode(d, h); }
                });
            }
        }
        return ms;
    }

    static String inhabitedStats(List<Chunk> chunks, long visited, long heavy) {
        long[] it = chunks.stream().mapToLong(Chunk::inhabited).sorted().toArray();
        int[] counts = new int[BUCKETS.length];
        long[] pb = new long[BUCKETS.length];
        for (Chunk c : chunks) {
            counts[c.bucket()]++;
            pb[c.bucket()] += c.playerBlocks();
        }
        StringBuilder sb = new StringBuilder();
        sb.append(String.format(Locale.ROOT, "- InhabitedTime (ticks) percentiles: p10=%d p50=%d p90=%d p99=%d max=%d%n",
                pct(it, 0.10), pct(it, 0.50), pct(it, 0.90), pct(it, 0.99), it[it.length - 1]));
        sb.append(String.format(Locale.ROOT, "- Buckets: untouched = InhabitedTime < %d, visited = < %d (%.1f min), most inhabited (proxy for heavily built) = >= %d%n",
                visited, heavy, heavy / 1200.0, heavy));
        for (int b = 0; b < BUCKETS.length; b++) {
            sb.append(String.format(Locale.ROOT, "  - %s: %d chunks, mean %.0f \"player-ish\" blocks/chunk (sanity check: planks, glass, torches, beds, ...)%n",
                    BUCKETS[b], counts[b], counts[b] == 0 ? 0.0 : (double) pb[b] / counts[b]));
        }
        return sb.toString();
    }

    private static long pct(long[] sorted, double p) {
        return sorted[(int) Math.min(sorted.length - 1, Math.floor(p * sorted.length))];
    }

    /** Heuristic for blocks that are mostly player-placed (structures add some noise). */
    static boolean isPlayerish(String name) {
        String n = name.substring(name.indexOf(':') + 1);
        if (n.endsWith("_planks") || n.endsWith("_stairs") || n.endsWith("_slab") || n.endsWith("_bed")
                || n.endsWith("_door") || n.endsWith("_trapdoor") || n.endsWith("_fence") || n.endsWith("_fence_gate")
                || n.endsWith("_wool") || n.endsWith("_carpet") || n.endsWith("_concrete") || n.endsWith("glass")
                || n.endsWith("glass_pane") || n.endsWith("_bricks") || n.endsWith("_sign") || n.endsWith("_button")) {
            return true;
        }
        return switch (n) {
            case "torch", "wall_torch", "crafting_table", "furnace", "chest", "barrel", "ladder", "lantern",
                 "smooth_stone", "bricks", "bookshelf", "anvil", "hopper", "rail", "powered_rail", "redstone_wire",
                 "repeater", "comparator", "iron_block", "stripped_oak_log", "composter", "smoker", "blast_furnace" -> true;
            default -> false;
        };
    }

    static int mix(int x, int z) {
        int h = x * 0x9E3779B1 ^ z * 0x85EBCA77;
        h ^= h >>> 15;
        h *= 0x2C1B3C6D;
        h ^= h >>> 12;
        return h;
    }

    static byte[] deflate(byte[] in, int level) {
        Deflater d = new Deflater(level);
        try {
            return deflate(d, in);
        } finally {
            d.end();
        }
    }

    static byte[] deflate(Deflater d, byte[] in) {
        d.setInput(in);
        d.finish();
        ByteArrayOutputStream out = new ByteArrayOutputStream(in.length / 4 + 64);
        byte[] buf = new byte[16384];
        while (!d.finished()) out.write(buf, 0, d.deflate(buf));
        return out.toByteArray();
    }

    static byte[] inflate(Inflater inf, byte[] in) {
        inf.setInput(in);
        ByteArrayOutputStream out = new ByteArrayOutputStream(in.length * 8);
        byte[] buf = new byte[16384];
        try {
            while (!inf.finished()) {
                int n = inf.inflate(buf);
                if (n == 0 && (inf.needsInput() || inf.needsDictionary())) throw new IllegalStateException("truncated");
                out.write(buf, 0, n);
            }
        } catch (DataFormatException e) {
            throw new IllegalStateException(e);
        }
        return out.toByteArray();
    }

    static Map<String, String> parseArgs(String[] args) {
        Map<String, String> m = new HashMap<>();
        for (int i = 0; i < args.length; i++) {
            if (!args[i].startsWith("--")) throw new IllegalArgumentException("unexpected arg " + args[i]);
            m.put(args[i].substring(2), args[++i]);
        }
        return m;
    }

    static String required(Map<String, String> opt, String key) {
        String v = opt.get(key);
        if (v == null) throw new IllegalArgumentException("missing --" + key);
        return v;
    }
}
