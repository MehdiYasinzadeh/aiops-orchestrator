package ir.mehdiyasinzadeh.aiops.ingestion.loki;

import ir.mehdiyasinzadeh.aiops.ingestion.model.NormalizedLogEvent;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Extracts low-cardinality labels from log events for efficient Grafana Loki indexing.
 * Enables fast LogQL filtering by service, environment, level, and error category
 * (e.g., sql, database, network, auth, memory).
 */
@Component
public class SmartLabelExtractor {

    public Map<String, String> extractLabels(NormalizedLogEvent event) {
        Map<String, String> labels = new LinkedHashMap<>();
        labels.put("service", sanitizeLabelValue(event.serviceName(), "unknown-service"));
        labels.put("env", sanitizeLabelValue(event.environment(), "default"));
        labels.put("level", normalizeLevel(event.level()));
        labels.put("category", detectCategory(event));
        return labels;
    }

    public String detectCategory(NormalizedLogEvent event) {
        StringBuilder corpus = new StringBuilder();
        if (event.loggerName() != null) {
            corpus.append(event.loggerName()).append(' ');
        }
        if (event.message() != null) {
            corpus.append(event.message()).append(' ');
        }
        if (event.stackTrace() != null && !event.stackTrace().isEmpty()) {
            // Inspect top stack trace lines for fast classification
            int limit = Math.min(event.stackTrace().size(), 10);
            for (int i = 0; i < limit; i++) {
                corpus.append(event.stackTrace().get(i)).append(' ');
            }
        }

        String text = corpus.toString().toLowerCase(Locale.ROOT);

        if (containsAny(text, "sqlexception", "syntax error at or near", "jdbc", "hibernate", "jpa", "constraintviolation", "deadlock", "querytimeout")) {
            return "sql";
        }
        if (containsAny(text, "hikari", "connection pool", "datasource", "postgresql", "psql", "database", "unable to acquire jdbc connection")) {
            return "database";
        }
        if (containsAny(text, "outofmemoryerror", "gc overhead", "heap space", "metaspace", "stackoverflowerror")) {
            return "memory";
        }
        if (containsAny(text, "unauthorized", "forbidden", "accessdenied", "jwt", "token expired", "authentication", "securitycontext", "badcredentials")) {
            return "auth";
        }
        if (containsAny(text, "connectexception", "sockettimeout", "unknownhost", "connection refused", "read timed out", "ssl", "httpstatus", "webclient", "restclient")) {
            return "network";
        }

        return "general";
    }

    private boolean containsAny(String text, String... keywords) {
        for (String keyword : keywords) {
            if (text.contains(keyword)) {
                return true;
            }
        }
        return false;
    }

    private String normalizeLevel(String level) {
        if (level == null || level.isBlank()) {
            return "INFO";
        }
        String upper = level.trim().toUpperCase(Locale.ROOT);
        return switch (upper) {
            case "ERROR", "FATAL", "SEVERE" -> "ERROR";
            case "WARN", "WARNING" -> "WARN";
            case "DEBUG" -> "DEBUG";
            case "TRACE" -> "TRACE";
            default -> "INFO";
        };
    }

    private String sanitizeLabelValue(String value, String fallback) {
        if (value == null || value.isBlank()) {
            return fallback;
        }
        return value.trim().toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_\\-.]", "_");
    }
}
