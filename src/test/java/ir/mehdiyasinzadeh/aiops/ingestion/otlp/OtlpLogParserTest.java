package ir.mehdiyasinzadeh.aiops.ingestion.otlp;

import io.opentelemetry.proto.collector.logs.v1.ExportLogsServiceRequest;
import io.opentelemetry.proto.common.v1.AnyValue;
import io.opentelemetry.proto.common.v1.InstrumentationScope;
import io.opentelemetry.proto.common.v1.KeyValue;
import io.opentelemetry.proto.logs.v1.LogRecord;
import io.opentelemetry.proto.logs.v1.ResourceLogs;
import io.opentelemetry.proto.logs.v1.ScopeLogs;
import io.opentelemetry.proto.resource.v1.Resource;
import ir.mehdiyasinzadeh.aiops.ingestion.model.NormalizedLogEvent;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class OtlpLogParserTest {

    private final OtlpLogParser parser = new OtlpLogParser(new ObjectMapper());

    @Test
    @DisplayName("Parses official OTLP Protobuf ExportLogsServiceRequest")
    void parsesOtlpProtobuf() throws Exception {
        ExportLogsServiceRequest request = ExportLogsServiceRequest.newBuilder()
                .addResourceLogs(ResourceLogs.newBuilder()
                        .setResource(Resource.newBuilder()
                                .addAttributes(KeyValue.newBuilder()
                                        .setKey("service.name")
                                        .setValue(AnyValue.newBuilder().setStringValue("order-service"))
                                        .build())
                                .addAttributes(KeyValue.newBuilder()
                                        .setKey("deployment.environment.name")
                                        .setValue(AnyValue.newBuilder().setStringValue("prod"))
                                        .build())
                                .build())
                        .addScopeLogs(ScopeLogs.newBuilder()
                                .setScope(InstrumentationScope.newBuilder().setName("ir.mehdi.OrderController").build())
                                .addLogRecords(LogRecord.newBuilder()
                                        .setTimeUnixNano(1_700_000_000_000_000_000L)
                                        .setSeverityText("ERROR")
                                        .setBody(AnyValue.newBuilder().setStringValue("Payment failed"))
                                        .addAttributes(KeyValue.newBuilder()
                                                .setKey("thread.name")
                                                .setValue(AnyValue.newBuilder().setStringValue("vt-1"))
                                                .build())
                                        .addAttributes(KeyValue.newBuilder()
                                                .setKey("exception.stacktrace")
                                                .setValue(AnyValue.newBuilder().setStringValue("java.sql.SQLException: timeout\n\tat line 10"))
                                                .build())
                                        .build())
                                .build())
                        .build())
                .build();

        List<NormalizedLogEvent> events = parser.parseProtobuf(request.toByteArray());
        assertEquals(1, events.size());

        NormalizedLogEvent event = events.getFirst();
        assertEquals("order-service", event.serviceName());
        assertEquals("prod", event.environment());
        assertEquals("ERROR", event.level());
        assertEquals("vt-1", event.threadName());
        assertEquals("ir.mehdi.OrderController", event.loggerName());
        assertEquals("Payment failed", event.message());
        assertEquals(2, event.stackTrace().size());
        assertEquals("OTLP", event.sourceChannel());
    }

    @Test
    @DisplayName("Parses official OTLP JSON log payload")
    void parsesOtlpJson() {
        String json = """
                {
                  "resourceLogs": [
                    {
                      "resource": {
                        "attributes": [
                          { "key": "service.name", "value": { "stringValue": "inventory-api" } },
                          { "key": "deployment.environment", "value": { "stringValue": "staging" } }
                        ]
                      },
                      "scopeLogs": [
                        {
                          "scope": { "name": "ir.mehdi.InventoryService" },
                          "logRecords": [
                            {
                              "timeUnixNano": "1700000000123000000",
                              "severityNumber": 17,
                              "body": { "stringValue": "Stock update deadlock detected" },
                              "attributes": [
                                { "key": "thread.name", "value": { "stringValue": "http-nio-8080-exec-3" } }
                              ]
                            }
                          ]
                        }
                      ]
                    }
                  ]
                }
                """;

        List<NormalizedLogEvent> events = parser.parseJson(json);
        assertEquals(1, events.size());

        NormalizedLogEvent event = events.getFirst();
        assertEquals("inventory-api", event.serviceName());
        assertEquals("staging", event.environment());
        assertEquals("ERROR", event.level());
        assertEquals("http-nio-8080-exec-3", event.threadName());
        assertEquals("Stock update deadlock detected", event.message());
        assertEquals("OTLP", event.sourceChannel());
    }
}
