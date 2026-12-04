package ir.mehdiyasinzadeh.aiops.ingestion.pipeline;

import ir.mehdiyasinzadeh.aiops.analysis.WindowAnalyzer;
import ir.mehdiyasinzadeh.aiops.context.RollingContextBuffer;
import ir.mehdiyasinzadeh.aiops.ingestion.loki.LokiBatchWriter;
import ir.mehdiyasinzadeh.aiops.ingestion.model.NormalizedLogEvent;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * Unified internal log ingestion pipeline receiving normalized log events
 * from both Kafka and gRPC channels and routing them to Grafana Loki
 * (and downstream anomaly detection in subsequent stages).
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class LogIngestionPipeline {

    private final LokiBatchWriter lokiBatchWriter;
    private final RollingContextBuffer contextBuffer;
    private final WindowAnalyzer windowAnalyzer;

    public void ingest(NormalizedLogEvent event) {
        if (event == null) {
            return;
        }
        lokiBatchWriter.enqueue(event);
        // Detection is best-effort and must never prevent log intake.
        try {
            long sequence = contextBuffer.append(event);
            windowAnalyzer.submit(event, sequence);
        } catch (Exception ex) {
            log.warn("Failed to hand event to the analysis path: {}", ex.getMessage());
        }
    }

    public void ingestBatch(List<NormalizedLogEvent> events) {
        if (events == null || events.isEmpty()) {
            return;
        }
        for (NormalizedLogEvent event : events) {
            ingest(event);
        }
    }
}
