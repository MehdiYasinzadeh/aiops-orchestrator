package ir.mehdiyasinzadeh.aiops.ingestion.loki;

import ir.mehdiyasinzadeh.aiops.ingestion.model.NormalizedLogEvent;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;

import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class LokiBatchWriterTest {

    @Test
    @DisplayName("Groups log events with identical labels into unified Loki streams")
    void groupsEventsIntoLokiStreams() {
        var writer = new LokiBatchWriter(
                new SmartLabelExtractor(),
                RestClient.builder(),
                "http://localhost:3100",
                false,
                100,
                1000
        );

        Instant t1 = Instant.ofEpochSecond(1700000000L, 123000000L);
        Instant t2 = Instant.ofEpochSecond(1700000001L, 456000000L);

        var event1 = new NormalizedLogEvent(t1, "order-svc", "prod", "ERROR", "t1", "SqlHelper", "SQLException: syntax error", List.of(), "KAFKA");
        var event2 = new NormalizedLogEvent(t2, "order-svc", "prod", "ERROR", "t2", "SqlHelper", "SQLException: constraint error", List.of(), "GRPC");
        var event3 = new NormalizedLogEvent(t2, "order-svc", "prod", "INFO", "t3", "OrderController", "Order created", List.of(), "KAFKA");

        LokiBatchWriter.LokiPushPayload payload = writer.buildLokiPayload(List.of(event1, event2, event3));

        // event1 & event2 share (order-svc, prod, ERROR, sql) -> 1 stream with 2 entries
        // event3 has (order-svc, prod, INFO, general) -> 1 stream with 1 entry
        assertEquals(2, payload.streams().size());
        assertEquals(2, payload.streams().get(0).values().size());
        assertEquals("1700000000123000000", payload.streams().get(0).values().get(0).get(0));
        assertEquals(1, payload.streams().get(1).values().size());
    }
}
