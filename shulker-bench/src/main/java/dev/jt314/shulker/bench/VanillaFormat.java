package dev.jt314.shulker.bench;

import java.io.ByteArrayOutputStream;

/**
 * Vanilla-style serialization: per 16^3 section, a palette (in first-appearance order)
 * and indices bit-packed into longs exactly like Anvil {@code block_states} (min 4 bits,
 * no straddling, single-entry palette has no data). Palette entries are global IDs as
 * varints instead of NBT strings, since the global palette is stored once per dataset.
 */
final class VanillaFormat {
    private final int[] local;
    private final int[] touched = new int[4096];

    VanillaFormat(int paletteSize) {
        local = new int[paletteSize];
        java.util.Arrays.fill(local, -1);
    }

    byte[] serialize(int[] blocks) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(blocks.length / 2);
        int sections = blocks.length / 4096;
        int[] idx = new int[4096];
        for (int s = 0; s < sections; s++) {
            int base = s * 4096;
            int pn = 0;
            for (int j = 0; j < 4096; j++) {
                int id = blocks[base + j];
                int l = local[id];
                if (l < 0) {
                    l = pn;
                    local[id] = pn;
                    touched[pn++] = id;
                }
                idx[j] = l;
            }
            writeVarint(out, pn);
            for (int k = 0; k < pn; k++) writeVarint(out, touched[k]);
            for (int k = 0; k < pn; k++) local[touched[k]] = -1;
            if (pn == 1) continue;
            int bits = Math.max(4, 32 - Integer.numberOfLeadingZeros(pn - 1));
            int perLong = 64 / bits;
            int longs = (4096 + perLong - 1) / perLong;
            for (int w = 0; w < longs; w++) {
                long word = 0;
                for (int k = 0; k < perLong; k++) {
                    int j = w * perLong + k;
                    if (j >= 4096) break;
                    word |= (long) idx[j] << (k * bits);
                }
                for (int b = 56; b >= 0; b -= 8) out.write((int) (word >>> b));
            }
        }
        return out.toByteArray();
    }

    static int[] deserialize(byte[] data, int height) {
        int[] blocks = new int[height * 256];
        int sections = height / 16;
        int[] pos = {0};
        int[] pal = new int[4096];
        for (int s = 0; s < sections; s++) {
            int base = s * 4096;
            int pn = readVarint(data, pos);
            for (int k = 0; k < pn; k++) pal[k] = readVarint(data, pos);
            if (pn == 1) {
                java.util.Arrays.fill(blocks, base, base + 4096, pal[0]);
                continue;
            }
            int bits = Math.max(4, 32 - Integer.numberOfLeadingZeros(pn - 1));
            int perLong = 64 / bits;
            long mask = (1L << bits) - 1;
            int longs = (4096 + perLong - 1) / perLong;
            int p = pos[0];
            for (int w = 0; w < longs; w++) {
                long word = 0;
                for (int b = 0; b < 8; b++) word = (word << 8) | (data[p++] & 0xFF);
                for (int k = 0; k < perLong; k++) {
                    int j = w * perLong + k;
                    if (j >= 4096) break;
                    blocks[base + j] = pal[(int) ((word >>> (k * bits)) & mask)];
                }
            }
            pos[0] = p;
        }
        return blocks;
    }

    static void writeVarint(ByteArrayOutputStream out, int v) {
        while ((v & ~0x7F) != 0) {
            out.write((v & 0x7F) | 0x80);
            v >>>= 7;
        }
        out.write(v);
    }

    static int readVarint(byte[] data, int[] pos) {
        int v = 0, shift = 0, b;
        do {
            b = data[pos[0]++] & 0xFF;
            v |= (b & 0x7F) << shift;
            shift += 7;
        } while ((b & 0x80) != 0);
        return v;
    }
}
