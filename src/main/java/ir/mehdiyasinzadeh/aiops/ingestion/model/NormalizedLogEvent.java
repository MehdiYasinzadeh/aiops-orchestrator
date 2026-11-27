package ir.mehdiyasinzadeh.aiops.ingestion.model;

import java.time.Instant;
import java.util.List;

/**
 * Unified internal log representation normalized from any ingress channel (Kafka, gRPC, etc.).
 */
public record NormalizedLogEvent(
        Instant timestamp,
        String serviceName,
        String environment,
        String level,
        String threadName,
        String loggerName,
        String message,
        List<String> stackTrace,
        String sourceChannel
) {
    public NormalizedLogEvent {
        timestamp = timestamp != null ? timestamp : Instant.now();
        serviceName = (serviceName != null && !serviceName.isBlank()) ? serviceName.trim() : "unknown-service";
        environment = (environment != null && !environment.isBlank()) ? environment.trim() : "default";
        level = (level != null && !level.isBlank()) ? level.trim().toUpperCase() : "INFO";
        threadName = threadName != null ? threadName : "unknown";
        loggerName = loggerName != null ? loggerName : "";
        message = message != null ? message : "";
        stackTrace = stackTrace != null ? List.copyOf(stackTrace) : List.of();
        sourceChannel = sourceChannel != null ? sourceChannel : "UNKNOWN";
    }

    /**
     * Formats the event into a readable single-entry log line (with stack trace if present) for Loki storage.
     */
    public String toFormattedLogLine() {
        StringBuilder sb = new StringBuilder();
        sb.append("[").append(level).append("] ");
        if (!threadName.isBlank() && !"unknown".equals(threadName)) {
            sb.append("[").append(threadName).append("] ");
        }
        if (!loggerName.isBlank()) {
            sb.append(loggerName).append(" - ");
        }
        sb.append(message);
        if (!stackTrace.isEmpty()) {
            for (String line : stackTrace) {
                sb.append("\n").append(line);
            }
        }
        return sb.toString();
    }
}
