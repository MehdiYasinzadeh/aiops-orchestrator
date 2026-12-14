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
 *
 * An error with no exception at all (a plain {@code log.error("...")}) would otherwise share one signature
 * with every other such error of the same place, so its message, with the variable parts masked, is added:
 * {@code ErrorLog@Class: gateway time-out}.
 */
@Component
public class ErrorSignatureExtractor {

    static final int MAX_LENGTH = 200;

    // A class name ending in Exception/Error/Throwable; the bare word "Error" in a sentence does not count.
    private static final Pattern EXCEPTION = Pattern.compile(
            "((?:[A-Za-z_$][\\w$]*\\.)*[A-Za-z_$][\\w$]*(?:Exception|Error|Throwable)\\b"
                    + "|(?:[a-z_$][\\w$]*\\.)+(?:Exception|Error|Throwable)\\b)");
    private static final Pattern CAUSED_BY = Pattern.compile("^\\s*Caused by:\\s*(\\S+?)(?::|\\s|$)");
    private static final Pattern FRAME = Pattern.compile("^\\s*at\\s+([\\w$.<>]+)\\.([\\w$<>]+)\\(");

    static final int MAX_MESSAGE_CHARS = 100;

    // "Foo.java (com.acme.Foo:104) " prefix that some layouts put into the message itself.
    private static final Pattern SOURCE_PREFIX = Pattern.compile("^\\S+\\.java \\([^)]*\\)\\s*");
    private static final Pattern URL = Pattern.compile("\\bhttps?://\\S+");
    private static final Pattern VARIABLE = Pattern.compile("[\\w-]*\\d[\\w-]*(?:[.:][\\w-]*\\d[\\w-]*)*");

    public String extract(NormalizedLogEvent event) {
        List<String> trace = event.stackTrace();
        String exception = rootException(event.message(), trace);
        String location = location(trace, event.loggerName());

        String signature = (exception != null ? simpleName(exception) : "ErrorLog")
                + "@" + (location != null ? location : "unknown");
        if (exception == null) {
            String message = normalize(event.message());
            // "log.error" with the text on the following lines: use the first of those that says something.
            for (int i = 0; message.isEmpty() && i < trace.size(); i++) {
                if (!FRAME.matcher(trace.get(i)).find()) {
                    message = normalize(trace.get(i));
                }
            }
            if (!message.isEmpty()) {
                signature += ": " + message;
            }
        }
        return signature.length() > MAX_LENGTH ? signature.substring(0, MAX_LENGTH) : signature;
    }

    private String rootException(String message, List<String> trace) {
        String lastCause = null;
        String firstInTrace = null;
        for (String line : trace) {
            Matcher cause = CAUSED_BY.matcher(line);
            if (cause.find()) {
                // Some drivers print "Caused by: Error : 1427, ..."; only a class name is an exception.
                String name = cause.group(1);
                if (name.contains(".") || EXCEPTION.matcher(name).matches()) {
                    lastCause = name;
                }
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

    /** The message without its variable parts (URLs, numbers, ids), so repeats of one failure match. */
    private static String normalize(String message) {
        if (message == null) {
            return "";
        }
        String text = message.strip().split("\\R", 2)[0];
        text = SOURCE_PREFIX.matcher(text).replaceFirst("");
        text = URL.matcher(text).replaceAll("<url>");
        text = VARIABLE.matcher(text).replaceAll("N");
        text = text.replaceAll("\\s+", " ").strip();
        return text.length() > MAX_MESSAGE_CHARS ? text.substring(0, MAX_MESSAGE_CHARS) : text;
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
            if (!FrameworkPackages.isFramework(clazz)) {
                return frame;
            }
        }
        if (firstFrame != null) {
            return firstFrame;
        }
        return loggerName != null && !loggerName.isBlank() ? simpleName(loggerName) : null;
    }

    private static String simpleName(String qualified) {
        int dot = qualified.lastIndexOf('.');
        return dot >= 0 ? qualified.substring(dot + 1) : qualified;
    }
}
