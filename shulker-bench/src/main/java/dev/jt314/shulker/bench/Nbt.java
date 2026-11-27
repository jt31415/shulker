package dev.jt314.shulker.bench;

import java.io.DataInput;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Minimal NBT reader: compounds become Maps, lists become Lists, arrays stay arrays. */
final class Nbt {
    private Nbt() {}

    /** Reads a named root tag and returns its compound payload. */
    static Map<String, Object> readRoot(DataInput in) throws IOException {
        int type = in.readByte();
        if (type != 10) throw new IOException("root is not a compound: " + type);
        in.readUTF();
        @SuppressWarnings("unchecked")
        Map<String, Object> m = (Map<String, Object>) readPayload(in, type);
        return m;
    }

    private static Object readPayload(DataInput in, int type) throws IOException {
        switch (type) {
            case 1: return in.readByte();
            case 2: return in.readShort();
            case 3: return in.readInt();
            case 4: return in.readLong();
            case 5: return in.readFloat();
            case 6: return in.readDouble();
            case 7: {
                byte[] a = new byte[in.readInt()];
                in.readFully(a);
                return a;
            }
            case 8: return in.readUTF();
            case 9: {
                int et = in.readByte();
                int len = in.readInt();
                List<Object> l = new ArrayList<>(Math.max(0, len));
                for (int i = 0; i < len; i++) l.add(readPayload(in, et));
                return l;
            }
            case 10: {
                Map<String, Object> m = new HashMap<>();
                while (true) {
                    int t = in.readByte();
                    if (t == 0) return m;
                    String name = in.readUTF();
                    m.put(name, readPayload(in, t));
                }
            }
            case 11: {
                int[] a = new int[in.readInt()];
                for (int i = 0; i < a.length; i++) a[i] = in.readInt();
                return a;
            }
            case 12: {
                long[] a = new long[in.readInt()];
                for (int i = 0; i < a.length; i++) a[i] = in.readLong();
                return a;
            }
            default: throw new IOException("bad tag type " + type);
        }
    }
}
