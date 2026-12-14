package ir.mehdiyasinzadeh.aiops.analysis;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import ir.mehdiyasinzadeh.aiops.detector.DetectionResult;
import ir.mehdiyasinzadeh.aiops.detector.DetectorClient;
import ir.mehdiyasinzadeh.aiops.incident.IncidentOutcome;
import ir.mehdiyasinzadeh.aiops.incident.IncidentService;
import ir.mehdiyasinzadeh.aiops.ingestion.model.NormalizedLogEvent;
import ir.mehdiyasinzadeh.aiops.rca.RcaDispatcher;
import ir.mehdiyasinzadeh.aiops.rca.RcaRequest;
import ir.mehdiyasinzadeh.aiops.signature.ErrorSignatureExtractor;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class WindowAnalyzerTest {

    private final IncidentService incidents = Mockito.mock(IncidentService.class);
    private final RcaDispatcher rca = Mockito.mock(RcaDispatcher.class);
    private final AtomicReference<Boolean> detectorSaysError = new AtomicReference<>(true);
    private final java.util.concurrent.atomic.AtomicInteger detectorCalls = new java.util.concurrent.atomic.AtomicInteger();
    private final DetectorClient detector = (id, svc, lines, s, e) -> {
        detectorCalls.incrementAndGet();
        return new DetectionResult(detectorSaysError.get(), 0.9, "test", DetectionResult.Source.DETECTOR);
    };

    private WindowAnalyzer analyzer(int windowSize) {
        var a = new WindowAnalyzer(detector, new ErrorSignatureExtractor(), incidents, rca, new SimpleMeterRegistry(),
                true, windowSize, 100, 4, 50);
        a.start();
        return a;
    }

    private static List<WindowAnalyzer.Sequenced> seq(NormalizedLogEvent... events) {
        var out = new java.util.ArrayList<WindowAnalyzer.Sequenced>();
        for (int i = 0; i < events.length; i++) {
            out.add(new WindowAnalyzer.Sequenced(events[i], i + 1));
        }
        return out;
    }

    private static NormalizedLogEvent info(String svc) {
        return new NormalizedLogEvent(Instant.now(), svc, "prod", "INFO", "t", "L", "ok", List.of(), "TEST");
    }

    private static NormalizedLogEvent error(String svc, String frame) {
        return new NormalizedLogEvent(Instant.now(), svc, "prod", "ERROR", "t", "L", "failed",
                List.of("java.lang.IllegalStateException: x", "\tat ir.mehdi." + frame + "(F.java:1)"), "TEST");
    }

    @Test
    @DisplayName("Error window creates one incident per distinct signature")
    void errorWindowRecordsDistinctSignatures() {
        when(incidents.record(any(), any(), anyInt(), any())).thenReturn(IncidentOutcome.NEW);
        var a = analyzer(10);
        a.analyze(seq(info("s"), error("s", "A.one"), error("s", "A.one"), error("s", "B.two")));

        verify(incidents, times(1)).record(eq("IllegalStateException@A.one"), any(), anyInt(), any());
        verify(incidents, times(1)).record(eq("IllegalStateException@B.two"), any(), anyInt(), any());
        a.stop();
    }

    @Test
    @DisplayName("Every repeat in a window is counted, while the incident is handled once")
    void allRepeatsAreCounted() {
        when(incidents.record(any(), any(), anyInt(), any())).thenReturn(IncidentOutcome.NEW);
        var a = analyzer(50);
        var events = new NormalizedLogEvent[20];
        java.util.Arrays.setAll(events, i -> error("s", "A.one"));
        a.analyze(seq(events));

        verify(incidents, times(1)).record(eq("IllegalStateException@A.one"), any(), eq(20), any());
        verify(rca, times(1)).submit(any());
        a.stop();
    }

    @Test
    @DisplayName("Normal verdict records nothing")
    void normalWindowRecordsNothing() {
        detectorSaysError.set(false);
        var a = analyzer(10);
        a.analyze(seq(info("s"), error("s", "A.one")));
        verify(incidents, never()).record(any(), any(), anyInt(), any());
        a.stop();
    }

    @Test
    @DisplayName("ERROR verdict without an error-level event records nothing")
    void errorVerdictWithoutCandidate() {
        var a = analyzer(10);
        a.analyze(seq(info("s"), info("s")));
        verify(incidents, never()).record(any(), any(), anyInt(), any());
        a.stop();
    }

    @Test
    @DisplayName("submit() dispatches a full window, and the ticker flushes partial ones")
    void windowingBySizeAndTime() {
        when(incidents.record(any(), any(), anyInt(), any())).thenReturn(IncidentOutcome.NEW);
        var a = analyzer(3);

        // 3 error events => full window dispatched immediately
        a.submit(error("full", "F.size"), 1);
        a.submit(error("full", "F.size"), 2);
        a.submit(error("full", "F.size"), 3);
        verify(incidents, timeout(2000)).record(eq("IllegalStateException@F.size"), any(), anyInt(), any());

        // 1 event => only the time-based flush can deliver it
        a.submit(error("slow", "S.time"), 1);
        verify(incidents, timeout(2000)).record(eq("IllegalStateException@S.time"), any(), anyInt(), any());
        a.stop();
    }

    @Test
    @DisplayName("Non-error events never reach the detector")
    void nonErrorEventsAreFiltered() throws Exception {
        var a = analyzer(2);
        for (int i = 0; i < 5; i++) {
            a.submit(info("s"), i + 1);
        }
        Thread.sleep(400); // longer than the flush interval
        org.junit.jupiter.api.Assertions.assertEquals(0, detectorCalls.get());
        verify(incidents, never()).record(any(), any(), anyInt(), any());
        a.stop();
    }

    @Test
    @DisplayName("A signature inside its debounce window is only counted: no detector call, no LLM")
    void knownSignatureSkipsDetector() {
        when(incidents.isDebounced("s", "IllegalStateException@A.one")).thenReturn(true);
        when(incidents.record(any(), any(), anyInt(), any())).thenReturn(IncidentOutcome.DEBOUNCED);
        var a = analyzer(10);
        a.analyze(seq(error("s", "A.one")));

        org.junit.jupiter.api.Assertions.assertEquals(0, detectorCalls.get());
        verify(incidents, times(1)).record(eq("IllegalStateException@A.one"), any(), anyInt(), any());
        verify(rca, never()).submit(any());
        a.stop();
    }

    @Test
    @DisplayName("Only the unknown signatures of a window are sent to the detector")
    void mixedWindowSendsOnlyFreshSignatures() {
        when(incidents.isDebounced("s", "IllegalStateException@A.one")).thenReturn(true);
        when(incidents.record(any(), any(), anyInt(), any())).thenReturn(IncidentOutcome.DEBOUNCED);
        var lines = new java.util.concurrent.atomic.AtomicReference<List<String>>();
        DetectorClient capturing = (id, svc, l, s, e) -> {
            lines.set(l);
            return new DetectionResult(true, 0.9, "test", DetectionResult.Source.DETECTOR);
        };
        var a = new WindowAnalyzer(capturing, new ErrorSignatureExtractor(), incidents, rca, new SimpleMeterRegistry(),
                true, 10, 100, 4, 50);
        a.start();
        a.analyze(seq(error("s", "A.one"), error("s", "B.two")));

        org.junit.jupiter.api.Assertions.assertEquals(1, lines.get().size());
        org.junit.jupiter.api.Assertions.assertTrue(lines.get().getFirst().contains("B.two"));
        verify(incidents, times(2)).record(any(), any(), anyInt(), any());
        a.stop();
    }

    @Test
    @DisplayName("Only NEW incidents are queued for root-cause analysis, with their buffer sequence")
    void newIncidentsAreQueuedForRca() {
        when(incidents.record(eq("IllegalStateException@A.one"), any(), anyInt(), any())).thenReturn(IncidentOutcome.NEW);
        when(incidents.record(eq("IllegalStateException@B.two"), any(), anyInt(), any())).thenReturn(IncidentOutcome.DEBOUNCED);
        var a = analyzer(10);
        a.analyze(seq(info("s"), error("s", "A.one"), error("s", "B.two")));

        var captor = org.mockito.ArgumentCaptor.forClass(RcaRequest.class);
        verify(rca, times(1)).submit(captor.capture());
        org.junit.jupiter.api.Assertions.assertEquals("IllegalStateException@A.one", captor.getValue().signature());
        org.junit.jupiter.api.Assertions.assertEquals(2, captor.getValue().sequence());
        a.stop();
    }

    @Test
    @DisplayName("A recurring incident that never got an analysis is queued again; an analysed one is not")
    void recurringWithoutAnalysisIsRetried() {
        when(incidents.record(eq("IllegalStateException@A.one"), any(), anyInt(), any())).thenReturn(IncidentOutcome.RECURRING);
        when(incidents.needsAnalysis("s", "IllegalStateException@A.one")).thenReturn(true);
        var a = analyzer(10);
        a.analyze(seq(error("s", "A.one")));
        verify(rca, times(1)).submit(any());

        when(incidents.needsAnalysis("s", "IllegalStateException@A.one")).thenReturn(false);
        a.analyze(seq(error("s", "A.one")));
        verify(rca, times(1)).submit(any()); // still just the first one
        a.stop();
    }
}
