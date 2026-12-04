package ir.mehdiyasinzadeh.aiops.detector;

/** Outcome of classifying one window of log lines. */
public record DetectionResult(boolean error, double confidence, String rule, Source source) {

    public enum Source {
        /** Answered by the layer-1 detector over gRPC. */
        DETECTOR,
        /** Detector unavailable (down, slow, disabled): answered by the local rule filter. */
        FALLBACK
    }
}
