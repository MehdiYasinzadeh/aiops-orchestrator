package ir.mehdiyasinzadeh.aiops.ingestion.otlp;

import com.google.protobuf.InvalidProtocolBufferException;
import io.opentelemetry.proto.collector.logs.v1.ExportLogsServiceRequest;
import io.opentelemetry.proto.common.v1.KeyValue;
import io.opentelemetry.proto.logs.v1.LogRecord;
import io.opentelemetry.proto.logs.v1.ResourceLogs;
import io.opentelemetry.proto.logs.v1.ScopeLogs;
import ir.mehdiyasinzadeh.aiops.ingestion.model.NormalizedLogEvent;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Parses official OpenTelemetry OTLP log payloads (both Protobuf and JSON encodings)
 * into unified NormalizedLogEvent instances.
 */
@Component
@RequiredArgsConstructor
public class OtlpLogParser {

    private final ObjectMapper objectMapper;

    public List<NormalizedLogEvent> parseProtobuf(byte[] bytes) throws InvalidProtocolBufferException {
        ExportLogsServiceRequest request = ExportLogsServiceRequest.parseFrom(bytes);
        List<NormalizedLogEvent> events = new ArrayList<>();

        for (ResourceLogs resourceLogs : request.getResourceLogsList()) {
            Map<String, String> resourceAttrs = extractProtoAttributes(resourceLogs.getResource().getAttributesList());
            String service = resourceAttrs.getOrDefault("service.name", "unknown-service");
            String env = resourceAttrs.getOrDefault("deployment.environment.name",
                    resourceAttrs.getOrDefault("deployment.environment", "default"));

            for (ScopeLogs scopeLogs : resourceLogs.getScopeLogsList()) {
                String scopeLogger = scopeLogs.getScope().getName();

                for (LogRecord record : scopeLogs.getLogRecordsList()) {
                    Map<String, String> logAttrs = extractProtoAttributes(record.getAttributesList());
                    Instant timestamp = nanosToInstant(record.getTimeUnixNano() > 0
                            ? record.getTimeUnixNano()
                            : record.getObservedTimeUnixNano());

                    String level = !record.getSeverityText().isBlank()
                            ? record.getSeverityText()
                            : mapSeverityNumber(record.getSeverityNumberValue());

                    String thread = logAttrs.getOrDefault("thread.name", "unknown");
                    String logger = logAttrs.getOrDefault("logger.name", scopeLogger);
                    String message = record.getBody().hasStringValue()
                            ? record.getBody().getStringValue()
                            : record.getBody().toString();
                    List<String> stackTrace = splitStackTrace(logAttrs.get("exception.stacktrace"));

                    events.add(new NormalizedLogEvent(
                            timestamp, service, env, level, thread, logger, message, stackTrace, "OTLP"
                    ));
                }
            }
        }
        return events;
    }

    public List<NormalizedLogEvent> parseJson(String jsonBody) {
        JsonNode root = objectMapper.readTree(jsonBody);
        List<NormalizedLogEvent> events = new ArrayList<>();
        JsonNode resourceLogsArray = root.get("resourceLogs");
        if (resourceLogsArray == null || !resourceLogsArray.isArray()) {
            return events;
        }

        for (JsonNode resourceLogs : resourceLogsArray) {
            Map<String, String> resourceAttrs = extractJsonAttributes(resourceLogs.path("resource").path("attributes"));
            String service = resourceAttrs.getOrDefault("service.name", "unknown-service");
            String env = resourceAttrs.getOrDefault("deployment.environment.name",
                    resourceAttrs.getOrDefault("deployment.environment", "default"));

            JsonNode scopeLogsArray = resourceLogs.get("scopeLogs");
            if (scopeLogsArray == null || !scopeLogsArray.isArray()) {
                continue;
            }

            for (JsonNode scopeLogs : scopeLogsArray) {
                String scopeLogger = scopeLogs.path("scope").path("name").asText("");
                JsonNode logRecords = scopeLogs.get("logRecords");
                if (logRecords == null || !logRecords.isArray()) {
                    continue;
                }

                for (JsonNode record : logRecords) {
                    Map<String, String> logAttrs = extractJsonAttributes(record.get("attributes"));
                    long nanos = parseNanoTimestamp(record);
                    Instant timestamp = nanosToInstant(nanos);

                    String severityText = record.path("severityText").asText("");
                    int severityNumber = record.path("severityNumber").asInt(0);
                    String level = !severityText.isBlank() ? severityText : mapSeverityNumber(severityNumber);

                    String thread = logAttrs.getOrDefault("thread.name", "unknown");
                    String logger = logAttrs.getOrDefault("logger.name", scopeLogger);
                    String message = extractJsonBodyString(record.get("body"));
                    List<String> stackTrace = splitStackTrace(logAttrs.get("exception.stacktrace"));

                    events.add(new NormalizedLogEvent(
                            timestamp, service, env, level, thread, logger, message, stackTrace, "OTLP"
                    ));
                }
            }
        }
        return events;
    }

