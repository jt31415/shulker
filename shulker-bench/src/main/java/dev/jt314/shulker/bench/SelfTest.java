package dev.jt314.shulker.bench;

import dev.jt314.shulker.codec.ChunkHash;
import dev.jt314.shulker.codec.CodecPrior;
import dev.jt314.shulker.codec.Options;
import dev.jt314.shulker.codec.Palette;
import dev.jt314.shulker.codec.PreparedPrior;
import dev.jt314.shulker.codec.PriorTrainer;
import dev.jt314.shulker.codec.ShulkerCodec;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Random;

/** Synthetic round-trip stress test for paths real worlds rarely hit. */
public final class SelfTest {
    private static int cases;

    public static void main(String[] args) {
        Random rnd = new Random(1234);
        List<Options> configs = List.of(
                Options.basic(),
                Options.basic().withPredictor(Options.Predictor.BELOW),
                Options.defaults(),
                Options.defaults().withStage2(Options.Stage2.BELOW).withShifts(2, 9).withClassCount(4));
        for (int size : new int[] {1, 2, 3, 600, 30_000, 70_000, 200_000}) {
            Palette palette = palette(size, 0);
            int[][] chunks = new int[12][];
            for (int k = 0; k < chunks.length; k++) {
                chunks[k] = synth(rnd, size, new int[] {1, 16, 384}[k % 3], k % 4);
            }
            for (Options o : configs) {
                PriorTrainer tr = new PriorTrainer(palette, o);
                for (int k = 0; k < 4; k++) tr.add(chunks[k]);
                CodecPrior prior = CodecPrior.fromBytes(tr.build(512).toBytes());
                check(new ShulkerCodec(palette, o), new ShulkerCodec(palette, o), chunks, rnd);
                PreparedPrior pp = prior.prepare(palette);
                check(new ShulkerCodec(pp), new ShulkerCodec(pp), chunks, rnd);
                // The same prior bound to a shuffled, partly different palette.
                if (size >= 3) {
                    Palette other = palette(size, 7);
                    PreparedPrior op = prior.prepare(other);
                    check(new ShulkerCodec(op), new ShulkerCodec(op), chunks, rnd);
                }
            }
        }
        hashChecks(rnd);
        System.out.println("self-test OK: " + cases + " round-trips");
    }

    /** IDs 0..size-1 named s0..; {@code shuffleSeed != 0} permutes them and renames a few. */
    private static Palette palette(int size, long shuffleSeed) {
        List<String> names = new ArrayList<>();
        names.add("minecraft:air");
        for (int i = 1; i < size; i++) names.add("test:s" + i);
        if (shuffleSeed != 0) {
            Collections.shuffle(names, new Random(shuffleSeed));
            for (int i = 0; i < names.size(); i += 5) names.set(i, "other:x" + i);
        }
        return Palette.of(names);
    }

    private static void check(ShulkerCodec enc, ShulkerCodec dec, int[][] chunks, Random rnd) {
        for (int[] c : chunks) {
            byte[] data = enc.encode(c);
            if (!Arrays.equals(c, dec.decode(data, c.length / 256))) fail("full", enc);
            cases++;
            int[] edited = c.clone();
            int n = enc.palette().size();
            for (int e = rnd.nextInt(50); e >= 0; e--) edited[rnd.nextInt(edited.length)] = rnd.nextInt(n);
            for (int[][] pair : new int[][][] {{c, edited}, {c, c}, {edited, c}}) {
                byte[] d = enc.encodeDelta(pair[0], pair[1]);
                if (!Arrays.equals(pair[1], dec.decodeDelta(pair[0], d))) fail("delta", enc);
                cases++;
            }
        }
    }

    private static void fail(String what, ShulkerCodec c) {
        throw new AssertionError(what + " mismatch, palette=" + c.palette().size() + " options=" + c.options());
    }

    private static void hashChecks(Random rnd) {
        Palette a = palette(1000, 0);
        List<String> shuffled = new ArrayList<>();
        for (int i = 0; i < a.size(); i++) shuffled.add(a.state(i));
        Collections.shuffle(shuffled, new Random(99));
        Palette b = Palette.of(shuffled);
        int[] blocks = synth(rnd, 1000, 384, 1);
        // Same states under a different numbering hash the same.
        int[] remapped = new int[blocks.length];
        for (int i = 0; i < blocks.length; i++) remapped[i] = b.id(a.state(blocks[i]));
        if (!Arrays.equals(ChunkHash.of(a, blocks), ChunkHash.of(b, remapped))) throw new AssertionError("hash depends on numbering");
        int[] moved = blocks.clone();
        int t = moved[0];
        moved[0] = moved[1];
        moved[1] = t;
        if (moved[0] != moved[1] && Arrays.equals(ChunkHash.of(a, blocks), ChunkHash.of(a, moved))) {
            throw new AssertionError("hash ignores order");
        }
    }

    /** kind 0: uniform noise, 1: layered terrain with noise, 2: sparse rare symbols, 3: constant. */
    private static int[] synth(Random rnd, int palette, int height, int kind) {
        int[] b = new int[height * 256];
        int common = Math.min(palette, 8);
        for (int i = 0; i < b.length; i++) {
            int y = i >>> 8;
            b[i] = switch (kind) {
                case 0 -> rnd.nextInt(palette);
                case 1 -> rnd.nextInt(20) == 0 ? rnd.nextInt(palette) : (y * common / Math.max(1, height));
                case 2 -> rnd.nextInt(500) == 0 ? palette - 1 - rnd.nextInt(Math.min(palette, 50)) : 0;
                default -> palette - 1;
            };
        }
        return b;
    }
}
