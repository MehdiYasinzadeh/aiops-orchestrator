package ir.mehdiyasinzadeh.aiops.rca;

import ir.mehdiyasinzadeh.aiops.ingestion.model.NormalizedLogEvent;

/** A new incident waiting for root-cause analysis. {@code sequence} locates the event in the context buffer. */
public record RcaRequest(String serviceName, String signature, long sequence, NormalizedLogEvent event) {
}
