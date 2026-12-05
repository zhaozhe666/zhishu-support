package com.zhishu.support.knowledge.embedding.cache;

/** Identical numerical checks for fresh HTTP vectors and decoded cache vectors. */
public final class VectorValidation {
    private VectorValidation() {}

    public static void validate(float[] vector, int dimensions) {
        if (vector == null || vector.length != dimensions) throw invalid();
        double normSquared = 0;
        for (float value : vector) {
            if (!Float.isFinite(value)) throw invalid();
            normSquared += (double) value * value;
        }
        if (normSquared < Float.MIN_NORMAL || normSquared >= Float.MAX_VALUE) throw invalid();
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("Invalid query vector");
    }
}
