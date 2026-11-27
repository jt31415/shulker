package dev.jt314.shulker.codec;

/**
 * 128-bit content hashes of block columns, for deduplication. Hashes depend only on the
 * canonical state strings and positions, not on palette numbering, so peers with different
 * registries (versions, mod sets) agree whenever the blocks are the same.
 *
 * <p>Algorithm (for ports): each block contributes {@code k = Palette.stateHash(id)}.
 * Two lanes start at {@code SEED1 ^ len} and {@code SEED2 ^ len}; for each k in order,
 * {@code h1 = rotl(h1 ^ (k * P1), 31) * P2 + i} and {@code h2 = rotl(h2 + (k * P3), 27) * P1 ^ i}
 * where i is the block index; finally {@code h1 += h2; h2 += h1; h1 = fmix64(h1); h2 = fmix64(h2);
 * h1 += h2; h2 += h1}. Not cryptographic: fine for dedup between cooperating peers.
 */
public final class ChunkHash {
    private static final long P1 = 0x9E3779B185EBCA87L;
    private static final long P2 = 0xC2B2AE3D27D4EB4FL;
    private static final long P3 = 0x165667B19E3779F9L;
    private static final long SEED1 = 0x5348554C4B455231L; // "SHULKER1"
    private static final long SEED2 = 0x5348554C4B455232L; // "SHULKER2"

    private ChunkHash() {}

    /** Hash of a whole column (any length). Returns {h1, h2}. */
    public static long[] of(Palette palette, int[] blocks) {
        return of(palette, blocks, 0, blocks.length);
    }

    /** Hash of {@code blocks[from, from+len)}; e.g. one 16x16x16 section is len 4096. */
    public static long[] of(Palette palette, int[] blocks, int from, int len) {
        long h1 = SEED1 ^ len, h2 = SEED2 ^ len;
        for (int i = 0; i < len; i++) {
            long k = palette.stateHash(blocks[from + i]);
            h1 = Long.rotateLeft(h1 ^ (k * P1), 31) * P2 + i;
            h2 = Long.rotateLeft(h2 + (k * P3), 27) * P1 ^ i;
        }
        h1 += h2;
        h2 += h1;
        h1 = fmix64(h1);
        h2 = fmix64(h2);
        h1 += h2;
        h2 += h1;
        return new long[] {h1, h2};
    }

    /** Per-section hashes ({@code blocks.length / 4096} of them), each {h1, h2}. */
    public static long[][] sections(Palette palette, int[] blocks) {
        long[][] out = new long[blocks.length / 4096][];
        for (int s = 0; s < out.length; s++) out[s] = of(palette, blocks, s * 4096, 4096);
        return out;
    }

    static long fmix64(long k) {
        k ^= k >>> 33;
        k *= 0xff51afd7ed558ccdL;
        k ^= k >>> 33;
        k *= 0xc4ceb9fe1a85ec53L;
        k ^= k >>> 33;
        return k;
    }
}
