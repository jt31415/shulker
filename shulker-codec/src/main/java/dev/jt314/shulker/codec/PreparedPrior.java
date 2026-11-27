package dev.jt314.shulker.codec;

import java.util.Map;

/** A {@link CodecPrior} bound to a {@link Palette}. Immutable; share it across codec instances. */
public final class PreparedPrior {
    final Palette palette;
    final Options options;
    final int[] flagP;
    final int[] flagC;
    final int[] candP;
    final int[] candC;
    /** Prediction class per palette ID (index n = BOUNDARY, class 0). */
    final int[] cls;
    final int[][] l1Syms;
    final int[][] l1Freqs;
    final int[] l1Esc;
    final Map<Long, CodecPrior.Table> l2;
    final CodecPrior.Table o0;

    PreparedPrior(Palette palette, Options options, int[] flagP, int[] flagC, int[] candP, int[] candC, int[] cls,
                  int[][] l1Syms, int[][] l1Freqs, int[] l1Esc, Map<Long, CodecPrior.Table> l2, CodecPrior.Table o0) {
        this.palette = palette;
        this.options = options;
        this.flagP = flagP;
        this.flagC = flagC;
        this.candP = candP;
        this.candC = candC;
        this.cls = cls;
        this.l1Syms = l1Syms;
        this.l1Freqs = l1Freqs;
        this.l1Esc = l1Esc;
        this.l2 = l2;
        this.o0 = o0;
    }

    public Palette palette() {
        return palette;
    }

    public Options options() {
        return options;
    }
}