    private Map<String, String> extractProtoAttributes(List<KeyValue> attributes) {
        Map<String, String> map = new HashMap<>();
        for (KeyValue kv : attributes) {
            String value = kv.getValue().hasStringValue()
                    ? kv.getValue().getStringValue()
                    : kv.getValue().toString();
            map.put(kv.getKey(), value);
        }
        return map;
    }

    private Map<String, String> extractJsonAttributes(JsonNode attributesNode) {
        Map<String, String> map = new HashMap<>();
        if (attributesNode == null || !attributesNode.isArray()) {
            return map;
        }
        for (JsonNode kv : attributesNode) {
            String key = kv.path("key").asText("");
            if (key.isBlank()) {
                continue;
            }
            JsonNode valNode = kv.path("value");
            String value = extractJsonBodyString(valNode);
            map.put(key, value);
        }
        return map;
    }

    private String extractJsonBodyString(JsonNode valueNode) {
        if (valueNode == null || valueNode.isMissingNode() || valueNode.isNull()) {
            return "";
        }
        if (valueNode.has("stringValue")) {
            return valueNode.get("stringValue").asText("");
        }
        if (valueNode.has("intValue")) {
            return valueNode.get("intValue").asText("");
        }
        if (valueNode.has("boolValue")) {
            return valueNode.get("boolValue").asText("");
        }
        if (valueNode.has("doubleValue")) {
            return valueNode.get("doubleValue").asText("");
        }
        return valueNode.asText("");
    }

    private long parseNanoTimestamp(JsonNode record) {
        String raw = record.path("timeUnixNano").asText("");
        if (raw.isBlank()) {
            raw = record.path("observedTimeUnixNano").asText("");
        }
        if (raw.isBlank()) {
            return 0L;
        }
        try {
            return Long.parseLong(raw);
        } catch (NumberFormatException ex) {
            return 0L;
        }
    }

    private Instant nanosToInstant(long epochNanos) {
        if (epochNanos <= 0L) {
            return Instant.now();
        }
        long seconds = epochNanos / 1_000_000_000L;
        long nanoAdjustment = epochNanos % 1_000_000_000L;
        return Instant.ofEpochSecond(seconds, nanoAdjustment);
    }

    private String mapSeverityNumber(int severityNumber) {
        if (severityNumber >= 17) {
            return "ERROR";
        }
        if (severityNumber >= 13) {
            return "WARN";
        }
        if (severityNumber >= 9) {
            return "INFO";
        }
        if (severityNumber >= 5) {
            return "DEBUG";
        }
        return severityNumber > 0 ? "TRACE" : "INFO";
    }

    private List<String> splitStackTrace(String rawStackTrace) {
        if (rawStackTrace == null || rawStackTrace.isBlank()) {
            return List.of();
        }
        return Arrays.asList(rawStackTrace.split("\\R"));
    }
}
