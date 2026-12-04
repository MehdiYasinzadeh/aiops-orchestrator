package ir.mehdiyasinzadeh.aiops.ingestion.otlp;

import io.opentelemetry.proto.collector.logs.v1.ExportLogsServiceRequest;
import io.opentelemetry.proto.common.v1.AnyValue;
import io.opentelemetry.proto.common.v1.KeyValue;
import io.opentelemetry.proto.logs.v1.LogRecord;
import io.opentelemetry.proto.logs.v1.ResourceLogs;
import io.opentelemetry.proto.logs.v1.ScopeLogs;
import io.opentelemetry.proto.resource.v1.Resource;
import ir.mehdiyasinzadeh.aiops.ingestion.pipeline.LogIngestionPipeline;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayOutputStream;
import java.util.List;
import java.util.zip.GZIPOutputStream;

import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class OtlpLogsControllerTest {

    private LogIngestionPipeline pipeline;
    private OtlpLogsController controller;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        pipeline = Mockito.mock(LogIngestionPipeline.class);
        controller = new OtlpLogsController(new OtlpLogParser(new ObjectMapper()), pipeline);
        mvc = MockMvcBuilders.standaloneSetup(controller).build();
    }

    private static byte[] sampleProtobuf() {
        return ExportLogsServiceRequest.newBuilder()
                .addResourceLogs(ResourceLogs.newBuilder()
                        .setResource(Resource.newBuilder().addAttributes(KeyValue.newBuilder()
                                .setKey("service.name")
                                .setValue(AnyValue.newBuilder().setStringValue("svc"))))
                        .addScopeLogs(ScopeLogs.newBuilder().addLogRecords(LogRecord.newBuilder()
                                .setSeverityText("ERROR")
                                .setBody(AnyValue.newBuilder().setStringValue("boom")))))
                .build().toByteArray();
    }

    private static byte[] gzip(byte[] data) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (GZIPOutputStream gz = new GZIPOutputStream(bos)) {
            gz.write(data);
        }
        return bos.toByteArray();
    }

    @Test
    @DisplayName("Accepts plain protobuf payload")
    void acceptsPlainProtobuf() throws Exception {
        mvc.perform(post("/v1/logs").contentType("application/x-protobuf").content(sampleProtobuf()))
                .andExpect(status().isOk());
        verify(pipeline).ingestBatch(anyList());
    }

    @Test
    @DisplayName("Accepts gzip-compressed protobuf and JSON payloads")
    void acceptsGzip() throws Exception {
        mvc.perform(post("/v1/logs").contentType("application/x-protobuf")
                        .header("Content-Encoding", "gzip").content(gzip(sampleProtobuf())))
                .andExpect(status().isOk());

        String json = """
                {"resourceLogs":[{"resource":{"attributes":[{"key":"service.name","value":{"stringValue":"svc"}}]},
                "scopeLogs":[{"logRecords":[{"severityText":"INFO","body":{"stringValue":"hi"}}]}]}]}
                """;
        mvc.perform(post("/v1/logs").contentType("application/json")
                        .header("Content-Encoding", "gzip").content(gzip(json.getBytes())))
                .andExpect(status().isOk());
        Mockito.verify(pipeline, Mockito.times(2)).ingestBatch(anyList());
    }

    @Test
    @DisplayName("Returns 400 for malformed protobuf, bad gzip and bad JSON; nothing ingested")
    void malformedPayloadsReturn400() throws Exception {
        mvc.perform(post("/v1/logs").contentType("application/x-protobuf").content(new byte[]{1, 2, 3, 4, 5}))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/v1/logs").contentType("application/x-protobuf")
                        .header("Content-Encoding", "gzip").content(new byte[]{1, 2, 3}))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/v1/logs").contentType("application/json").content("{not json"))
                .andExpect(status().isBadRequest());
        verify(pipeline, never()).ingestBatch(anyList());
    }

    @Test
    @DisplayName("Returns 503 with Retry-After when the pipeline fails on a valid payload")
    void pipelineFailureReturns503() throws Exception {
        doThrow(new IllegalStateException("down")).when(pipeline).ingestBatch(anyList());
        mvc.perform(post("/v1/logs").contentType("application/x-protobuf").content(sampleProtobuf()))
                .andExpect(status().isServiceUnavailable())
                .andExpect(header().exists("Retry-After"));
    }

    @Test
    @DisplayName("Returns 415 for unsupported Content-Encoding and 413 for oversized bodies")
    void encodingAndSizeLimits() throws Exception {
        mvc.perform(post("/v1/logs").contentType("application/x-protobuf")
                        .header("Content-Encoding", "br").content(sampleProtobuf()))
                .andExpect(status().isUnsupportedMediaType());

        ReflectionTestUtils.setField(controller, "maxBodyBytes", 64);
        byte[] big = new byte[10_000];
        mvc.perform(post("/v1/logs").contentType("application/x-protobuf")
                        .header("Content-Encoding", "gzip").content(gzip(big)))
                .andExpect(status().isPayloadTooLarge());
        mvc.perform(post("/v1/logs").contentType("application/x-protobuf").content(big))
                .andExpect(status().isPayloadTooLarge());
        verify(pipeline, never()).ingestBatch(List.of());
    }
}
