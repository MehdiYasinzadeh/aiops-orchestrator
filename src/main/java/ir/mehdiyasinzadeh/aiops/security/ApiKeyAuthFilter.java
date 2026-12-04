package ir.mehdiyasinzadeh.aiops.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * Minimal shared-secret authentication for the public surface of the orchestrator:
 * the OTLP receiver (/v1/**) and the actuator endpoints (except health probes).
 * Disabled when {@code aiops.security.api-key} is empty (local development).
 */
@Slf4j
@Component
public class ApiKeyAuthFilter extends OncePerRequestFilter {

    private static final String BEARER_PREFIX = "Bearer ";

    private final byte[] expectedKey;

    public ApiKeyAuthFilter(@Value("${aiops.security.api-key:}") String apiKey) {
        this.expectedKey = apiKey == null || apiKey.isBlank()
                ? null
                : apiKey.trim().getBytes(StandardCharsets.UTF_8);
        if (expectedKey == null) {
            log.warn("aiops.security.api-key is empty: /v1/** and /actuator/** are UNAUTHENTICATED. "
                    + "Set AIOPS_API_KEY outside local development.");
        }
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        if (expectedKey == null) {
            return true;
        }
        String path = request.getRequestURI();
        if (path.equals("/actuator/health") || path.startsWith("/actuator/health/")) {
            return true;
        }
        return !(path.startsWith("/v1/") || path.equals("/v1") || path.startsWith("/actuator"));
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String provided = extractKey(request);
        if (provided != null && MessageDigest.isEqual(
                provided.getBytes(StandardCharsets.UTF_8), expectedKey)) {
            chain.doFilter(request, response);
            return;
        }
        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        response.setHeader("WWW-Authenticate", "Bearer");
    }

    private String extractKey(HttpServletRequest request) {
        String header = request.getHeader("Authorization");
        if (header != null && header.regionMatches(true, 0, BEARER_PREFIX, 0, BEARER_PREFIX.length())) {
            return header.substring(BEARER_PREFIX.length()).trim();
        }
        String apiKey = request.getHeader("X-API-Key");
        return apiKey != null ? apiKey.trim() : null;
    }
}
