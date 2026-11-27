package dev.jt314.shulker.bench;

import dev.jt314.shulker.codec.Options;
import dev.jt314.shulker.codec.Palette;
import dev.jt314.shulker.codec.PreparedPrior;
import dev.jt314.shulker.codec.ShulkerCodec;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.stream.Stream;

/** Where the bits go: per-component cost of the default model on one held-out world (--test, a directory name under --corpus). Needs -Dshulker.stats=true. */
final class Breakdown {
    static void run(Map<String, String> opt) throws Exception {
        if (!Boolean.getBoolean("shulker.stats")) throw new IllegalStateException("run with -Dshulker.stats=true");
        Path corpusDir = Path.of(opt.getOrDefault("corpus", "data/corpus"));
        String test = Main.required(opt, "test");
        int cap = Integer.parseInt(opt.getOrDefault("prior-cap", "512"));
        Options options = Options.defaults();
        Corpus corpus = new Corpus();
        List<Corpus.Chunk> train = new ArrayList<>(), testChunks = new ArrayList<>();
        try (Stream<Path> s = Files.list(corpusDir)) {
            for (Path d : s.filter(Files::isDirectory).sorted().toList()) {
                String w = d.getFileName().toString();
                (w.equals(test) ? testChunks : train).addAll(corpus.loadWorld(w, d, 2000));
            }
        }
        Palette palette = corpus.palette();
        ExecutorService pool = Executors.newFixedThreadPool(Eval.THREADS);
        PreparedPrior prior;
        try {
            prior = Eval.train(pool, palette, options, train).build(cap).prepare(palette);
        } finally {
            pool.shutdown();
        }
        for (boolean primed : new boolean[] {false, true}) {
            ShulkerCodec c = primed ? new ShulkerCodec(prior) : new ShulkerCodec(palette, options);
            long bytes = 0;
            for (Corpus.Chunk ch : testChunks) bytes += c.encode(ch.ints()).length;
            String[] names = {"hit flags", "miss flags", "pair level", "below level", "order-0 level", "raw index", "neighbor candidate"};
            double total = 0;
            for (double b : c.statBits) total += b;
            int n = testChunks.size();
            System.out.printf(Locale.ROOT, "%n%s, %s, %d chunks: %.0f bytes/chunk actual, %.0f ideal%n",
                    test, primed ? "primed" : "empty", n, bytes / (double) n, total / 8 / n);
            System.out.println("| Component | Events/chunk | Bytes/chunk | Share | Bits/event |");
            System.out.println("|---|---:|---:|---:|---:|");
            for (int k = 0; k < names.length; k++) {
                System.out.printf(Locale.ROOT, "| %s | %,.0f | %,.0f | %.1f%% | %.3f |%n", names[k],
                        c.statCount[k] / (double) n, c.statBits[k] / 8 / n, 100 * c.statBits[k] / total,
                        c.statCount[k] == 0 ? 0 : c.statBits[k] / c.statCount[k]);
            }
        }
    }
}
