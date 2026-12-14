package ir.mehdiyasinzadeh.aiops.incident;

import io.micrometer.core.instrument.MeterRegistry;
import ir.mehdiyasinzadeh.aiops.debounce.IncidentDebounceService;
import ir.mehdiyasinzadeh.aiops.entity.IncidentEntity;
import ir.mehdiyasinzadeh.aiops.ingestion.model.NormalizedLogEvent;
import ir.mehdiyasinzadeh.aiops.repository.IncidentRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;

/**
 * Turns confirmed error occurrences into incident records: de-duplicates by
 * (service, signature), counts repeats atomically, and reports which occurrences
 * are genuinely new (and therefore need root-cause analysis).
 */
@Slf4j
@Service
public class IncidentService {

    static final int MAX_STACK_TRACE_CHARS = 20_000;

    private final IncidentRepository repository;
    private final IncidentDebounceService debounce;
    private final TransactionTemplate tx;
    private final MeterRegistry meters;

    public IncidentService(IncidentRepository repository, IncidentDebounceService debounce,
                           PlatformTransactionManager transactionManager, MeterRegistry meters) {
        this.repository = repository;
        this.debounce = debounce;
        this.tx = new TransactionTemplate(transactionManager);
        this.meters = meters;
    }

    /** True while the incident is inside its debounce window: another occurrence only needs counting. */
    public boolean isDebounced(String service, String signature) {
        return debounce.isActive(service + "|" + signature);
    }

    public IncidentOutcome record(String signature, NormalizedLogEvent event) {
        return record(signature, event, 1, event.timestamp());
    }

    /**
     * Records {@code occurrences} repeats of one signature at once (a window may hold many).
     * {@code event} is the first of them; {@code lastSeen} is the time of the latest one.
     */
    public IncidentOutcome record(String signature, NormalizedLogEvent event, int occurrences, Instant lastSeen) {
        String service = event.serviceName();
        IncidentOutcome outcome;

        if (debounce.shouldProcess(service + "|" + signature)) {
            outcome = createOrCount(service, signature, event, occurrences, lastSeen);
        } else {
            // Inside the debounce window: only count. If the winning thread has not committed
            // the row yet, one retry covers the tiny gap.
            if (repository.incrementOccurrence(service, signature, lastSeen, occurrences) == 0) {
                repository.incrementOccurrence(service, signature, lastSeen, occurrences);
            }
            outcome = IncidentOutcome.DEBOUNCED;
        }
        meters.counter("aiops.incidents", "outcome", outcome.name().toLowerCase()).increment();
        return outcome;
    }

    private IncidentOutcome createOrCount(String service, String signature, NormalizedLogEvent event,
                                          int occurrences, Instant lastSeen) {
        if (repository.incrementOccurrence(service, signature, lastSeen, occurrences) > 0) {
            return IncidentOutcome.RECURRING;
        }
        try {
            tx.executeWithoutResult(status -> repository.save(IncidentEntity.builder()
                    .incidentSignature(signature)
                    .serviceName(service)
                    .severity("ERROR".equals(event.level()) || "FATAL".equals(event.level()) ? "CRITICAL" : "HIGH")
                    .occurrenceCount((long) occurrences)
                    .firstSeenAt(event.timestamp())
                    .lastSeenAt(lastSeen)
                    .rawStackTrace(stackTraceOf(event))
                    .build()));
            log.info("New incident {} in service {}", signature, service);
            return IncidentOutcome.NEW;
        } catch (DataIntegrityViolationException raced) {
            // Another instance/thread created it between our update and insert: count instead.
            repository.incrementOccurrence(service, signature, lastSeen, occurrences);
            return IncidentOutcome.RECURRING;
        }
    }

    /** True while an incident has no root-cause analysis yet (never analysed, or the model failed earlier). */
    public boolean needsAnalysis(String service, String signature) {
        return repository.existsByServiceNameAndIncidentSignatureAndRootCauseSummaryIsNull(service, signature);
    }

    /** Persists the AI analysis (root cause + remediation) of an incident. */
    public boolean saveAnalysis(String service, String signature, String rootCause, String remediation, int turns) {
        return repository.updateAnalysis(service, signature, rootCause, remediation, turns) > 0;
    }

    private String stackTraceOf(NormalizedLogEvent event) {
        String text = event.message() + (event.stackTrace().isEmpty() ? "" : "\n" + String.join("\n", event.stackTrace()));
        return text.length() > MAX_STACK_TRACE_CHARS ? text.substring(0, MAX_STACK_TRACE_CHARS) : text;
    }
}
