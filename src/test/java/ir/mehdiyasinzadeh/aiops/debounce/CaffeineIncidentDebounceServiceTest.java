package ir.mehdiyasinzadeh.aiops.debounce;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CaffeineIncidentDebounceServiceTest {

    private CaffeineIncidentDebounceService debounceService;

    @BeforeEach
    void setUp() {
        debounceService = new CaffeineIncidentDebounceService();
    }

    @Test
    @DisplayName("First occurrence of an error signature should be processed")
    void shouldProcessFirstOccurrence() {
        String signature = "NullPointerException@OrderService.processPayment";
        assertTrue(debounceService.shouldProcess(signature), "First occurrence must return true");
    }

    @Test
    @DisplayName("Repeated occurrence within debounce window should be filtered")
    void shouldFilterRepeatedOccurrence() {
        String signature = "SQLException@DatabasePool.getConnection";
        assertTrue(debounceService.shouldProcess(signature), "Initial occurrence should pass");
        assertFalse(debounceService.shouldProcess(signature), "Second occurrence within window must be filtered");
        assertFalse(debounceService.shouldProcess(signature), "Third occurrence within window must be filtered");
    }

    @Test
    @DisplayName("Different error signatures should be tracked independently")
    void shouldTrackDifferentSignaturesIndependently() {
        String sigA = "TimeoutException@PaymentGateway.call";
        String sigB = "AuthException@UserSession.validate";

        assertTrue(debounceService.shouldProcess(sigA));
        assertTrue(debounceService.shouldProcess(sigB));
        assertFalse(debounceService.shouldProcess(sigA));
        assertFalse(debounceService.shouldProcess(sigB));
    }

    @Test
    @DisplayName("Concurrent callers: exactly one wins the first occurrence")
    void onlyOneConcurrentCallerProcesses() throws Exception {
        int threads = 32;
        var pool = java.util.concurrent.Executors.newFixedThreadPool(threads);
        var start = new java.util.concurrent.CountDownLatch(1);
        var winners = new java.util.concurrent.atomic.AtomicInteger();
        var futures = new java.util.ArrayList<java.util.concurrent.Future<?>>();
        for (int i = 0; i < threads; i++) {
            futures.add(pool.submit(() -> {
                start.await();
                if (debounceService.shouldProcess("Race@Signature")) {
                    winners.incrementAndGet();
                }
                return null;
            }));
        }
        start.countDown();
        for (var f : futures) {
            f.get();
        }
        pool.shutdown();
        org.junit.jupiter.api.Assertions.assertEquals(1, winners.get());
    }

    @Test
    @DisplayName("recordOccurrence must not extend the window: signature is re-processed after it expires")
    void windowIsFixedAndReopens() throws Exception {
        var service = new CaffeineIncidentDebounceService(1, 100);
        assertTrue(service.shouldProcess("A@B"));
        Thread.sleep(600);
        service.recordOccurrence("A@B");
        assertFalse(service.shouldProcess("A@B"));
        Thread.sleep(600); // 1.2s after the first write, 0.6s after recordOccurrence
        assertTrue(service.shouldProcess("A@B"), "window must expire relative to the first occurrence");
    }

    @Test
    void isActiveIsReadOnly() {
        String signature = "peek-test";
        assertFalse(debounceService.isActive(signature), "Unknown signature is not active");
        assertFalse(debounceService.isActive(signature), "Peeking must not open a window");
        assertTrue(debounceService.shouldProcess(signature));
        assertTrue(debounceService.isActive(signature), "Window is open after the first occurrence");
    }
}
