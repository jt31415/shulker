package dev.jt314.shulker.codec;

/**
 * Model structure. Encoder and decoder must use identical options; a prior records the
 * options it was trained with and imposes them.
 */
public final class Options {
    public enum Predictor {
        /** Prediction is the block below. */
        BELOW,
        /** Prediction is the majority of below/west/north, ties to below. */
        BELOW_WEST_NORTH
    }

    public enum FlagContext {
        /** Agreement pattern x prediction-is-air (10 contexts). */
        BASIC,
        /**
         * Agreement pattern x prediction class x misses among coded neighbors (0/1/2+)
         * x how many of 11 more nearby blocks disagree with the prediction (0 / 1 / 2-3 / 4+).
         * Classes come from the prior (most frequent predictions); without a prior only air
         * is distinguished.
         */
        RICH
    }

    public enum Stage2 {
        /** Miss symbol context: below block, then order-0. */
        BELOW,
        /** Miss symbol context: (below, prediction), then below, then order-0. */
        BELOW_AND_PREDICTION
    }

    public final Predictor predictor;
    public final FlagContext flagContext;
    public final Stage2 stage2;
    /** RICH only: number of prediction classes (other, air, then top predictions). */
    public final int classCount;
    /** Binary model adaptation: shift starts at minShift and grows with log2(count) up to maxShift. */
    public final int minShift;
    public final int maxShift;
    /**
     * Before the frequency tables, try the distinct values of 14 nearby coded blocks (ranked by
     * how many of them share the value) with one adaptive match flag each.
     */
    public final boolean candidates;

    public Options(Predictor predictor, FlagContext flagContext, Stage2 stage2, int classCount, int minShift, int maxShift,
                   boolean candidates) {
        if (classCount < 2 || classCount > 4096) throw new IllegalArgumentException("classCount");
        if (minShift < 1 || maxShift > 15 || minShift > maxShift) throw new IllegalArgumentException("shifts");
        this.predictor = predictor;
        this.flagContext = flagContext;
        this.stage2 = stage2;
        this.classCount = classCount;
        this.minShift = minShift;
        this.maxShift = maxShift;
        this.candidates = candidates;
    }

    /** The recommended configuration. */
    public static Options defaults() {
        return new Options(Predictor.BELOW_WEST_NORTH, FlagContext.RICH, Stage2.BELOW_AND_PREDICTION, 32, 1, 6, true);
    }

    /** The original specification: BWN prediction, 10 flag contexts, below-only stage 2. */
    public static Options basic() {
        return new Options(Predictor.BELOW_WEST_NORTH, FlagContext.BASIC, Stage2.BELOW, 2, 1, 6, false);
    }

    public Options withPredictor(Predictor p) {
        return new Options(p, flagContext, stage2, classCount, minShift, maxShift, candidates);
    }

    public Options withFlagContext(FlagContext f) {
        return new Options(predictor, f, stage2, classCount, minShift, maxShift, candidates);
    }

    public Options withStage2(Stage2 s) {
        return new Options(predictor, flagContext, s, classCount, minShift, maxShift, candidates);
    }

    public Options withClassCount(int c) {
        return new Options(predictor, flagContext, stage2, c, minShift, maxShift, candidates);
    }

    public Options withShifts(int min, int max) {
        return new Options(predictor, flagContext, stage2, classCount, min, max, candidates);
    }

    public Options withCandidates(boolean c) {
        return new Options(predictor, flagContext, stage2, classCount, minShift, maxShift, c);
    }

    int numClasses() {
        return flagContext == FlagContext.BASIC ? 2 : classCount;
    }

    int flagCount() {
        return flagContext == FlagContext.BASIC ? 5 * numClasses() : 60 * numClasses();
    }

    int flagIndex(int pattern, int cls, int missCount, int lowerAgree) {
        if (flagContext == FlagContext.BASIC) return pattern * 2 + cls;
        return ((pattern * classCount + cls) * 3 + missCount) * 4 + lowerAgree;
    }

    /** Adaptation shift for a model that has seen {@code count} bits; last entry is the steady state. */
    byte[] rateTable() {
        int len = 1;
        while (minShift + log2(len) < maxShift) len++;
        byte[] t = new byte[len + 1];
        for (int c = 0; c <= len; c++) t[c] = (byte) Math.min(maxShift, minShift + log2(c + 1));
        return t;
    }

    private static int log2(int v) {
        return 31 - Integer.numberOfLeadingZeros(v);
    }

    int[] toInts() {
        return new int[] {predictor.ordinal(), flagContext.ordinal(), stage2.ordinal(), classCount, minShift, maxShift, candidates ? 1 : 0};
    }

    static Options fromInts(int[] v) {
        return new Options(Predictor.values()[v[0]], FlagContext.values()[v[1]], Stage2.values()[v[2]], v[3], v[4], v[5], v[6] != 0);
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof Options x && java.util.Arrays.equals(toInts(), x.toInts());
    }

    @Override
    public int hashCode() {
        return java.util.Arrays.hashCode(toInts());
    }

    @Override
    public String toString() {
        return predictor + "/" + flagContext + (flagContext == FlagContext.RICH ? "(" + classCount + ")" : "") + "/" + stage2
                + "/shift" + minShift + "-" + maxShift + (candidates ? "/cand" : "");
    }
}
