package ir.mehdiyasinzadeh.aiops.detector;

import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.Status;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.stub.StreamObserver;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import ir.mehdiyasinzadeh.aiops.grpc.detector.AnomalyDetectorServiceGrpc;
import ir.mehdiyasinzadeh.aiops.grpc.detector.ClassificationLabel;
import ir.mehdiyasinzadeh.aiops.grpc.detector.ClassifyWindowRequest;
import ir.mehdiyasinzadeh.aiops.grpc.detector.ClassifyWindowResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GrpcDetectorClientTest {

    private final AtomicInteger calls = new AtomicInteger();
    private volatile boolean failing = false;
    private Server server;
    private ManagedChannel channel;

    private GrpcDetectorClient client(boolean enabled, int threshold) throws Exception {
        String name = "detector-" + System.nanoTime();
        server = InProcessServerBuilder.forName(name).directExecutor()
                .addService(new AnomalyDetectorServiceGrpc.AnomalyDetectorServiceImplBase() {
                    @Override
                    public void classifyWindow(ClassifyWindowRequest request, StreamObserver<ClassifyWindowResponse> out) {
                        calls.incrementAndGet();
                        if (failing) {
                            out.onError(Status.UNAVAILABLE.asRuntimeException());
                            return;
                        }
                        boolean error = request.getLogLinesList().stream().anyMatch(l -> l.contains("BOOM"));
                        out.onNext(ClassifyWindowResponse.newBuilder()
                                .setWindowId(request.getWindowId())
                                .setLabel(error ? ClassificationLabel.ERROR : ClassificationLabel.NORMAL)
                                .setConfidence(0.9f).setRuleTriggered("test_rule").build());
                        out.onCompleted();
                    }
                }).build().start();
        channel = InProcessChannelBuilder.forName(name).directExecutor().build();
        return new GrpcDetectorClient(enabled, channel, 500, threshold, 60, new SimpleMeterRegistry(), Clock.systemUTC());
    }

    @AfterEach
    void tearDown() {
        if (channel != null) channel.shutdownNow();
        if (server != null) server.shutdownNow();
    }

    @Test
    @DisplayName("Maps the detector response")
    void mapsResponse() throws Exception {
        var client = client(true, 5);
        var error = client.classify("w1", "svc", List.of("[ERROR] BOOM"), 0, 1);
        assertTrue(error.error());
        assertEquals("test_rule", error.rule());
        assertEquals(DetectionResult.Source.DETECTOR, error.source());
        assertFalse(client.classify("w2", "svc", List.of("[INFO] fine"), 0, 1).error());
    }

    @Test
    @DisplayName("Detector failure degrades to the local rule filter, never throws")
    void fallbackOnFailure() throws Exception {
        var client = client(true, 5);
        failing = true;
        var result = client.classify("w", "svc", List.of("[ERROR] x"), 0, 1);
        assertTrue(result.error());
        assertEquals(DetectionResult.Source.FALLBACK, result.source());
    }

    @Test
    @DisplayName("Circuit opens after repeated failures and stops calling the detector")
    void circuitOpens() throws Exception {
        var client = client(true, 3);
        failing = true;
        for (int i = 0; i < 3; i++) {
            client.classify("w", "svc", List.of("[INFO] x"), 0, 1);
        }
        int callsWhenOpened = calls.get();
        failing = false; // detector recovered, but the circuit is still open
        var result = client.classify("w", "svc", List.of("[INFO] x"), 0, 1);
        assertEquals(callsWhenOpened, calls.get());
        assertEquals(DetectionResult.Source.FALLBACK, result.source());
    }

    @Test
    @DisplayName("Disabled client never touches the network")
    void disabled() throws Exception {
        var client = client(false, 5);
        var result = client.classify("w", "svc", List.of("[INFO] ok"), 0, 1);
        assertEquals(0, calls.get());
        assertFalse(result.error());
        assertEquals(DetectionResult.Source.FALLBACK, result.source());
    }
}
