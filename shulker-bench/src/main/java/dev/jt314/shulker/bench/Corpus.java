package dev.jt314.shulker.bench;

import dev.jt314.shulker.codec.Palette;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Chunks from several worlds mapped onto one block-state registry (the vanilla 26.2
 * registry, plus any states a world has that it lacks, appended at the end).
 */
final class Corpus {
    record Chunk(String world, int cx, int cz, long inhabited, char[] blocks) {
        int[] ints() {
            int[] b = new int[blocks.length];
            for (int i = 0; i < b.length; i++) b[i] = blocks[i];
            return b;
        }
    }

    static final int MIN_SECTION = -4;
    static final int SECTIONS = 24;
    static final int HEIGHT = SECTIONS * 16;

    private final List<String> states = new ArrayList<>();
    private final Map<String, Integer> ids = new HashMap<>();
    final int registrySize;
    final List<String> appended = new ArrayList<>();

    Corpus() throws IOException {
        try (BufferedReader r = new BufferedReader(new InputStreamReader(
                Corpus.class.getResourceAsStream("/registry-26.2.txt"), StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) {
                if (line.isEmpty()) continue;
                ids.put(line, states.size());
                states.add(line);
            }
        }
        registrySize = states.size();
    }

    synchronized int id(String state) {
        Integer i = ids.get(state);
        if (i != null) return i;
        int n = states.size();
        if (n >= Character.MAX_VALUE) throw new IllegalStateException("palette too large for char storage");
        ids.put(state, n);
        states.add(state);
        appended.add(state);
        return n;
    }

    Palette palette() {
        return Palette.of(states);
    }

    /**
     * Loads about {@code target} full chunks from a world (all if it has fewer), chosen by
     * coordinate hash so the sample is spatially spread but deterministic.
     */
    List<Chunk> loadWorld(String name, Path regionDir, int target) throws IOException {
        int slots = WorldLoader.countChunks(regionDir);
        int every = Math.max(1, (int) Math.ceil(slots / (double) target));
        List<Chunk> out = Collections.synchronizedList(new ArrayList<>());
        Map<String, Integer> cache = new HashMap<>();
        WorldLoader.load(regionDir, MIN_SECTION, SECTIONS,
                (x, z) -> Math.floorMod(Main.mix(x, z), every) == 0,
                c -> {
                    char[] b = new char[c.states().length];
                    for (int i = 0; i < b.length; i++) {
                        String s = c.states()[i];
                        Integer v = cache.get(s);
                        if (v == null) cache.put(s, v = id(s));
                        b[i] = (char) (int) v;
                    }
                    out.add(new Chunk(name, c.cx(), c.cz(), c.inhabitedTime(), b));
                });
        return out;
    }
}
