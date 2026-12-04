package ir.mehdiyasinzadeh.aiops.detector;

import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.micrometer.core.instrument.MeterRegistry;
import ir.mehdiyasinzadeh.aiops.grpc.detector.AnomalyDetectorServiceGrpc;
import ir.mehdiyasinzadeh.aiops.grpc.detector.ClassificationLabel;
import ir.mehdiyasinzadeh.aiops.grpc.detector.ClassifyWindowRequest;
import ir.mehdiyasinzadeh.aiops.grpc.detector.ClassifyWindowResponse;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * gRPC client for aiops-laya-detector with a deadline and a small circuit breaker.
 * After {@code failureThreshold} consecutive failures the circuit opens for {@code openSeconds}
 * and windows are answered by {@link FallbackRuleFilter} without touching the network.
 */
@Slf4j
@Service
public class GrpcDetectorClient implements DetectorClient {

    private final boolean enabled;
    private final long timeoutMs;
    private final int failureThreshold;
    private final long openMillis;
    private final ManagedChannel channel;
    private final AnomalyDetectorServiceGrpc.AnomalyDetectorServiceBlockingStub stub;
    private final MeterRegistry meters;
    private final Clock clock;

    private final AtomicInteger consecutiveFailures = new AtomicInteger();
    private final AtomicLong openUntilMillis = new AtomicLong();

    @Autowired
    public GrpcDetectorClient(
            @Value("${aiops.detector.enabled:true}") boolean enabled,
            @Value("${aiops.detector.host:localhost}") String host,
            @Value("${aiops.detector.port:50051}") int port,
            @Value("${aiops.detector.timeout-ms:500}") long timeoutMs,
            @Value("${aiops.detector.failure-threshold:5}") int failureThreshold,
            @Value("${aiops.detector.open-seconds:10}") long openSeconds,
            MeterRegistry meters) {
        this(enabled, ManagedChannelBuilder.forAddress(host, port).usePlaintext().build(),
                timeoutMs, failureThreshold, openSeconds, meters, Clock.systemUTC());
    }

    GrpcDetectorClient(boolean enabled, ManagedChannel channel, long timeoutMs, int failureThreshold,
                       long openSeconds, MeterRegistry meters, Clock clock) {
        this.enabled = enabled;
        this.channel = channel;
        this.stub = AnomalyDetectorServiceGrpc.newBlockingStub(channel);
        this.timeoutMs = timeoutMs;
        this.failureThreshold = Math.max(1, failureThreshold);
        this.openMillis = Math.max(1, openSeconds) * 1000;
        this.meters = meters;
        this.clock = clock;
    }

    @Override
    public DetectionResult classify(String windowId, String serviceName, List<String> lines, long startLine, long endLine) {
        if (!enabled) {
            return fallback(lines, "disabled");
        }
        if (clock.millis() < openUntilMillis.get()) {
            return fallback(lines, "circuit_open");
        }
        try {
            ClassifyWindowRequest request = ClassifyWindowRequest.newBuilder()
                    .setWindowId(windowId)
                    .setServiceName(serviceName)
                    .addAllLogLines(lines)
                    .setStartLine(startLine)
                    .setEndLine(endLine)
                    .setTimestampEpochMs(clock.millis())
                    .build();
            ClassifyWindowResponse response = stub
                    .withDeadlineAfter(timeoutMs, TimeUnit.MILLISECONDS)
                    .classifyWindow(request);
            consecutiveFailures.set(0);
            return new DetectionResult(
                    response.getLabel() == ClassificationLabel.ERROR,
                    response.getConfidence(),
                    response.getRuleTriggered(),
                    DetectionResult.Source.DETECTOR);
        } catch (Exception ex) {
            int failures = consecutiveFailures.incrementAndGet();
            if (failures >= failureThreshold) {
                openUntilMillis.set(clock.millis() + openMillis);
                consecutiveFailures.set(0);
                log.warn("Detector unavailable ({}); circuit open for {}s, using fallback rules", ex.getMessage(), openMillis / 1000);
            } else {
                log.debug("Detector call failed ({}/{}): {}", failures, failureThreshold, ex.getMessage());
            }
            return fallback(lines, "error");
        }
    }

    private DetectionResult fallback(List<String> lines, String reason) {
        if (meters != null) {
            meters.counter("aiops.detector.fallback", "reason", reason).increment();
        }
        return FallbackRuleFilter.classify(lines);
    }

    @PreDestroy
    public void close() {
        channel.shutdown();
        try {
            channel.awaitTermination(2, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
