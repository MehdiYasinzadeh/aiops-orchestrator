package ir.mehdiyasinzadeh.aiops.ingestion.kafka;

import ir.mehdiyasinzadeh.aiops.ingestion.model.NormalizedLogEvent;
import ir.mehdiyasinzadeh.aiops.ingestion.pipeline.LogIngestionPipeline;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;

class KafkaLogConsumerTest {

    private LogIngestionPipeline pipeline;
    private KafkaLogConsumer consumer;

    @BeforeEach
    void setUp() {
        pipeline = Mockito.mock(LogIngestionPipeline.class);
        consumer = new KafkaLogConsumer(pipeline, new ObjectMapper());
    }

    @Test
    @DisplayName("Parses standard Spring Boot JSON log payload accurately")
    void parsesJsonLogPayload() {
        String json = """
                {
                  "@timestamp": "2026-11-27T12:00:00Z",
                  "service": "payment-service",
                  "env": "production",
                  "level": "ERROR",
                  "thread": "http-nio-8080-exec-5",
                  "logger": "ir.mehdi.PaymentController",
                  "message": "Failed to process transaction",
                  "stack_trace": [
                    "java.lang.IllegalStateException: Gateway timeout",
                    "\\tat ir.mehdi.PaymentController.pay(PaymentController.java:42)"
                  ]
                }
                """;

        consumer.consume(json);

        verify(pipeline).ingest(Mockito.argThat(event ->
                event.serviceName().equals("payment-service")
                        && event.environment().equals("production")
                        && event.level().equals("ERROR")
                        && event.timestamp().equals(Instant.parse("2026-11-27T12:00:00Z"))
                        && event.stackTrace().size() == 2
                        && event.sourceChannel().equals("KAFKA")
        ));
    }

    @Test
    @DisplayName("Gracefully falls back to plain-text parsing for non-JSON log strings")
    void fallsBackToPlainText() {
        String rawText = "2026-11-27 15:00:00 ERROR [main] Connection refused to DB\njava.net.ConnectException: refused";

        NormalizedLogEvent event = consumer.parseLogMessage(rawText);

        assertEquals("ERROR", event.level());
        assertEquals("2026-11-27 15:00:00 ERROR [main] Connection refused to DB", event.message());
        assertEquals(1, event.stackTrace().size());
        assertEquals("KAFKA", event.sourceChannel());

        consumer.consume(rawText);
        verify(pipeline).ingest(any(NormalizedLogEvent.class));
    }

    @Test
    @DisplayName("Parses Spring Boot ECS structured logging (flat dotted keys)")
    void parsesEcsPayload() {
        String json = """
                {
                  "@timestamp": "2026-11-27T12:00:00Z",
                  "log.level": "ERROR",
                  "process.thread.name": "http-nio-8080-exec-1",
                  "service.name": "order-service",
                  "service.environment": "staging",
                  "log.logger": "ir.mehdi.OrderRepository",
                  "message": "Insert failed",
                  "error.stack_trace": "java.sql.SQLException: boom\\n\\tat ir.mehdi.OrderRepository.save(OrderRepository.java:10)"
                }
                """;

        consumer.consume(json);

        verify(pipeline).ingest(Mockito.argThat(event ->
                event.serviceName().equals("order-service")
                        && event.environment().equals("staging")
                        && event.level().equals("ERROR")
                        && event.threadName().equals("http-nio-8080-exec-1")
                        && event.loggerName().equals("ir.mehdi.OrderRepository")
                        && event.stackTrace().size() == 2
        ));
    }

    @Test
    @DisplayName("Parses nested ECS objects and structured exception objects")
    void parsesNestedAndObjectException() {
        String json = """
                {
                  "log": {"level": "WARN", "logger": "ir.mehdi.Foo"},
                  "service": {"name": "billing"},
                  "message": "x",
                  "exception": {
                    "class": "java.lang.NullPointerException",
                    "message": "npe here",
                    "stacktrace": ["at ir.mehdi.Foo.bar(Foo.java:1)", "at ir.mehdi.Foo.baz(Foo.java:2)"]
                  }
                }
                """;

        consumer.consume(json);

        verify(pipeline).ingest(Mockito.argThat(event ->
                event.level().equals("WARN")
                        && event.loggerName().equals("ir.mehdi.Foo")
                        && event.stackTrace().size() == 3
                        && event.stackTrace().getFirst().equals("java.lang.NullPointerException: npe here")
        ));
    }
}
