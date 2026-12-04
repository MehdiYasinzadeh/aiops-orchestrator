package ir.mehdiyasinzadeh.aiops.ingestion.loki;

import ir.mehdiyasinzadeh.aiops.ingestion.model.NormalizedLogEvent;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Extracts low-cardinality labels from log events for efficient Grafana Loki indexing.
 * Enables fast LogQL filtering by service, environment, level, and error category
 * (e.g., sql, database, network, auth, memory).
 */
@Component
public class SmartLabelExtractor {

    static final int MAX_LABEL_VALUE_LENGTH = 64;
    static final String OVERFLOW_VALUE = "other";

    // Untrusted input must not be able to explode Loki's stream cardinality.
    @Value("${aiops.loki.max-services:200}")
    private int maxServices = 200;
    @Value("${aiops.loki.max-environments:50}")
    private int maxEnvironments = 50;

    private final Set<String> knownServices = ConcurrentHashMap.newKeySet();
    private final Set<String> knownEnvironments = ConcurrentHashMap.newKeySet();

    public Map<String, String> extractLabels(NormalizedLogEvent event) {
        Map<String, String> labels = new LinkedHashMap<>();
        labels.put("service", bounded(sanitizeLabelValue(event.serviceName(), "unknown-service"), knownServices, maxServices));
        labels.put("env", bounded(sanitizeLabelValue(event.environment(), "default"), knownEnvironments, maxEnvironments));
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
        String clean = value.trim().toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_\\-.]", "_");
        return clean.length() > MAX_LABEL_VALUE_LENGTH ? clean.substring(0, MAX_LABEL_VALUE_LENGTH) : clean;
    }

    /** Admits a value only while fewer than {@code limit} distinct values are known; others collapse to "other". */
    private String bounded(String value, Set<String> known, int limit) {
        if (known.contains(value)) {
            return value;
        }
        synchronized (known) {
            if (known.contains(value)) {
                return value;
            }
            if (known.size() < limit) {
                known.add(value);
                return value;
            }
        }
        return OVERFLOW_VALUE;
    }
}
