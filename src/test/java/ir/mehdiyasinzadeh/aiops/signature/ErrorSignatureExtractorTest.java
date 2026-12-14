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
        assertEquals("ErrorLog@unknown: something went wrong", extractor.extract(event("", "something went wrong")));
        assertTrue(extractor.extract(event("a".repeat(500), "x")).length() <= ErrorSignatureExtractor.MAX_LENGTH);
    }

    @Test
    @DisplayName("Same failure from different requests yields the same signature")
    void stableAcrossMessages() {
        var a = event("l", "Order 1 failed", "java.lang.NullPointerException: a", "\tat ir.mehdi.Foo.bar(Foo.java:1)");
        var b = event("l", "Order 2 failed", "java.lang.NullPointerException: b", "\tat ir.mehdi.Foo.bar(Foo.java:9)");
        assertEquals(extractor.extract(a), extractor.extract(b));
    }

    @Test
    @DisplayName("Errors without an exception are told apart by their message, ignoring variable parts")
    void messageDistinguishesPlainErrors() {
        String timeout = extractor.extract(event("a.Bank", "Timeout for order 1234 at http://10.0.0.1:80/pay"));
        assertEquals(timeout, extractor.extract(event("a.Bank", "Timeout for order 98 at http://10.0.0.2/pay")));
        assertEquals("ErrorLog@Bank: Timeout for order N at <url>", timeout);
        assertEquals("ErrorLog@Bank: N Gateway Time-out", extractor.extract(event("a.Bank", "504 Gateway Time-out")));
    }

    @Test
    @DisplayName("Source prefixes are dropped and the word 'Error' is not an exception")
    void plainErrorWording() {
        var e = event("", "Bank.java (a.b.Bank:104) Error while calling bank");
        assertEquals("ErrorLog@unknown: Error while calling bank", extractor.extract(e));
    }

    @Test
    @DisplayName("A 'Caused by' line that is not a class name is ignored")
    void driverCausedByLine() {
        var e = event("x.Y", "failed", "org.hibernate.exception.DataException: could not extract",
                "\tat ir.mehdi.Repo.find(Repo.java:1)", "Caused by: Error : 1427, Position : 0");
        assertEquals("DataException@Repo.find", extractor.extract(e));
    }

    @Test
    @DisplayName("When the message is only a source prefix, the following line names the error")
    void textOnTheNextLine() {
        var e = event("", "Bank.java (a.b.Bank:105)", "I/O error on POST request: 503");
        assertEquals("ErrorLog@unknown: I/O error on POST request: N", extractor.extract(e));
    }
}
