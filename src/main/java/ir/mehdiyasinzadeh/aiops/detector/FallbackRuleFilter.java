package ir.mehdiyasinzadeh.aiops.detector;

import java.util.List;
import java.util.regex.Pattern;

/**
 * Minimal critical-rule filter used when the layer-1 detector is unavailable
 * (graceful degradation, SDD section 5): log monitoring must not stop.
 */
final class FallbackRuleFilter {

    private static final Pattern STACK_FRAME = Pattern.compile("^\\s*at\\s+[\\w$.<>]+\\(", Pattern.MULTILINE);
    private static final Pattern EXCEPTION = Pattern.compile("\\b[\\w.$]+(?:Exception|Error)\\b");

    private FallbackRuleFilter() {
    }

    static DetectionResult classify(List<String> lines) {
        for (String line : lines) {
            // Lines are formatted by NormalizedLogEvent as "[LEVEL] ..."
            if (line.startsWith("[ERROR]") || line.startsWith("[FATAL]")) {
                return new DetectionResult(true, 0.8, "fallback_level_error", DetectionResult.Source.FALLBACK);
            }
            if (STACK_FRAME.matcher(line).find()) {
                return new DetectionResult(true, 0.8, "fallback_stack_trace", DetectionResult.Source.FALLBACK);
            }
            if (EXCEPTION.matcher(line).find()) {
                return new DetectionResult(true, 0.7, "fallback_exception_class", DetectionResult.Source.FALLBACK);
            }
        }
        return new DetectionResult(false, 0.6, "fallback_no_markers", DetectionResult.Source.FALLBACK);
    }
}
