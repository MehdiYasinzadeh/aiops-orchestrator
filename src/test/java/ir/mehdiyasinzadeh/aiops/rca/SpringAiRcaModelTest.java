package ir.mehdiyasinzadeh.aiops.rca;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Verifies the real Spring AI wiring against a fake Ollama HTTP server (request shape + response parsing). */
@SpringBootTest(properties = {
        "spring.ai.ollama.chat.options.model=test-model:1b",
        "spring.ai.ollama.chat.options.num-ctx=4096"
})
class SpringAiRcaModelTest {

    private static final AtomicReference<String> lastRequestBody = new AtomicReference<>();
    private static final HttpServer SERVER = start();

    private static HttpServer start() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/api/chat", exchange -> {
                lastRequestBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                String inner = "{\\\"status\\\":\\\"DIAGNOSED\\\",\\\"root_cause\\\":\\\"c\\\",\\\"remediation\\\":\\\"r\\\"}";
                byte[] body = ("{\"model\":\"test-model:1b\",\"created_at\":\"2026-01-01T00:00:00Z\","
                        + "\"message\":{\"role\":\"assistant\",\"content\":\"" + inner + "\"},"
                        + "\"done\":true,\"done_reason\":\"stop\"}").getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
                exchange.close();
            });
            server.start();
            return server;
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void ollama(DynamicPropertyRegistry registry) {
        registry.add("spring.ai.ollama.base-url", () -> "http://127.0.0.1:" + SERVER.getAddress().getPort());
    }

    @AfterAll
    static void stop() {
        SERVER.stop(0);
    }

    @Autowired
    private SpringAiRcaModel model;

    @Test
    @DisplayName("Sends model, messages and the JSON schema to Ollama and returns the reply text")
    void roundTrip() {
        String reply = model.complete(List.of(ChatTurn.system("sys"), ChatTurn.user("hello"), ChatTurn.assistant("a"), ChatTurn.user("again")));

        assertTrue(reply.contains("DIAGNOSED"));
        String request = lastRequestBody.get();
        assertTrue(request.contains("\"model\":\"test-model:1b\""), request);
        assertTrue(request.contains("\"format\""), "structured-output schema must be sent: " + request);
        assertTrue(request.contains("NEED_MORE_LOGS"), "schema enum present");
        assertTrue(request.contains("\"role\":\"system\"") && request.contains("\"role\":\"assistant\""));
        assertTrue(request.contains("\"num_ctx\":4096"), request);
        assertEquals(4, request.split("\"role\"", -1).length - 1);
    }
}
