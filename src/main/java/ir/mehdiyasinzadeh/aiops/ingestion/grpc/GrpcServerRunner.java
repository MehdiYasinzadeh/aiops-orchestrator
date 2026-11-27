package ir.mehdiyasinzadeh.aiops.ingestion.grpc;

import io.grpc.Server;
import io.grpc.ServerBuilder;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Manages the lifecycle of the embedded gRPC HTTP/2 server using Java 25 Virtual Threads.
 */
@Slf4j
@Component
@ConditionalOnProperty(name = "aiops.grpc.enabled", havingValue = "true", matchIfMissing = true)
public class GrpcServerRunner implements SmartLifecycle {

    private final GrpcLogIngestionService logIngestionService;
    private final int port;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private Server server;

    public GrpcServerRunner(
            GrpcLogIngestionService logIngestionService,
            @Value("${aiops.grpc.port:9090}") int port) {
        this.logIngestionService = logIngestionService;
        this.port = port;
    }

    @Override
    public void start() {
        if (running.compareAndSet(false, true)) {
            try {
                server = ServerBuilder.forPort(port)
                        .executor(Executors.newVirtualThreadPerTaskExecutor())
                        .addService(logIngestionService)
                        .build()
                        .start();
                log.info("gRPC Ingestion Server started on port {} (Virtual Threads enabled)", port);
            } catch (IOException e) {
                running.set(false);
                throw new IllegalStateException("Failed to start gRPC server on port " + port, e);
            }
        }
    }

    @Override
    public void stop() {
        if (running.compareAndSet(true, false) && server != null) {
            log.info("Shutting down gRPC Ingestion Server...");
            server.shutdown();
            try {
                if (!server.awaitTermination(5, TimeUnit.SECONDS)) {
                    server.shutdownNow();
                }
            } catch (InterruptedException e) {
                server.shutdownNow();
                Thread.currentThread().interrupt();
            }
            log.info("gRPC Ingestion Server stopped.");
        }
    }

    @Override
    public boolean isRunning() {
        return running.get();
    }
}
