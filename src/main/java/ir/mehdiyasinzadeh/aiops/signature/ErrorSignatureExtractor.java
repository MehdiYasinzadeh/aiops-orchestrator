package ir.mehdiyasinzadeh.aiops.signature;

import ir.mehdiyasinzadeh.aiops.ingestion.model.NormalizedLogEvent;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Builds a stable, human-readable incident signature {@code RootException@Class.method}
 * from an error event, so recurring failures collapse into one incident.
 *
 * Root exception: the LAST "Caused by:" (the real cause), else the first exception in the trace,
 * else one found in the message. Location: the first stack frame that belongs to application
 * code (framework, JDK and driver frames are skipped), else the first frame, else the logger.
 */
@Component
public class ErrorSignatureExtractor {

    static final int MAX_LENGTH = 200;

    private static final Pattern EXCEPTION = Pattern.compile("([A-Za-z_$][\\w$]*(?:\\.[A-Za-z_$][\\w$]*)*(?:Exception|Error|Throwable))");
    private static final Pattern CAUSED_BY = Pattern.compile("^\\s*Caused by:\\s*(\\S+?)(?::|\\s|$)");
    private static final Pattern FRAME = Pattern.compile("^\\s*at\\s+([\\w$.<>]+)\\.([\\w$<>]+)\\(");
    private static final List<String> FRAMEWORK_PREFIXES = List.of(
            "java.", "javax.", "jakarta.", "jdk.", "sun.", "com.sun.",
            "org.springframework.", "org.hibernate.", "org.apache.", "org.postgresql.", "org.h2.",
            "com.zaxxer.", "io.netty.", "io.micrometer.", "io.grpc.", "com.fasterxml.", "tools.jackson.",
            "reactor.", "kotlin.", "org.eclipse.", "org.jboss.", "ch.qos.logback.", "org.slf4j.");

    public String extract(NormalizedLogEvent event) {
        List<String> trace = event.stackTrace();
        String exception = rootException(event.message(), trace);
        String location = location(trace, event.loggerName());

        String signature = (exception != null ? simpleName(exception) : "ErrorLog")
                + "@" + (location != null ? location : "unknown");
        return signature.length() > MAX_LENGTH ? signature.substring(0, MAX_LENGTH) : signature;
    }

    private String rootException(String message, List<String> trace) {
        String lastCause = null;
        String firstInTrace = null;
        for (String line : trace) {
            Matcher cause = CAUSED_BY.matcher(line);
            if (cause.find()) {
                lastCause = cause.group(1);
            } else if (firstInTrace == null && !line.trim().startsWith("at ")) {
                Matcher m = EXCEPTION.matcher(line);
                if (m.find()) {
                    firstInTrace = m.group(1);
                }
            }
        }
        if (lastCause != null) {
            return lastCause;
        }
        if (firstInTrace != null) {
            return firstInTrace;
        }
        Matcher m = EXCEPTION.matcher(message == null ? "" : message);
        return m.find() ? m.group(1) : null;
    }

    private String location(List<String> trace, String loggerName) {
        String firstFrame = null;
        for (String line : trace) {
            Matcher m = FRAME.matcher(line);
            if (!m.find()) {
                continue;
            }
            String clazz = m.group(1);
            String frame = simpleName(clazz) + "." + m.group(2);
            if (firstFrame == null) {
                firstFrame = frame;
            }
            if (!isFramework(clazz)) {
                return frame;
            }
        }
        if (firstFrame != null) {
            return firstFrame;
        }
        return loggerName != null && !loggerName.isBlank() ? simpleName(loggerName) : null;
    }

    private boolean isFramework(String className) {
        for (String prefix : FRAMEWORK_PREFIXES) {
            if (className.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    private static String simpleName(String qualified) {
        int dot = qualified.lastIndexOf('.');
        return dot >= 0 ? qualified.substring(dot + 1) : qualified;
    }
}
