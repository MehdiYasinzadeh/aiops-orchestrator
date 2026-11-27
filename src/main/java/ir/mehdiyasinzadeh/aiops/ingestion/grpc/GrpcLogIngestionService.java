package ir.mehdiyasinzadeh.aiops.ingestion.grpc;

import io.grpc.stub.StreamObserver;
import ir.mehdiyasinzadeh.aiops.grpc.ingestion.LogBatchRequest;
import ir.mehdiyasinzadeh.aiops.grpc.ingestion.LogEntry;
import ir.mehdiyasinzadeh.aiops.grpc.ingestion.LogIngestionAck;
import ir.mehdiyasinzadeh.aiops.grpc.ingestion.LogIngestionServiceGrpc;
import ir.mehdiyasinzadeh.aiops.ingestion.model.NormalizedLogEvent;
import ir.mehdiyasinzadeh.aiops.ingestion.pipeline.LogIngestionPipeline;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * gRPC streaming server implementation for LogIngestionService (ingestion.proto).
 * Accepts continuous batches of log entries over HTTP/2 and routes them into the unified pipeline.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class GrpcLogIngestionService extends LogIngestionServiceGrpc.LogIngestionServiceImplBase {

    private final LogIngestionPipeline pipeline;

    @Override
    public StreamObserver<LogBatchRequest> streamLogs(StreamObserver<LogIngestionAck> responseObserver) {
        final AtomicLong lastSequence = new AtomicLong(0);

        return new StreamObserver<>() {
            @Override
            public void onNext(LogBatchRequest batch) {
                lastSequence.set(batch.getBatchSequence());
                List<NormalizedLogEvent> normalized = new ArrayList<>(batch.getEntriesCount());

                for (LogEntry entry : batch.getEntriesList()) {
                    Instant ts = entry.getTimestampEpochMs() > 0
                            ? Instant.ofEpochMilli(entry.getTimestampEpochMs())
                            : Instant.now();

                    normalized.add(new NormalizedLogEvent(
                            ts,
                            batch.getSourceService(),
                            batch.getEnvironment(),
                            entry.getLogLevel(),
                            entry.getThreadName(),
                            entry.getLoggerName(),
                            entry.getMessage(),
                            entry.getStackTraceList(),
                            "GRPC"
                    ));
                }

                pipeline.ingestBatch(normalized);
            }

            @Override
            public void onError(Throwable t) {
                log.warn("gRPC LogIngestion stream closed with error: {}", t.getMessage());
            }

            @Override
            public void onCompleted() {
                LogIngestionAck ack = LogIngestionAck.newBuilder()
                        .setAcknowledged(true)
                        .setLastProcessedSequence(lastSequence.get())
                        .setServerTimeMs(System.currentTimeMillis())
                        .build();
                responseObserver.onNext(ack);
                responseObserver.onCompleted();
            }
        };
    }
}
