package ir.mehdiyasinzadeh.aiops.ingestion.kafka;

import ir.mehdiyasinzadeh.aiops.ingestion.model.NormalizedLogEvent;
import ir.mehdiyasinzadeh.aiops.ingestion.pipeline.LogIngestionPipeline;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Kafka consumer ingesting Spring Boot microservice logs from a configured topic.
 * Automatically parses standard structured JSON logs (Logback JSON, Spring Structured Logging)
 * and gracefully falls back to plain-text parsing when raw text lines arrive.
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "aiops.kafka.enabled", havingValue = "true", matchIfMissing = true)
public class KafkaLogConsumer {

    private final LogIngestionPipeline pipeline;
    private final ObjectMapper objectMapper;

    @KafkaListener(
            topics = "${aiops.kafka.topic:aiops.logs.raw}",
            groupId = "${spring.kafka.consumer.group-id:aiops-orchestrator-group}"
    )
    public void consume(String rawPayload) {
        if (rawPayload == null || rawPayload.isBlank()) {
            return;
        }
        NormalizedLogEvent event = parseLogMessage(rawPayload);
        pipeline.ingest(event);
    }

    public NormalizedLogEvent parseLogMessage(String rawPayload) {
        String trimmed = rawPayload.trim();
        if (trimmed.startsWith("{") && trimmed.endsWith("}")) {
            try {
                JsonNode root = objectMapper.readTree(trimmed);
                if (root != null && root.isObject()) {
                    return fromJson(root);
                }
            } catch (Exception ex) {
                log.debug("Failed to parse Kafka message as JSON, falling back to plain text: {}", ex.getMessage());
            }
        }
        return fromPlainText(trimmed);
    }

    private NormalizedLogEvent fromJson(JsonNode root) {
        Instant timestamp = parseTimestamp(firstNode(root, "@timestamp", "timestamp", "time", "timestamp_epoch_ms"));
        String service = firstText(root, "service", "serviceName", "service_name", "service.name", "application", "app");
        String env = firstText(root, "env", "environment", "service.environment");
        String level = firstText(root, "level", "log_level", "log.level", "severity");
        String thread = firstText(root, "thread", "thread_name", "threadName", "process.thread.name");
        String logger = firstText(root, "logger", "logger_name", "loggerName", "log.logger");
        String message = firstText(root, "message", "msg", "log");
        List<String> stackTrace = parseStackTrace(firstNode(root, "stack_trace", "stackTrace", "error.stack_trace",
                "exception", "throwable"));

        return new NormalizedLogEvent(
                timestamp,
                service,
                env,
                level,
                thread,
                logger,
                message != null ? message : root.toString(),
                stackTrace,
                "KAFKA"
        );
    }

    private NormalizedLogEvent fromPlainText(String text) {
        String level = "INFO";
        String upper = text.toUpperCase();
        if (upper.contains("ERROR") || upper.contains("EXCEPTION") || upper.contains("FATAL")) {
            level = "ERROR";
        } else if (upper.contains("WARN")) {
            level = "WARN";
        } else if (upper.contains("DEBUG")) {
            level = "DEBUG";
        }

        List<String> lines = Arrays.asList(text.split("\\R"));
        String firstLine = lines.getFirst();
        List<String> stack = lines.size() > 1 ? lines.subList(1, lines.size()) : List.of();

        return new NormalizedLogEvent(
                Instant.now(),
                "unknown-service",
                "default",
                level,
                "unknown",
                "",
                firstLine,
                stack,
                "KAFKA"
        );
    }

    private JsonNode firstNode(JsonNode root, String... keys) {
        for (String key : keys) {
            // Flat key first (ECS "log.level" is emitted as a literal dotted key), then nested path
            JsonNode node = root.get(key);
            if ((node == null || node.isNull()) && key.indexOf('.') > 0) {
                node = root;
                for (String part : key.split("\\.")) {
                    node = node.get(part);
                    if (node == null) {
                        break;
                    }
                }
            }
            if (node != null && !node.isNull()) {
                return node;
            }
        }
        return null;
    }

    private String firstText(JsonNode root, String... keys) {
        JsonNode node = firstNode(root, keys);
        if (node == null) {
            return null;
        }
        String val = node.asText(null);
        return (val != null && !val.isBlank()) ? val : null;
    }

    private Instant parseTimestamp(JsonNode node) {
        if (node == null) {
            return Instant.now();
        }
        if (node.isNumber()) {
            long val = node.asLong();
            // Heuristic: if seconds-scale (< 10^11), convert from seconds; else millis
            return val < 100_000_000_000L ? Instant.ofEpochSecond(val) : Instant.ofEpochMilli(val);
        }
        String text = node.asText("");
        if (!text.isBlank()) {
            try {
                return Instant.parse(text);
            } catch (Exception ignored) {
                try {
                    return Instant.ofEpochMilli(Long.parseLong(text));
                } catch (Exception ignoredAgain) {
                    return Instant.now();
                }
            }
        }
        return Instant.now();
    }

    private List<String> parseStackTrace(JsonNode node) {
        if (node == null) {
            return List.of();
        }
        List<String> result = new ArrayList<>();
        if (node.isArray()) {
            for (JsonNode item : node) {
                String line = item.isString() ? item.asText("") : item.toString();
                if (!line.isBlank()) {
                    result.add(line);
                }
            }
        } else if (node.isString()) {
            String raw = node.asText("");
            if (!raw.isBlank()) {
                result.addAll(Arrays.asList(raw.split("\\R")));
            }
        } else if (node.isObject()) {
            // Structured exception object, e.g. {"class": "...", "message": "...", "stacktrace": "..."|[...]}
            String type = firstText(node, "class", "exception_class", "type", "error.type");
            String msg = firstText(node, "message", "exception_message");
            if (type != null) {
                result.add(msg != null ? type + ": " + msg : type);
            } else if (msg != null) {
                result.add(msg);
            }
            JsonNode frames = firstNode(node, "stacktrace", "stackTrace", "stack_trace", "frames");
            if (frames != null && !frames.isObject()) {
                result.addAll(parseStackTrace(frames));
            }
        }
        return result;
    }
}
