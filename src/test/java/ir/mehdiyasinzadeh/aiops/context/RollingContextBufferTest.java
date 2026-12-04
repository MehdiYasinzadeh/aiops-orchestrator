package ir.mehdiyasinzadeh.aiops.context;

import ir.mehdiyasinzadeh.aiops.ingestion.model.NormalizedLogEvent;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RollingContextBufferTest {

    private static NormalizedLogEvent ev(String service, String msg) {
        return new NormalizedLogEvent(Instant.now(), service, "prod", "INFO", "unknown", "", msg, List.of(), "TEST");
    }

    @Test
    @DisplayName("Keeps only the newest N lines per service, oldest first")
    void ringOverwritesOldest() {
        var buffer = new RollingContextBuffer(3, 10);
        for (int i = 1; i <= 5; i++) {
            assertEquals(i, buffer.append(ev("a", "m" + i)));
        }
        assertEquals(List.of("[INFO] m3", "[INFO] m4", "[INFO] m5"), buffer.latest("a", 10));
        assertEquals(List.of("[INFO] m4", "[INFO] m5"), buffer.latest("a", 2));
    }

    @Test
    @DisplayName("around() returns lines before and after a sequence, clipped to what is retained")
    void aroundSequence() {
        var buffer = new RollingContextBuffer(10, 10);
        for (int i = 1; i <= 8; i++) {
            buffer.append(ev("a", "m" + i));
        }
        assertEquals(List.of("[INFO] m3", "[INFO] m4", "[INFO] m5", "[INFO] m6"), buffer.around("a", 5, 2, 1));
        assertEquals(List.of("[INFO] m1", "[INFO] m2"), buffer.around("a", 2, 5, 0));
        assertEquals(List.of("[INFO] m7", "[INFO] m8"), buffer.around("a", 7, 0, 5));
    }

    @Test
    @DisplayName("Services are isolated and unknown services return nothing")
    void servicesAreIsolated() {
        var buffer = new RollingContextBuffer(5, 10);
        buffer.append(ev("a", "x"));
        buffer.append(ev("b", "y"));
        assertEquals(List.of("[INFO] x"), buffer.latest("a", 5));
        assertTrue(buffer.latest("nope", 5).isEmpty());
    }

    @Test
    @DisplayName("Number of tracked services is capped; extras share the 'other' buffer")
    void serviceCountIsBounded() {
        var buffer = new RollingContextBuffer(5, 2);
        buffer.append(ev("a", "1"));
        buffer.append(ev("b", "2"));
        buffer.append(ev("c", "3"));
        buffer.append(ev("d", "4"));
        assertEquals(3, buffer.trackedServices()); // a, b, other
        assertEquals(List.of("[INFO] 3", "[INFO] 4"), buffer.latest("other", 5));
    }

    @Test
    @DisplayName("slice() returns the requested sequence range clipped to retained lines")
    void sliceClipsToRetained() {
        var buffer = new RollingContextBuffer(5, 10);
        for (int i = 1; i <= 8; i++) {
            buffer.append(ev("a", "m" + i)); // retains 4..8
        }
        var s = buffer.slice("a", 2, 6);
        assertEquals(4, s.startSeq());
        assertEquals(6, s.endSeq());
        assertEquals(3, s.lines().size());
        assertTrue(buffer.slice("a", 1, 3).isEmpty());
        assertTrue(buffer.slice("a", 9, 12).isEmpty());
        assertTrue(buffer.slice("unknown", 1, 5).isEmpty());
    }
}
