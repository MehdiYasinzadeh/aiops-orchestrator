package ir.mehdiyasinzadeh.aiops.debounce;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Ultra-fast in-memory implementation of IncidentDebounceService using Caffeine.
 *
 * Semantics: a FIXED window. The first occurrence of a signature opens a window of
 * {@code aiops.debounce.window-seconds}; every other occurrence inside it is filtered.
 * {@link #recordOccurrence} refreshes the last-seen timestamp WITHOUT extending the window,
 * so a continuously failing signature is re-evaluated once per window instead of never.
 */
@Service
@ConditionalOnProperty(name = "aiops.debounce.provider", havingValue = "caffeine", matchIfMissing = true)
public class CaffeineIncidentDebounceService implements IncidentDebounceService {

    private final Cache<String, AtomicLong> debounceCache;

    @Autowired
    public CaffeineIncidentDebounceService(
            @Value("${aiops.debounce.window-seconds:60}") long windowSeconds,
            @Value("${aiops.debounce.max-size:50000}") long maxSize) {
        this.debounceCache = Caffeine.newBuilder()
                .expireAfterWrite(Duration.ofSeconds(Math.max(1, windowSeconds)))
                .maximumSize(Math.max(1, maxSize))
                .recordStats()
                .build();
    }

    public CaffeineIncidentDebounceService() {
        this(60, 50_000);
    }

    @Override
    public boolean shouldProcess(String errorSignature) {
        // Atomic check-and-set: exactly one concurrent caller sees "first occurrence".
        boolean[] first = {false};
        debounceCache.get(errorSignature, key -> {
            first[0] = true;
            return new AtomicLong(System.currentTimeMillis());
        });
        return first[0];
    }

    @Override
    public boolean isActive(String errorSignature) {
        return debounceCache.getIfPresent(errorSignature) != null;
    }

    @Override
    public void recordOccurrence(String errorSignature) {
        AtomicLong lastSeen = debounceCache.getIfPresent(errorSignature);
        if (lastSeen != null) {
            lastSeen.set(System.currentTimeMillis()); // in-place: does not reset the expiry
        }
    }
}
