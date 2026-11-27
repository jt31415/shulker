package dev.jt314.shulker.codec;

import java.io.ByteArrayOutputStream;

/** Unsigned LEB128 varints. */
final class Varint {
    private Varint() {}

    static void write(ByteArrayOutputStream out, int v) {
        while ((v & ~0x7F) != 0) {
            out.write((v & 0x7F) | 0x80);
            v >>>= 7;
        }
        out.write(v);
    }

    static int read(byte[] data, int[] pos) {
        int v = 0, shift = 0, b;
        do {
            b = data[pos[0]++] & 0xFF;
            v |= (b & 0x7F) << shift;
            shift += 7;
        } while ((b & 0x80) != 0);
        return v;
    }
}
