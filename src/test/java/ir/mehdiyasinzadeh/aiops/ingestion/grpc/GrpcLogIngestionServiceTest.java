package ir.mehdiyasinzadeh.aiops.ingestion.grpc;

import io.grpc.stub.StreamObserver;
import ir.mehdiyasinzadeh.aiops.grpc.ingestion.LogBatchRequest;
import ir.mehdiyasinzadeh.aiops.grpc.ingestion.LogEntry;
import ir.mehdiyasinzadeh.aiops.grpc.ingestion.LogIngestionAck;
import ir.mehdiyasinzadeh.aiops.ingestion.pipeline.LogIngestionPipeline;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.verify;

class GrpcLogIngestionServiceTest {

    @Test
    @DisplayName("Ingests streaming gRPC log batches and returns sequence acknowledgement")
    @SuppressWarnings("unchecked")
    void ingestsStreamingBatchesAndAcknowledges() {
        LogIngestionPipeline pipeline = Mockito.mock(LogIngestionPipeline.class);
        GrpcLogIngestionService service = new GrpcLogIngestionService(pipeline);

        StreamObserver<LogIngestionAck> responseObserver = Mockito.mock(StreamObserver.class);
        StreamObserver<LogBatchRequest> requestObserver = service.streamLogs(responseObserver);

        LogBatchRequest batch = LogBatchRequest.newBuilder()
                .setSourceService("user-service")
                .setEnvironment("prod")
                .setBatchSequence(42L)
                .addEntries(LogEntry.newBuilder()
                        .setTimestampEpochMs(1700000000000L)
                        .setLogLevel("ERROR")
                        .setThreadName("vt-10")
                        .setLoggerName("ir.mehdi.UserService")
                        .setMessage("Database connection lost")
                        .addStackTrace("java.sql.SQLException: Connection closed")
                        .build())
                .build();

        requestObserver.onNext(batch);
        requestObserver.onCompleted();

        verify(pipeline).ingestBatch(anyList());

        ArgumentCaptor<LogIngestionAck> ackCaptor = ArgumentCaptor.forClass(LogIngestionAck.class);
        verify(responseObserver).onNext(ackCaptor.capture());
        verify(responseObserver).onCompleted();

        LogIngestionAck ack = ackCaptor.getValue();
        assertTrue(ack.getAcknowledged());
        assertEquals(42L, ack.getLastProcessedSequence());
    }
}
