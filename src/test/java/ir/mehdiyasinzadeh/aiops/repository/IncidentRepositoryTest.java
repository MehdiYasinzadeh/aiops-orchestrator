package ir.mehdiyasinzadeh.aiops.repository;

import ir.mehdiyasinzadeh.aiops.entity.IncidentEntity;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;

import java.time.Instant;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringBootTest
class IncidentRepositoryTest {

    @Autowired
    private IncidentRepository repository;

    private IncidentEntity incident(String service, String signature) {
        Instant now = Instant.now();
        return IncidentEntity.builder()
                .serviceName(service).incidentSignature(signature)
                .firstSeenAt(now).lastSeenAt(now).build();
    }

    @Test
    @DisplayName("Same signature is allowed in different services but unique within one service")
    void uniquePerServiceAndSignature() {
        repository.save(incident("svc-a", "NPE@Foo.bar"));
        repository.save(incident("svc-b", "NPE@Foo.bar"));
        assertThrows(DataIntegrityViolationException.class,
                () -> repository.saveAndFlush(incident("svc-a", "NPE@Foo.bar")));
    }

    @Test
    @DisplayName("incrementOccurrence is atomic under concurrent callers")
    void incrementIsAtomic() throws Exception {
        repository.save(incident("svc-c", "SQL@Repo.save"));
        int threads = 8, perThread = 25;
        var pool = Executors.newFixedThreadPool(threads);
        var futures = new java.util.ArrayList<java.util.concurrent.Future<?>>();
        for (int t = 0; t < threads; t++) {
            futures.add(pool.submit(() -> {
                for (int i = 0; i < perThread; i++) {
                    repository.incrementOccurrence("svc-c", "SQL@Repo.save", Instant.now(), 1);
                }
            }));
        }
        pool.shutdown();
        assertTrue(pool.awaitTermination(30, TimeUnit.SECONDS));
        for (var f : futures) {
            f.get(); // surface any exception thrown inside worker threads
        }

        var saved = repository.findByServiceNameAndIncidentSignature("svc-c", "SQL@Repo.save").orElseThrow();
        assertEquals(1 + threads * perThread, saved.getOccurrenceCount());
        assertEquals(0, repository.incrementOccurrence("svc-c", "does-not-exist", Instant.now(), 1));
    }

    @Test
    @DisplayName("updateAnalysis stores root cause, remediation and turn count")
    void updateAnalysis() {
        repository.save(incident("svc-d", "NPE@Foo.bar"));
        assertEquals(1, repository.updateAnalysis("svc-d", "NPE@Foo.bar", "The cache was never initialised.", "1. Initialise it.", 2));
        var saved = repository.findByServiceNameAndIncidentSignature("svc-d", "NPE@Foo.bar").orElseThrow();
        assertEquals("The cache was never initialised.", saved.getRootCauseSummary());
        assertEquals("1. Initialise it.", saved.getActionableRemediation());
        assertEquals(2, saved.getDiagnosticTurns());
        assertEquals(0, repository.updateAnalysis("svc-d", "missing", "x", "y", 1));
    }
}
