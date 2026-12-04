package ir.mehdiyasinzadeh.aiops.rca;

import io.micrometer.core.instrument.MeterRegistry;
import ir.mehdiyasinzadeh.aiops.incident.IncidentService;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Feeds new incidents to the root-cause analysis ONE AT A TIME (the local GPU serves a single request
 * well) from a bounded queue. If the queue is full the incident simply stays "awaiting analysis".
 */
@Slf4j
@Service
public class RcaDispatcher {

    private final RootCauseAnalysisService analysis;
    private final IncidentService incidents;
    private final MeterRegistry meters;
    private final boolean enabled;
    private final BlockingQueue<RcaRequest> queue;
    /** Incidents queued or being analysed, so the same incident is never analysed twice at once. */
    private final Set<String> inFlight = ConcurrentHashMap.newKeySet();

    private volatile boolean running;
    private Thread worker;

    public RcaDispatcher(RootCauseAnalysisService analysis, IncidentService incidents, MeterRegistry meters,
                         @Value("${aiops.llm.enabled:true}") boolean enabled,
                         @Value("${aiops.llm.queue-capacity:50}") int queueCapacity) {
        this.analysis = analysis;
        this.incidents = incidents;
        this.meters = meters;
        this.enabled = enabled;
        this.queue = new ArrayBlockingQueue<>(Math.max(1, queueCapacity));
    }

    @PostConstruct
    void start() {
        if (!enabled) {
            log.info("Root-cause analysis (LLM) is disabled via configuration.");
            return;
        }
        running = true;
        worker = Thread.ofVirtual().name("rca-worker").start(this::loop);
    }

    @PreDestroy
    void stop() {
        running = false;
        if (worker != null) {
            worker.interrupt();
        }
    }

    /** Non-blocking. Returns false when disabled or the queue is full. */
    public boolean submit(RcaRequest request) {
        if (!enabled) {
            return false;
        }
        String key = request.serviceName() + "|" + request.signature();
        if (!inFlight.add(key)) {
            return false;
        }
        boolean accepted = queue.offer(request);
        if (!accepted) {
            inFlight.remove(key);
            meters.counter("aiops.rca", "outcome", "queue_full").increment();
            log.warn("RCA queue full; incident {} stays awaiting analysis", request.signature());
        }
        return accepted;
    }

    private void loop() {
        while (running) {
            try {
                process(queue.poll(1, TimeUnit.SECONDS));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    /** Package-private so tests can drive it synchronously. */
    void process(RcaRequest request) {
        if (request == null) {
            return;
        }
        long started = System.nanoTime();
        try {
            RcaResult result = analysis.analyze(request);
            incidents.saveAnalysis(request.serviceName(), request.signature(),
                    result.rootCause(), result.remediation(), result.turns());
            meters.counter("aiops.rca", "outcome", result.outcome().name().toLowerCase()).increment();
            meters.timer("aiops.rca.duration").record(System.nanoTime() - started, TimeUnit.NANOSECONDS);
            log.info("RCA {} for {} in {} turn(s), {} ms", result.outcome(), request.signature(), result.turns(),
                    (System.nanoTime() - started) / 1_000_000);
        } catch (Exception ex) {
            // The incident stays "awaiting analysis"; log intake and incident recording are unaffected.
            meters.counter("aiops.rca", "outcome", "failed").increment();
            log.warn("RCA failed for {}: {}", request.signature(), ex.getMessage());
        } finally {
            inFlight.remove(request.serviceName() + "|" + request.signature());
        }
    }
}
