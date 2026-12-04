package ir.mehdiyasinzadeh.aiops.ingestion.loki;

import ir.mehdiyasinzadeh.aiops.ingestion.model.NormalizedLogEvent;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Asynchronous micro-batching writer that ships normalized, smart-labeled log events
 * to Grafana Loki's HTTP Push API (/loki/api/v1/push) on a dedicated Virtual Thread.
 */
@Slf4j
@Service
public class LokiBatchWriter {

    private final SmartLabelExtractor labelExtractor;
    private final RestClient restClient;
    private final String lokiPushUrl;
    private final boolean enabled;
    private final int batchSize;
    private final long flushIntervalMs;

    private final BlockingQueue<NormalizedLogEvent> queue = new LinkedBlockingQueue<>(100_000);
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicLong droppedEvents = new AtomicLong();
    private volatile MeterRegistry meterRegistry;
    private Thread flusherThread;

    @org.springframework.beans.factory.annotation.Autowired
    public LokiBatchWriter(
            SmartLabelExtractor labelExtractor,
            @Value("${aiops.loki.url:http://localhost:3100}") String lokiBaseUrl,
            @Value("${aiops.loki.enabled:true}") boolean enabled,
            @Value("${aiops.loki.batch-size:100}") int batchSize,
            @Value("${aiops.loki.flush-interval-ms:1000}") long flushIntervalMs) {
        this(labelExtractor, RestClient.builder(), lokiBaseUrl, enabled, batchSize, flushIntervalMs);
    }

    LokiBatchWriter(
            SmartLabelExtractor labelExtractor,
            RestClient.Builder restClientBuilder,
            String lokiBaseUrl,
            boolean enabled,
            int batchSize,
            long flushIntervalMs) {
        this.labelExtractor = labelExtractor;
        this.restClient = restClientBuilder.build();
        this.lokiPushUrl = normalizeUrl(lokiBaseUrl) + "/loki/api/v1/push";
        this.enabled = enabled;
        this.batchSize = Math.max(1, batchSize);
        this.flushIntervalMs = Math.max(100, flushIntervalMs);
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setMeterRegistry(MeterRegistry meterRegistry) {
        this.meterRegistry = meterRegistry;
    }

    /** Total log events dropped (queue full or Loki push failed) since startup. */
    public long droppedEvents() {
        return droppedEvents.get();
    }

    private void recordDropped(int count, String reason) {
        droppedEvents.addAndGet(count);
        MeterRegistry registry = meterRegistry;
        if (registry != null) {
            registry.counter("aiops.loki.dropped.events", "reason", reason).increment(count);
        }
    }

    @PostConstruct
    public void start() {
        if (!enabled) {
            log.info("LokiBatchWriter is disabled via configuration.");
            return;
        }
        if (running.compareAndSet(false, true)) {
            flusherThread = Thread.ofVirtual()
                    .name("loki-batch-flusher")
                    .start(this::flushLoop);
            log.info("Started LokiBatchWriter targeting {} (batchSize={}, flushIntervalMs={})",
                    lokiPushUrl, batchSize, flushIntervalMs);
        }
    }

    @PreDestroy
    public void stop() {
        // Let the flusher finish its in-flight batch (it stops polling once running=false),
        // then drain whatever is still queued. Interrupt only if it does not finish in time.
        running.set(false);
        if (flusherThread != null) {
            try {
                flusherThread.join(flushIntervalMs + 5_000);
                if (flusherThread.isAlive()) {
                    flusherThread.interrupt();
                    flusherThread.join(1_000);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        List<NormalizedLogEvent> remaining = new ArrayList<>();
        queue.drainTo(remaining);
        if (!remaining.isEmpty() && enabled) {
            flushBatch(remaining);
        }
    }

    public boolean enqueue(NormalizedLogEvent event) {
        if (!enabled || event == null) {
            return false;
        }
        boolean offered = queue.offer(event);
        if (!offered) {
            recordDropped(1, "queue_full");
            log.warn("Loki ingestion queue is full (capacity=100000); dropping log event from service={}",
                    event.serviceName());
        }
        return offered;
    }

    private void flushLoop() {
        List<NormalizedLogEvent> batch = new ArrayList<>(batchSize);
        while (running.get()) {
            try {
                NormalizedLogEvent first = queue.poll(flushIntervalMs, TimeUnit.MILLISECONDS);
                if (first == null) {
                    continue;
                }
                batch.add(first);
                queue.drainTo(batch, batchSize - 1);

                flushBatch(batch);
                batch.clear();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (Exception ex) {
                log.error("Unexpected error in LokiBatchWriter loop", ex);
                batch.clear();
            }
        }
    }

    void flushBatch(List<NormalizedLogEvent> events) {
        if (events == null || events.isEmpty()) {
            return;
        }
        LokiPushPayload payload = buildLokiPayload(events);
        int maxAttempts = 3;
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            try {
                restClient.post()
                        .uri(lokiPushUrl)
                        .contentType(MediaType.APPLICATION_JSON)
                        .body(payload)
                        .retrieve()
                        .toBodilessEntity();
                return;
            } catch (Exception ex) {
                boolean retryable = isRetryable(ex);
                if (!retryable || attempt == maxAttempts) {
                    recordDropped(events.size(), retryable ? "push_failed" : "rejected");
                    log.warn("Failed to push {} log events to Loki at {} (attempt {}/{}, {}): {}",
                            events.size(), lokiPushUrl, attempt, maxAttempts,
                            retryable ? "retries exhausted" : "non-retryable", ex.getMessage());
                    return;
                }
                try {
                    Thread.sleep(200L * attempt);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    recordDropped(events.size(), "interrupted");
                    return;
                }
            }
        }
    }

    /**
     * Retry only transient failures: network errors, 429 and 5xx. Other 4xx responses
     * (malformed payload, entries too old/out of order) will never succeed on retry.
     */
    static boolean isRetryable(Exception ex) {
        if (ex instanceof HttpStatusCodeException http) {
            int code = http.getStatusCode().value();
            return code == 429 || code >= 500;
        }
        return true;
    }

    /**
     * Groups log events by identical Loki label sets and builds the official Loki Push API JSON structure.
     */
    public LokiPushPayload buildLokiPayload(List<NormalizedLogEvent> events) {
        Map<Map<String, String>, List<List<String>>> groupedStreams = new LinkedHashMap<>();

        for (NormalizedLogEvent event : events) {
            Map<String, String> labels = labelExtractor.extractLabels(event);
            String nanoTimestamp = toEpochNanosString(event.timestamp());
            List<String> entry = List.of(nanoTimestamp, event.toFormattedLogLine());

            groupedStreams.computeIfAbsent(labels, k -> new ArrayList<>()).add(entry);
        }

        List<LokiStream> streams = new ArrayList<>(groupedStreams.size());
        for (Map.Entry<Map<String, String>, List<List<String>>> entry : groupedStreams.entrySet()) {
            streams.add(new LokiStream(entry.getKey(), entry.getValue()));
        }

        return new LokiPushPayload(streams);
    }

    private String toEpochNanosString(Instant instant) {
        long nanos = (instant.getEpochSecond() * 1_000_000_000L) + instant.getNano();
        return Long.toString(nanos);
    }

    private String normalizeUrl(String baseUrl) {
        if (baseUrl.endsWith("/")) {
            return baseUrl.substring(0, baseUrl.length() - 1);
        }
        return baseUrl;
    }

    public record LokiPushPayload(List<LokiStream> streams) {}

    public record LokiStream(Map<String, String> stream, List<List<String>> values) {}
}
