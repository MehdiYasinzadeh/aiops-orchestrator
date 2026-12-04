package ir.mehdiyasinzadeh.aiops.ingestion.otlp;

import io.opentelemetry.proto.collector.logs.v1.ExportLogsServiceResponse;
import ir.mehdiyasinzadeh.aiops.ingestion.model.NormalizedLogEvent;
import ir.mehdiyasinzadeh.aiops.ingestion.pipeline.LogIngestionPipeline;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.zip.GZIPInputStream;

/**
 * Standard OpenTelemetry OTLP/HTTP Logs receiver endpoint (/v1/logs).
 * Supports both Protobuf (application/x-protobuf - Spring Boot / OTel SDK default)
 * and JSON (application/json) encodings, with optional gzip request compression
 * (Content-Encoding: gzip), which is the default for the OTel Collector and several SDKs.
 *
 * Error contract:
 * - 400: payload cannot be decoded or parsed (client must NOT retry)
 * - 413: decompressed payload exceeds the configured limit
 * - 415: unsupported Content-Encoding
 * - 503: payload is valid but the server failed to accept it (client SHOULD retry)
 */
@Slf4j
@RestController
@RequestMapping("/v1/logs")
@RequiredArgsConstructor
public class OtlpLogsController {

    private static final String APPLICATION_X_PROTOBUF = "application/x-protobuf";

    private final OtlpLogParser parser;
    private final LogIngestionPipeline pipeline;

    @Value("${aiops.otlp.max-body-bytes:10485760}")
    private int maxBodyBytes = 10 * 1024 * 1024;

    @PostMapping(consumes = APPLICATION_X_PROTOBUF)
    public ResponseEntity<byte[]> ingestProtobuf(
            @RequestBody byte[] payload,
            @RequestHeader(value = HttpHeaders.CONTENT_ENCODING, required = false) String contentEncoding) {
        byte[] body;
        try {
            body = decode(payload, contentEncoding);
        } catch (UnsupportedEncodingException ex) {
            return ResponseEntity.status(HttpStatus.UNSUPPORTED_MEDIA_TYPE).build();
        } catch (PayloadTooLargeException ex) {
            return ResponseEntity.status(HttpStatus.CONTENT_TOO_LARGE).build();
        } catch (IOException ex) {
            log.warn("Failed to decompress OTLP Protobuf payload: {}", ex.getMessage());
            return ResponseEntity.badRequest().build();
        }

        List<NormalizedLogEvent> events;
        try {
            events = parser.parseProtobuf(body);
        } catch (Exception ex) {
            log.warn("Failed to parse OTLP Protobuf payload: {}", ex.getMessage());
            return ResponseEntity.badRequest().build();
        }

        try {
            pipeline.ingestBatch(events);
        } catch (Exception ex) {
            log.error("Failed to ingest {} parsed OTLP log events", events.size(), ex);
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .header(HttpHeaders.RETRY_AFTER, "5")
                    .build();
        }
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(APPLICATION_X_PROTOBUF))
                .body(ExportLogsServiceResponse.getDefaultInstance().toByteArray());
    }

    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> ingestJson(
            @RequestBody byte[] payload,
            @RequestHeader(value = HttpHeaders.CONTENT_ENCODING, required = false) String contentEncoding) {
        String json;
        try {
            json = new String(decode(payload, contentEncoding), StandardCharsets.UTF_8);
        } catch (UnsupportedEncodingException ex) {
            return ResponseEntity.status(HttpStatus.UNSUPPORTED_MEDIA_TYPE).body("{\"error\":\"Unsupported Content-Encoding\"}");
        } catch (PayloadTooLargeException ex) {
            return ResponseEntity.status(HttpStatus.CONTENT_TOO_LARGE).body("{\"error\":\"Payload too large\"}");
        } catch (IOException ex) {
            log.warn("Failed to decompress OTLP JSON payload: {}", ex.getMessage());
            return ResponseEntity.badRequest().body("{\"error\":\"Invalid compressed payload\"}");
        }

        List<NormalizedLogEvent> events;
        try {
            events = parser.parseJson(json);
        } catch (Exception ex) {
            log.warn("Failed to parse OTLP JSON payload: {}", ex.getMessage());
            return ResponseEntity.badRequest().body("{\"error\":\"Invalid OTLP JSON payload\"}");
        }

        try {
            pipeline.ingestBatch(events);
        } catch (Exception ex) {
            log.error("Failed to ingest {} parsed OTLP log events", events.size(), ex);
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .header(HttpHeaders.RETRY_AFTER, "5")
                    .body("{\"error\":\"Temporarily unable to accept logs\"}");
        }
        return ResponseEntity.ok("{}");
    }

    private byte[] decode(byte[] payload, String contentEncoding) throws IOException {
        String encoding = contentEncoding == null ? "" : contentEncoding.trim().toLowerCase(java.util.Locale.ROOT);
        if (encoding.isEmpty() || encoding.equals("identity")) {
            if (payload.length > maxBodyBytes) {
                throw new PayloadTooLargeException();
            }
            return payload;
        }
        if (!encoding.equals("gzip")) {
            throw new UnsupportedEncodingException();
        }
        try (InputStream in = new GZIPInputStream(new ByteArrayInputStream(payload));
             ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(payload.length * 4, maxBodyBytes))) {
            byte[] buffer = new byte[8192];
            int total = 0;
            int read;
            while ((read = in.read(buffer)) != -1) {
                total += read;
                if (total > maxBodyBytes) {
                    // Guards against decompression bombs
                    throw new PayloadTooLargeException();
                }
                out.write(buffer, 0, read);
            }
            return out.toByteArray();
        }
    }

    private static final class UnsupportedEncodingException extends IOException {
    }

    private static final class PayloadTooLargeException extends IOException {
    }
}
