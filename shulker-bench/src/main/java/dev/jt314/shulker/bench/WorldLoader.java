package dev.jt314.shulker.bench;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.GZIPInputStream;
import java.util.zip.InflaterInputStream;

/** Reads Anvil region files and extracts each full chunk's block states as strings. */
final class WorldLoader {
    private static final Pattern REGION = Pattern.compile("r\\.(-?\\d+)\\.(-?\\d+)\\.mca");

    /** A chunk before palette mapping: per-block state strings (interned) plus metadata. */
    record RawChunk(int cx, int cz, long inhabitedTime, String[] states) {}

    static List<RawChunk> load(Path regionDir, int minSectionY, int sectionCount) throws IOException {
        List<RawChunk> out = new ArrayList<>();
        load(regionDir, minSectionY, sectionCount, (x, z) -> true, out::add);
        return out;
    }

    /** Number of chunk slots in use across the region files (cheap: headers only). */
    static int countChunks(Path regionDir) throws IOException {
        int n = 0;
        for (Path f : regionFiles(regionDir)) {
            byte[] head = new byte[4096];
            try (InputStream in = Files.newInputStream(f)) {
                if (in.readNBytes(head, 0, 4096) < 4096) continue;
            }
            for (int i = 0; i < 1024; i++) {
                if ((head[i * 4] | head[i * 4 + 1] | head[i * 4 + 2]) != 0) n++;
            }
        }
        return n;
    }

    private static List<Path> regionFiles(Path regionDir) throws IOException {
        try (Stream<Path> s = Files.list(regionDir)) {
            return s.filter(p -> REGION.matcher(p.getFileName().toString()).matches()).sorted().toList();
        }
    }

    /**
     * Streams full chunks whose coordinates pass {@code filter} to {@code sink}; chunks are
     * parsed only if selected. Returns {full chunks delivered, non-full skipped}.
     */
    static int[] load(Path regionDir, int minSectionY, int sectionCount,
                      java.util.function.BiPredicate<Integer, Integer> filter,
                      java.util.function.Consumer<RawChunk> sink) throws IOException {
        Map<String, String> intern = new java.util.HashMap<>();
        int delivered = 0, skipped = 0;
        for (Path f : regionFiles(regionDir)) {
            Matcher rm = REGION.matcher(f.getFileName().toString());
            rm.matches();
            int rx = Integer.parseInt(rm.group(1)), rz = Integer.parseInt(rm.group(2));
            byte[] data = Files.readAllBytes(f);
            if (data.length < 8192) continue;
            for (int i = 0; i < 1024; i++) {
                int off = ((data[i * 4] & 0xFF) << 16) | ((data[i * 4 + 1] & 0xFF) << 8) | (data[i * 4 + 2] & 0xFF);
                if (off == 0) continue;
                if (!filter.test(rx * 32 + (i & 31), rz * 32 + (i >> 5))) continue;
                int p = off * 4096;
                if (p + 5 > data.length) continue;
                int len = ((data[p] & 0xFF) << 24) | ((data[p + 1] & 0xFF) << 16) | ((data[p + 2] & 0xFF) << 8) | (data[p + 3] & 0xFF);
                int comp = data[p + 4] & 0xFF;
                Map<String, Object> root = readChunk(f, data, p + 5, len - 1, comp, i);
                RawChunk c = extract(root, minSectionY, sectionCount, intern);
                if (c == null) {
                    skipped++;
                } else {
                    delivered++;
                    sink.accept(c);
                }
            }
        }
        return new int[] {delivered, skipped};
    }

    private static Map<String, Object> readChunk(Path file, byte[] data, int off, int len, int comp, int idx) throws IOException {
        InputStream raw;
        if ((comp & 0x80) != 0) {
            Matcher m = REGION.matcher(file.getFileName().toString());
            m.matches();
            int cx = Integer.parseInt(m.group(1)) * 32 + (idx & 31);
            int cz = Integer.parseInt(m.group(2)) * 32 + (idx >> 5);
            raw = Files.newInputStream(file.resolveSibling("c." + cx + "." + cz + ".mcc"));
            comp &= 0x7F;
        } else {
            raw = new ByteArrayInputStream(data, off, len);
        }
        InputStream in = switch (comp) {
            case 1 -> new GZIPInputStream(raw);
            case 2 -> new InflaterInputStream(raw);
            case 3 -> raw;
            default -> throw new IOException("unsupported chunk compression " + comp + " in " + file);
        };
        try (DataInputStream din = new DataInputStream(new java.io.BufferedInputStream(in, 65536))) {
            return Nbt.readRoot(din);
        }
    }

    @SuppressWarnings("unchecked")
    private static RawChunk extract(Map<String, Object> root, int minSectionY, int sectionCount, Map<String, String> intern) {
        Object status = root.get("Status");
        if (status != null && !"minecraft:full".equals(status) && !"full".equals(status)) return null;
        int cx = (Integer) root.get("xPos");
        int cz = (Integer) root.get("zPos");
        long inhabited = root.get("InhabitedTime") instanceof Long l ? l : 0L;
        String airState = intern.computeIfAbsent("minecraft:air", k -> k);
        String[] states = new String[sectionCount * 4096];
        java.util.Arrays.fill(states, airState);
        List<Object> sections = (List<Object>) root.get("sections");
        if (sections == null) return null;
        for (Object so : sections) {
            Map<String, Object> sec = (Map<String, Object>) so;
            int sy = ((Number) sec.get("Y")).intValue() - minSectionY;
            if (sy < 0 || sy >= sectionCount) continue;
            Map<String, Object> bs = (Map<String, Object>) sec.get("block_states");
            if (bs == null) continue;
            List<Object> pal = (List<Object>) bs.get("palette");
            String[] palette = new String[pal.size()];
            for (int k = 0; k < palette.length; k++) {
                String s = stateString((Map<String, Object>) pal.get(k));
                palette[k] = intern.computeIfAbsent(s, x -> x);
            }
            int base = sy * 4096;
            long[] packed = (long[]) bs.get("data");
            if (palette.length == 1 || packed == null) {
                java.util.Arrays.fill(states, base, base + 4096, palette[0]);
                continue;
            }
            int bits = Math.max(4, 32 - Integer.numberOfLeadingZeros(palette.length - 1));
            int perLong = 64 / bits;
            long mask = (1L << bits) - 1;
            for (int j = 0; j < 4096; j++) {
                long word = packed[j / perLong];
                int v = (int) ((word >>> ((j % perLong) * bits)) & mask);
                states[base + j] = palette[v];
            }
        }
        return new RawChunk(cx, cz, inhabited, states);
    }

    /** Canonical full state string: name plus properties sorted by key. */
    @SuppressWarnings("unchecked")
    static String stateString(Map<String, Object> entry) {
        String name = (String) entry.get("Name");
        Map<String, Object> props = (Map<String, Object>) entry.get("Properties");
        if (props == null || props.isEmpty()) return name;
        StringBuilder sb = new StringBuilder(name).append('[');
        boolean first = true;
        for (Map.Entry<String, Object> e : new TreeMap<>(props).entrySet()) {
            if (!first) sb.append(',');
            first = false;
            sb.append(e.getKey()).append('=').append(e.getValue());
        }
        return sb.append(']').toString();
    }
}
