package ir.mehdiyasinzadeh.aiops.ingestion.loki;

import ir.mehdiyasinzadeh.aiops.ingestion.model.NormalizedLogEvent;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

class SmartLabelExtractorTest {

    private final SmartLabelExtractor extractor = new SmartLabelExtractor();

    @Test
    @DisplayName("Detects SQL category from SQLException and Hibernate messages")
    void detectsSqlCategory() {
        var event = new NormalizedLogEvent(
                Instant.now(),
                "Order-Service",
                "Prod",
                "error",
                "http-nio-8080-exec-1",
                "org.hibernate.engine.jdbc.spi.SqlExceptionHelper",
                "SQL Error: 0, SQLState: 42601 - syntax error at or near SELECT",
                List.of("java.sql.SQLException: syntax error"),
                "KAFKA"
        );

        Map<String, String> labels = extractor.extractLabels(event);
        assertEquals("order-service", labels.get("service"));
        assertEquals("prod", labels.get("env"));
        assertEquals("ERROR", labels.get("level"));
        assertEquals("sql", labels.get("category"));
    }

    @Test
    @DisplayName("Detects database pool category from HikariCP errors")
    void detectsDatabaseCategory() {
        var event = new NormalizedLogEvent(
                Instant.now(),
                "payment-api",
                "staging",
                "ERROR",
                "main",
                "com.zaxxer.hikari.pool.HikariPool",
                "HikariPool-1 - Connection is not available, request timed out after 30000ms",
                List.of(),
                "GRPC"
        );

        Map<String, String> labels = extractor.extractLabels(event);
        assertEquals("database", labels.get("category"));
    }

    @Test
    @DisplayName("Detects auth category from JWT / security errors")
    void detectsAuthCategory() {
        var event = new NormalizedLogEvent(
                Instant.now(),
                "auth-gateway",
                "prod",
                "WARN",
                "worker-1",
                "org.springframework.security.web.FilterChainProxy",
                "JWT token expired for subject user-123",
                List.of(),
                "KAFKA"
        );

        Map<String, String> labels = extractor.extractLabels(event);
        assertEquals("auth", labels.get("category"));
        assertEquals("WARN", labels.get("level"));
    }

    @Test
    @DisplayName("Detects network category from ConnectException / SocketTimeout")
    void detectsNetworkCategory() {
        var event = new NormalizedLogEvent(
                Instant.now(),
                "billing-svc",
                "prod",
                "ERROR",
                "vt-1",
                "org.springframework.web.client.RestClient",
                "I/O error on POST request: Connection refused",
                List.of("java.net.ConnectException: Connection refused"),
                "GRPC"
        );

        Map<String, String> labels = extractor.extractLabels(event);
        assertEquals("network", labels.get("category"));
    }

    @Test
    @DisplayName("Defaults to general category for standard informational logs")
    void defaultsToGeneralCategory() {
        var event = new NormalizedLogEvent(
                Instant.now(),
                "inventory-svc",
                "dev",
                "INFO",
                "main",
                "ir.mehdiyasinzadeh.aiops.Startup",
                "Application started successfully in 1.4 seconds",
                List.of(),
                "KAFKA"
        );

        Map<String, String> labels = extractor.extractLabels(event);
        assertEquals("general", labels.get("category"));
        assertEquals("INFO", labels.get("level"));
    }

    @Test
    @DisplayName("Caps label length and distinct services to protect Loki cardinality")
    void capsLabelCardinality() {
        var extractor = new SmartLabelExtractor();
        org.springframework.test.util.ReflectionTestUtils.setField(extractor, "maxServices", 2);

        String longName = "x".repeat(500);
        var longEvent = new NormalizedLogEvent(Instant.now(), longName, "prod", "INFO", "t", "L", "m", List.of(), "KAFKA");
        assertEquals(64, extractor.extractLabels(longEvent).get("service").length());

        for (String svc : List.of("svc-b", "svc-c", "svc-d")) {
            var e = new NormalizedLogEvent(Instant.now(), svc, "prod", "INFO", "t", "L", "m", List.of(), "KAFKA");
            String label = extractor.extractLabels(e).get("service");
            // slot 1 was taken by the long name, slot 2 by svc-b; everything after collapses
            assertEquals(svc.equals("svc-b") ? "svc-b" : "other", label);
        }
    }
}
