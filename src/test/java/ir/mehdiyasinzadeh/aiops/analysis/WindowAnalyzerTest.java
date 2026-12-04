package ir.mehdiyasinzadeh.aiops.analysis;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import ir.mehdiyasinzadeh.aiops.detector.DetectionResult;
import ir.mehdiyasinzadeh.aiops.detector.DetectorClient;
import ir.mehdiyasinzadeh.aiops.incident.IncidentOutcome;
import ir.mehdiyasinzadeh.aiops.incident.IncidentService;
import ir.mehdiyasinzadeh.aiops.ingestion.model.NormalizedLogEvent;
import ir.mehdiyasinzadeh.aiops.signature.ErrorSignatureExtractor;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class WindowAnalyzerTest {

    private final IncidentService incidents = Mockito.mock(IncidentService.class);
    private final AtomicReference<Boolean> detectorSaysError = new AtomicReference<>(true);
    private final DetectorClient detector = (id, svc, lines, s, e) ->
            new DetectionResult(detectorSaysError.get(), 0.9, "test", DetectionResult.Source.DETECTOR);

    private WindowAnalyzer analyzer(int windowSize) {
        var a = new WindowAnalyzer(detector, new ErrorSignatureExtractor(), incidents, new SimpleMeterRegistry(),
                true, windowSize, 100, 4, 50);
        a.start();
        return a;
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
        when(incidents.record(any(), any())).thenReturn(IncidentOutcome.NEW);
        var a = analyzer(10);
        a.analyze(List.of(info("s"), error("s", "A.one"), error("s", "A.one"), error("s", "B.two")));

        verify(incidents, times(1)).record(eq("IllegalStateException@A.one"), any());
        verify(incidents, times(1)).record(eq("IllegalStateException@B.two"), any());
        a.stop();
    }

    @Test
    @DisplayName("Normal verdict records nothing")
    void normalWindowRecordsNothing() {
        detectorSaysError.set(false);
        var a = analyzer(10);
        a.analyze(List.of(info("s"), error("s", "A.one")));
        verify(incidents, never()).record(any(), any());
        a.stop();
    }

    @Test
    @DisplayName("ERROR verdict without an error-level event records nothing")
    void errorVerdictWithoutCandidate() {
        var a = analyzer(10);
        a.analyze(List.of(info("s"), info("s")));
        verify(incidents, never()).record(any(), any());
        a.stop();
    }

    @Test
    @DisplayName("submit() dispatches a full window, and the ticker flushes partial ones")
    void windowingBySizeAndTime() {
        when(incidents.record(any(), any())).thenReturn(IncidentOutcome.NEW);
        var a = analyzer(3);

        // 3 events => full window dispatched immediately
        a.submit(error("full", "F.size"));
        a.submit(info("full"));
        a.submit(info("full"));
        verify(incidents, timeout(2000)).record(eq("IllegalStateException@F.size"), any());

        // 1 event => only the time-based flush can deliver it
        a.submit(error("slow", "S.time"));
        verify(incidents, timeout(2000)).record(eq("IllegalStateException@S.time"), any());
        a.stop();
    }
}
