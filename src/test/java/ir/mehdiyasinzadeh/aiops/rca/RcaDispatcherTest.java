package ir.mehdiyasinzadeh.aiops.rca;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import ir.mehdiyasinzadeh.aiops.incident.IncidentService;
import ir.mehdiyasinzadeh.aiops.ingestion.model.NormalizedLogEvent;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RcaDispatcherTest {

    private final RootCauseAnalysisService analysis = Mockito.mock(RootCauseAnalysisService.class);
    private final IncidentService incidents = Mockito.mock(IncidentService.class);
    private final NormalizedLogEvent event =
            new NormalizedLogEvent(Instant.now(), "svc", "prod", "ERROR", "t", "", "boom", List.of(), "TEST");
    private final RcaRequest request = new RcaRequest("svc", "X@Y.z", 1, event);

    private RcaDispatcher dispatcher(boolean enabled, int capacity) {
        return new RcaDispatcher(analysis, incidents, new SimpleMeterRegistry(), enabled, capacity);
    }

    @Test
    @DisplayName("A successful analysis is saved on the incident")
    void savesResult() {
        when(analysis.analyze(request)).thenReturn(new RcaResult(RcaResult.Outcome.DIAGNOSED, "cause", "fix", 2));
        dispatcher(true, 5).process(request);
        verify(incidents).saveAnalysis("svc", "X@Y.z", "cause", "fix", 2);
    }

    @Test
    @DisplayName("Model failure never throws and leaves the incident untouched")
    void failureIsContained() {
        when(analysis.analyze(request)).thenThrow(new IllegalStateException("ollama down"));
        dispatcher(true, 5).process(request);
        verify(incidents, never()).saveAnalysis(any(), any(), any(), any(), anyInt());
    }

    @Test
    @DisplayName("Bounded queue rejects extra work; disabled dispatcher accepts nothing")
    void backpressureAndDisabled() {
        var d = dispatcher(true, 1); // not started: nothing consumes the queue
        assertTrue(d.submit(request));
        assertFalse(d.submit(request));
        assertFalse(dispatcher(false, 5).submit(request));
    }

    @Test
    @DisplayName("The worker consumes submitted requests")
    void workerProcesses() {
        when(analysis.analyze(request)).thenReturn(new RcaResult(RcaResult.Outcome.DIAGNOSED, "c", "r", 1));
        var d = dispatcher(true, 5);
        d.start();
        try {
            d.submit(request);
            verify(incidents, timeout(3000)).saveAnalysis(eq("svc"), eq("X@Y.z"), eq("c"), eq("r"), eq(1));
        } finally {
            d.stop();
        }
    }

    @Test
    @DisplayName("The same incident is not queued twice while it is pending")
    void deduplicatesPendingIncident() {
        var d = dispatcher(true, 5);
        assertTrue(d.submit(request));
        assertFalse(d.submit(request));
        when(analysis.analyze(request)).thenReturn(new RcaResult(RcaResult.Outcome.DIAGNOSED, "c", "r", 1));
        d.process(request); // finishing releases the key
        assertTrue(d.submit(request));
    }
}
