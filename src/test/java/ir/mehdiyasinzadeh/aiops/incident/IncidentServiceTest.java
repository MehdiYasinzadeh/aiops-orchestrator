package ir.mehdiyasinzadeh.aiops.incident;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import ir.mehdiyasinzadeh.aiops.debounce.CaffeineIncidentDebounceService;
import ir.mehdiyasinzadeh.aiops.ingestion.model.NormalizedLogEvent;
import ir.mehdiyasinzadeh.aiops.repository.IncidentRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.PlatformTransactionManager;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

@SpringBootTest
class IncidentServiceTest {

    @Autowired
    private IncidentRepository repository;
    @Autowired
    private PlatformTransactionManager txManager;

    private IncidentService service(CaffeineIncidentDebounceService debounce) {
        return new IncidentService(repository, debounce, txManager, new SimpleMeterRegistry());
    }

    private static NormalizedLogEvent event(String svc) {
        return new NormalizedLogEvent(Instant.now(), svc, "prod", "ERROR", "t", "L", "failed",
                List.of("java.sql.SQLException: x", "\tat ir.mehdi.Repo.save(Repo.java:1)"), "TEST");
    }

    @Test
    @DisplayName("New incident, then debounced repeats only increase the counter")
    void newThenDebounced() {
        String svc = "svc-" + UUID.randomUUID();
        var service = service(new CaffeineIncidentDebounceService());

        assertEquals(IncidentOutcome.NEW, service.record("SQLException@Repo.save", event(svc)));
        assertEquals(IncidentOutcome.DEBOUNCED, service.record("SQLException@Repo.save", event(svc)));
        assertEquals(IncidentOutcome.DEBOUNCED, service.record("SQLException@Repo.save", event(svc)));

        var saved = repository.findByServiceNameAndIncidentSignature(svc, "SQLException@Repo.save").orElseThrow();
        assertEquals(3, saved.getOccurrenceCount());
        assertEquals("CRITICAL", saved.getSeverity());
        assertEquals("OPEN", saved.getStatus());
    }

    @Test
    @DisplayName("After the debounce window a known incident is RECURRING (counted, not duplicated)")
    void recurringAfterWindow() throws Exception {
        String svc = "svc-" + UUID.randomUUID();
        var service = service(new CaffeineIncidentDebounceService(1, 100));

        assertEquals(IncidentOutcome.NEW, service.record("NPE@Foo.bar", event(svc)));
        Thread.sleep(1200);
        assertEquals(IncidentOutcome.RECURRING, service.record("NPE@Foo.bar", event(svc)));
        assertEquals(2, repository.findByServiceNameAndIncidentSignature(svc, "NPE@Foo.bar").orElseThrow().getOccurrenceCount());
        assertEquals(1, repository.findByServiceName(svc).size());
    }

    @Test
    @DisplayName("Same signature in two services creates two incidents")
    void separateServices() {
        String a = "svc-" + UUID.randomUUID(), b = "svc-" + UUID.randomUUID();
        var service = service(new CaffeineIncidentDebounceService());
        assertEquals(IncidentOutcome.NEW, service.record("X@Y.z", event(a)));
        assertEquals(IncidentOutcome.NEW, service.record("X@Y.z", event(b)));
    }

    @Test
    @DisplayName("A batch of repeats adds all of them, for a new and for a known incident")
    void batchedOccurrences() {
        String svc = "svc-" + UUID.randomUUID();
        var service = service(new CaffeineIncidentDebounceService());
        Instant now = Instant.now();

        assertEquals(IncidentOutcome.NEW, service.record("A@B.c", event(svc), 20, now));
        assertEquals(IncidentOutcome.DEBOUNCED, service.record("A@B.c", event(svc), 5, now));
        assertEquals(25, repository.findByServiceNameAndIncidentSignature(svc, "A@B.c").orElseThrow().getOccurrenceCount());
    }
}
