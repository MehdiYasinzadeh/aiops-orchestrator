package ir.mehdiyasinzadeh.aiops.rca;

public record RcaResult(Outcome outcome, String rootCause, String remediation, int turns) {

    public enum Outcome {
        DIAGNOSED,
        /** The model kept asking for more context than allowed, or never produced a valid answer. */
        INCONCLUSIVE
    }
}
