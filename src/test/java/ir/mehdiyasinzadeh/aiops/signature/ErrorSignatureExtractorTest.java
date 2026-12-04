package ir.mehdiyasinzadeh.aiops.signature;

import ir.mehdiyasinzadeh.aiops.ingestion.model.NormalizedLogEvent;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ErrorSignatureExtractorTest {

    private final ErrorSignatureExtractor extractor = new ErrorSignatureExtractor();

    private static NormalizedLogEvent event(String logger, String message, String... stack) {
        return new NormalizedLogEvent(Instant.now(), "svc", "prod", "ERROR", "t", logger, message, List.of(stack), "TEST");
    }

    @Test
    @DisplayName("Uses the deepest 'Caused by' and the first application frame")
    void rootCauseAndAppFrame() {
        var e = event("ir.mehdi.OrderRepository", "Failed to save",
                "org.springframework.dao.DataAccessResourceFailureException: could not execute statement",
                "\tat org.springframework.orm.jpa.vendor.HibernateJpaDialect.translate(HibernateJpaDialect.java:100)",
                "\tat ir.mehdi.order.OrderRepository.save(OrderRepository.java:42)",
                "Caused by: java.sql.SQLException: syntax error at or near WHERE",
                "\tat org.postgresql.core.v3.QueryExecutorImpl.execute(QueryExecutorImpl.java:1)");
        assertEquals("SQLException@OrderRepository.save", extractor.extract(e));
    }

    @Test
    @DisplayName("Falls back to the first frame when only framework frames exist")
    void onlyFrameworkFrames() {
        var e = event("x.Y", "boom", "java.lang.IllegalStateException: no",
                "\tat org.springframework.web.Servlet.service(Servlet.java:1)");
        assertEquals("IllegalStateException@Servlet.service", extractor.extract(e));
    }

    @Test
    @DisplayName("Without a stack trace: exception from the message and logger as location")
    void messageOnly() {
        var e = event("ir.mehdi.PaymentClient", "Call failed with java.net.SocketTimeoutException: Read timed out");
        assertEquals("SocketTimeoutException@PaymentClient", extractor.extract(e));
    }

    @Test
    @DisplayName("Generic fallback when nothing identifies the error; always bounded")
    void genericAndBounded() {
        assertEquals("ErrorLog@unknown", extractor.extract(event("", "something went wrong")));
        assertTrue(extractor.extract(event("a".repeat(500), "x")).length() <= ErrorSignatureExtractor.MAX_LENGTH);
    }

    @Test
    @DisplayName("Same failure from different requests yields the same signature")
    void stableAcrossMessages() {
        var a = event("l", "Order 1 failed", "java.lang.NullPointerException: a", "\tat ir.mehdi.Foo.bar(Foo.java:1)");
        var b = event("l", "Order 2 failed", "java.lang.NullPointerException: b", "\tat ir.mehdi.Foo.bar(Foo.java:9)");
        assertEquals(extractor.extract(a), extractor.extract(b));
    }
}
