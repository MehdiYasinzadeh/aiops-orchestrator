package ir.mehdiyasinzadeh.aiops.ingestion.otlp;

import io.opentelemetry.proto.collector.logs.v1.ExportLogsServiceResponse;
import ir.mehdiyasinzadeh.aiops.ingestion.model.NormalizedLogEvent;
import ir.mehdiyasinzadeh.aiops.ingestion.pipeline.LogIngestionPipeline;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * Standard OpenTelemetry OTLP/HTTP Logs receiver endpoint (/v1/logs).
 * Supports both Protobuf (application/x-protobuf - Spring Boot / OTel SDK default)
 * and JSON (application/json) encodings.
 */
@Slf4j
@RestController
@RequestMapping("/v1/logs")
@RequiredArgsConstructor
public class OtlpLogsController {

    private static final String APPLICATION_X_PROTOBUF = "application/x-protobuf";

    private final OtlpLogParser parser;
    private final LogIngestionPipeline pipeline;

    @PostMapping(consumes = APPLICATION_X_PROTOBUF, produces = APPLICATION_X_PROTOBUF)
    public ResponseEntity<byte[]> ingestProtobuf(@RequestBody byte[] payload) {
        try {
            List<NormalizedLogEvent> events = parser.parseProtobuf(payload);
            pipeline.ingestBatch(events);
            return ResponseEntity.ok()
                    .contentType(MediaType.parseMediaType(APPLICATION_X_PROTOBUF))
                    .body(ExportLogsServiceResponse.getDefaultInstance().toByteArray());
        } catch (Exception ex) {
            log.warn("Failed to parse OTLP Protobuf payload: {}", ex.getMessage());
            return ResponseEntity.badRequest().build();
        }
    }

    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> ingestJson(@RequestBody String payload) {
        try {
            List<NormalizedLogEvent> events = parser.parseJson(payload);
            pipeline.ingestBatch(events);
            return ResponseEntity.ok("{}");
        } catch (Exception ex) {
            log.warn("Failed to parse OTLP JSON payload: {}", ex.getMessage());
            return ResponseEntity.badRequest().body("{\"error\":\"Invalid OTLP JSON payload\"}");
        }
    }
}
