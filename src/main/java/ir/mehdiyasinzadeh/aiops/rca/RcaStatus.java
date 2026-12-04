package ir.mehdiyasinzadeh.aiops.rca;

public enum RcaStatus {
    /** The model found a root cause. */
    DIAGNOSED,
    /** The model needs more surrounding log lines to decide. */
    NEED_MORE_LOGS
}
