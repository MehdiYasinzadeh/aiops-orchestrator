package ir.mehdiyasinzadeh.aiops.context;

import ir.mehdiyasinzadeh.aiops.ingestion.model.NormalizedLogEvent;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Per-service in-memory ring buffer of the most recent log lines, used to give the
 * root-cause analysis the lines before (and after) an incident.
 *
 * Memory is bounded twice: lines per service, and number of tracked services
 * (overflow services share one "other" buffer so untrusted input cannot grow memory).
 */
@Component
public class RollingContextBuffer {

    static final String OVERFLOW_SERVICE = "other";

    private final int capacityPerService;
    private final int maxServices;
    private final Map<String, Ring> rings = new ConcurrentHashMap<>();

    public RollingContextBuffer(
            @Value("${aiops.buffer.lines-per-service:500}") int capacityPerService,
            @Value("${aiops.buffer.max-services:200}") int maxServices) {
        this.capacityPerService = Math.max(1, capacityPerService);
        this.maxServices = Math.max(1, maxServices);
    }

    public RollingContextBuffer() {
        this(500, 200);
    }

    /** Appends an event and returns its per-service sequence number (1-based, monotonically increasing). */
    public long append(NormalizedLogEvent event) {
        return ringFor(event.serviceName()).add(event.toFormattedLogLine());
    }

    /** The last {@code count} lines of a service (oldest first). */
    public List<String> latest(String service, int count) {
        Ring ring = rings.get(keyOf(service));
        return ring == null ? List.of() : ring.range(Long.MAX_VALUE, count, 0);
    }

    /** Up to {@code before} lines ending at {@code sequence} (inclusive) and {@code after} lines following it. */
    public List<String> around(String service, long sequence, int before, int after) {
        Ring ring = rings.get(keyOf(service));
        return ring == null ? List.of() : ring.range(sequence, before + 1, after);
    }

    public int trackedServices() {
        return rings.size();
    }

    private String keyOf(String service) {
        return rings.containsKey(service) ? service : (rings.size() >= maxServices ? OVERFLOW_SERVICE : service);
    }

    private Ring ringFor(String service) {
        return rings.computeIfAbsent(keyOf(service), k -> new Ring(capacityPerService));
    }

    private static final class Ring {
        private final String[] lines;
        private long lastSeq = 0;

        Ring(int capacity) {
            this.lines = new String[capacity];
        }

        synchronized long add(String line) {
            lastSeq++;
            lines[(int) ((lastSeq - 1) % lines.length)] = line;
            return lastSeq;
        }

        /** Lines with sequence in (to - count, to + after], clipped to what is still retained. */
        synchronized List<String> range(long to, int count, int after) {
            long end = Math.min(lastSeq, to == Long.MAX_VALUE ? lastSeq : to + after);
            long oldestRetained = Math.max(1, lastSeq - lines.length + 1);
            long start = Math.max(oldestRetained, (to == Long.MAX_VALUE ? lastSeq : to) - count + 1);
            List<String> out = new ArrayList<>((int) Math.max(0, end - start + 1));
            for (long s = start; s <= end; s++) {
                out.add(lines[(int) ((s - 1) % lines.length)]);
            }
            return out;
        }
    }
}
