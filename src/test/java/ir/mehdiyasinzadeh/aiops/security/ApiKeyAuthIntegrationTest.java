package ir.mehdiyasinzadeh.aiops.security;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "aiops.security.api-key=test-secret",
                "management.endpoints.web.exposure.include=health,prometheus"
        })
class ApiKeyAuthIntegrationTest {

    @Value("${local.server.port}")
    private int port;

    private final HttpClient client = HttpClient.newHttpClient();

    private HttpResponse<String> send(String method, String path, String... headers) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .method(method, method.equals("POST")
                        ? HttpRequest.BodyPublishers.ofString("{\"resourceLogs\":[]}")
                        : HttpRequest.BodyPublishers.noBody());
        for (int i = 0; i < headers.length; i += 2) {
            b.header(headers[i], headers[i + 1]);
        }
        return client.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    @DisplayName("OTLP endpoint requires the API key (Bearer or X-API-Key)")
    void otlpRequiresKey() throws Exception {
        assertEquals(401, send("POST", "/v1/logs", "Content-Type", "application/json").statusCode());
        assertEquals(401, send("POST", "/v1/logs", "Content-Type", "application/json",
                "Authorization", "Bearer wrong").statusCode());
        assertEquals(200, send("POST", "/v1/logs", "Content-Type", "application/json",
                "Authorization", "Bearer test-secret").statusCode());
        assertEquals(200, send("POST", "/v1/logs", "Content-Type", "application/json",
                "X-API-Key", "test-secret").statusCode());
    }

    @Test
    @DisplayName("Health stays open; Prometheus endpoint is protected and actually served")
    void healthOpenPrometheusProtected() throws Exception {
        assertEquals(200, send("GET", "/actuator/health").statusCode());
        assertEquals(401, send("GET", "/actuator/prometheus").statusCode());
        HttpResponse<String> prom = send("GET", "/actuator/prometheus", "X-API-Key", "test-secret");
        assertEquals(200, prom.statusCode());
        assertTrue(prom.body().contains("jvm_"), "expected Prometheus text format with JVM metrics");
    }
}
