package ir.mehdiyasinzadeh.aiops.analysis;

import io.micrometer.core.instrument.MeterRegistry;
import ir.mehdiyasinzadeh.aiops.detector.DetectionResult;
import ir.mehdiyasinzadeh.aiops.detector.DetectorClient;
import ir.mehdiyasinzadeh.aiops.incident.IncidentOutcome;
import ir.mehdiyasinzadeh.aiops.incident.IncidentService;
import ir.mehdiyasinzadeh.aiops.ingestion.model.NormalizedLogEvent;
import ir.mehdiyasinzadeh.aiops.rca.RcaDispatcher;
import ir.mehdiyasinzadeh.aiops.rca.RcaRequest;
import ir.mehdiyasinzadeh.aiops.signature.ErrorSignatureExtractor;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Groups incoming ERROR events into per-service windows (by size or time), skips signatures already known
 * (debounced), asks the layer-1 detector about the rest and, if it confirms, records an incident per distinct signature.
 *
 * Runs entirely off the ingestion path: {@link #submit} only appends to an in-memory list.
 * Analysis happens on virtual threads, bounded by a semaphore; when saturated, windows are
 * dropped (and counted) rather than slowing log intake.
 */
@Slf4j
@Service
public class WindowAnalyzer {

    private final DetectorClient detector;
    private final ErrorSignatureExtractor signatures;
    private final IncidentService incidents;
    private final RcaDispatcher rca;
    private final MeterRegistry meters;

    private final boolean enabled;
    private final int windowSize;
    private final long flushIntervalMs;
    private final int maxPendingServices;
    private final Semaphore inFlight;

    private final Map<String, List<Sequenced>> pending = new LinkedHashMap<>();
    private final Object lock = new Object();
    private final AtomicLong windowCounter = new AtomicLong();

    private ExecutorService workers;
    private ScheduledExecutorService ticker;

    public WindowAnalyzer(
            DetectorClient detector, ErrorSignatureExtractor signatures, IncidentService incidents, RcaDispatcher rca,
            MeterRegistry meters,
            @Value("${aiops.analysis.enabled:true}") boolean enabled,
            @Value("${aiops.analysis.window-size:20}") int windowSize,
            @Value("${aiops.analysis.flush-interval-ms:500}") long flushIntervalMs,
            @Value("${aiops.analysis.max-concurrent-windows:8}") int maxConcurrentWindows,
            @Value("${aiops.analysis.max-pending-services:200}") int maxPendingServices) {
        this.detector = detector;
        this.signatures = signatures;
        this.incidents = incidents;
        this.rca = rca;
        this.meters = meters;
        this.enabled = enabled;
        this.windowSize = Math.max(1, windowSize);
        this.flushIntervalMs = Math.max(50, flushIntervalMs);
        this.maxPendingServices = Math.max(1, maxPendingServices);
        this.inFlight = new Semaphore(Math.max(1, maxConcurrentWindows));
    }

    @PostConstruct
    void start() {
        if (!enabled) {
            log.info("WindowAnalyzer is disabled via configuration.");
            return;
        }
        workers = Executors.newVirtualThreadPerTaskExecutor();
        ticker = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().name("window-flush").daemon().factory());
        ticker.scheduleWithFixedDelay(this::flushAll, flushIntervalMs, flushIntervalMs, TimeUnit.MILLISECONDS);
    }

    @PreDestroy
    void stop() {
        if (!enabled) {
            return;
        }
        ticker.shutdownNow();
        flushAll();
        workers.shutdown();
        try {
            workers.awaitTermination(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** An event together with its position in the context buffer (0 = unknown). */
    record Sequenced(NormalizedLogEvent event, long sequence) {
    }

    /**
     * Non-blocking: queue an ERROR event into its service window; full windows are dispatched immediately.
     * Non-error events never reach the detector (they stay in the context buffer and in Loki).
     */
    public void submit(NormalizedLogEvent event, long sequence) {
        if (!enabled || event == null) {
            return;
        }
        if (!isErrorEvent(event)) {
            meters.counter("aiops.events.filtered", "reason", "not_error").increment();
            return;
        }
        List<Sequenced> full = null;
        synchronized (lock) {
            String key = pending.containsKey(event.serviceName()) || pending.size() < maxPendingServices
                    ? event.serviceName() : "other";
            List<Sequenced> list = pending.computeIfAbsent(key, k -> new ArrayList<>(windowSize));
            list.add(new Sequenced(event, sequence));
            if (list.size() >= windowSize) {
                full = new ArrayList<>(list);
                list.clear();
            }
        }
        if (full != null) {
            dispatch(full);
        }
    }

    /** Dispatches whatever is pending (called by the ticker, so low-traffic services are not delayed). */
    void flushAll() {
        List<List<Sequenced>> ready = new ArrayList<>();
        synchronized (lock) {
            for (List<Sequenced> list : pending.values()) {
                if (!list.isEmpty()) {
                    ready.add(new ArrayList<>(list));
                    list.clear();
                }
            }
        }
        ready.forEach(this::dispatch);
    }

    private void dispatch(List<Sequenced> window) {
        if (!inFlight.tryAcquire()) {
            meters.counter("aiops.windows.dropped", "reason", "saturated").increment(window.size());
            log.warn("Analysis saturated; dropping window of {} events from {}", window.size(), window.getFirst().event().serviceName());
            return;
        }
        workers.execute(() -> {
            try {
                analyze(window);
            } catch (Exception ex) {
                log.error("Window analysis failed", ex);
            } finally {
                inFlight.release();
            }
        });
    }

    /** Package-private so tests can run it synchronously. */
    void analyze(List<Sequenced> window) {
        String service = window.getFirst().event().serviceName();
        String windowId = service + "-" + windowCounter.incrementAndGet();

        // One group per (service, signature) among the error events of the window: analysed once, counted in full.
        Map<String, Group> groups = new LinkedHashMap<>();
        for (Sequenced item : window) {
            if (isErrorEvent(item.event())) {
                String signature = signatures.extract(item.event());
                groups.merge(item.event().serviceName() + "|" + signature,
                        new Group(signature, item, 1, item.event().timestamp()), Group::add);
            }
        }
        if (groups.isEmpty()) {
            meters.counter("aiops.windows.error_without_candidate").increment();
            return;
        }

        // Signatures already inside their debounce window only need counting: the detector and the LLM
        // have seen them, so they cost nothing however often the error repeats.
        List<Group> fresh = new ArrayList<>();
        for (Group group : groups.values()) {
            if (incidents.isDebounced(group.service(), group.signature())) {
                meters.counter("aiops.events.deduplicated").increment(group.occurrences());
                handle(group, "known");
            } else {
                fresh.add(group);
            }
        }
        if (fresh.isEmpty()) {
            meters.counter("aiops.windows.skipped", "reason", "known_incident").increment();
            return;
        }

        List<String> lines = fresh.stream().map(g -> g.first().event().toFormattedLogLine()).toList();
        DetectionResult result = detector.classify(windowId, service, lines, 0, lines.size());
        meters.counter("aiops.windows.classified",
                "label", result.error() ? "error" : "normal", "source", result.source().name().toLowerCase()).increment();
        if (!result.error()) {
            return;
        }
        fresh.forEach(group -> handle(group, result.rule()));
    }

    /** The occurrences of one signature within a window; {@code first} is what gets analysed. */
    private record Group(String signature, Sequenced first, int occurrences, Instant lastSeen) {
        Group add(Group other) {
            return new Group(signature, first, occurrences + other.occurrences,
                    other.lastSeen.isAfter(lastSeen) ? other.lastSeen : lastSeen);
        }

        String service() {
            return first.event().serviceName();
        }
    }

    private void handle(Group group, String rule) {
        String signature = group.signature();
        NormalizedLogEvent event = group.first().event();
        IncidentOutcome outcome = incidents.record(signature, event, group.occurrences(), group.lastSeen());
        // New incidents need analysis; so do known ones that never got one (model was down, queue was full,
        // restart). Recurrence is the natural retry trigger, and it is rate-limited by the debounce window.
        boolean needsAnalysis = outcome == IncidentOutcome.NEW
                || (outcome == IncidentOutcome.RECURRING && incidents.needsAnalysis(group.service(), signature));
        if (needsAnalysis) {
            rca.submit(new RcaRequest(group.service(), signature, group.first().sequence(), event));
            log.info("Incident {} in {} queued for root-cause analysis (rule {})", signature, group.service(), rule);
        }
    }

    static boolean isErrorEvent(NormalizedLogEvent event) {
        return "ERROR".equals(event.level()) || "FATAL".equals(event.level()) || !event.stackTrace().isEmpty();
    }
}
