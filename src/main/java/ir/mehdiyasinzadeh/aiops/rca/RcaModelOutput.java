package ir.mehdiyasinzadeh.aiops.rca;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * The JSON object the model must answer with (flat on purpose: small local models are
 * more reliable with flat schemas).
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record RcaModelOutput(
        @JsonProperty("status") RcaStatus status,
        @JsonProperty("root_cause") String rootCause,
        @JsonProperty("remediation") String remediation,
        @JsonProperty("more_logs_direction") Direction moreLogsDirection,
        @JsonProperty("more_logs_count") Integer moreLogsCount,
        @JsonProperty("more_logs_reason") String moreLogsReason) {

    public enum Direction { BEFORE, AFTER, BOTH }
}
