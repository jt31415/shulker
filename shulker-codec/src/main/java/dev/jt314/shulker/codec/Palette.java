package dev.jt314.shulker.codec;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Maps dense block IDs to canonical block-state strings, e.g.
 * {@code minecraft:oak_stairs[facing=north,half=bottom,shape=straight,waterlogged=false]}
 * (name, then properties sorted by key). In a mod this is typically the block-state
 * registry in ID order. Immutable and thread-safe.
 */
public final class Palette {
    private final String[] states;
    private final boolean[] air;
    private final long[] hashes;
    private final Map<String, Integer> index;

    private Palette(String[] states) {
        this.states = states.clone();
        this.air = new boolean[states.length];
        this.hashes = new long[states.length];
        this.index = new HashMap<>(states.length * 2);
        for (int i = 0; i < states.length; i++) {
            String s = states[i];
            if (index.putIfAbsent(s, i) != null) throw new IllegalArgumentException("duplicate state " + s);
            int br = s.indexOf('[');
            String name = br < 0 ? s : s.substring(0, br);
            air[i] = name.equals("minecraft:air") || name.equals("minecraft:cave_air") || name.equals("minecraft:void_air");
            hashes[i] = stateHash(s);
        }
    }

    public static Palette of(String... states) {
        return new Palette(states);
    }

    public static Palette of(List<String> states) {
        return new Palette(states.toArray(new String[0]));
    }

    public int size() {
        return states.length;
    }

    public String state(int id) {
        return states[id];
    }

    /** Returns the ID of a canonical state string, or -1 if absent. */
    public int id(String state) {
        Integer i = index.get(state);
        return i == null ? -1 : i;
    }

    public boolean isAir(int id) {
        return air[id];
    }

    boolean[] airTable() {
        return air;
    }

    /** Per-state 64-bit hash used by {@link ChunkHash}; depends only on the state string. */
    public long stateHash(int id) {
        return hashes[id];
    }

    /** FNV-1a 64 over UTF-8 bytes, then the murmur3 fmix64 finalizer. */
    static long stateHash(String s) {
        long h = 0xcbf29ce484222325L;
        for (byte b : s.getBytes(StandardCharsets.UTF_8)) {
            h ^= b & 0xFF;
            h *= 0x100000001b3L;
        }
        return ChunkHash.fmix64(h);
    }
}
