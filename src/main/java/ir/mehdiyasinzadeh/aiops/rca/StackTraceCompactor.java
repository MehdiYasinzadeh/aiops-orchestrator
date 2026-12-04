package ir.mehdiyasinzadeh.aiops.rca;

import ir.mehdiyasinzadeh.aiops.signature.FrameworkPackages;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Shrinks a Java stack trace to what a model needs: every exception header (including all "Caused by"
 * blocks, where the real cause usually is), the first frames of each block (the throw site) and the
 * application frames, while runs of framework / JDK / reflection frames collapse into one marker line.
 * A typical Spring trace of 40 frames and 5 KB becomes a handful of lines; nothing about the cause chain is lost.
 */
final class StackTraceCompactor {

    private static final Pattern FRAME = Pattern.compile("^\\s*at\\s+([\\w$.<>]+)\\.([\\w$<>]+)\\(");
    private static final Pattern CAUSED_BY = Pattern.compile("^\\s*Caused by:\\s*(.*)$");
    private static final Pattern EXCEPTION = Pattern.compile("[A-Za-z_$][\\w$]*(?:\\.[A-Za-z_$][\\w$]*)*(?:Exception|Error|Throwable)");

    static final int HEADER_MAX_CHARS = 400;
    private static final int THROW_SITE_FRAMES = 3;
    private static final int[] APP_FRAME_CAPS = {15, 8, 4, 2};

    private StackTraceCompactor() {
    }

    /** Compacted trace (without the log message line), at most roughly {@code maxChars}. */
    static String compact(List<String> trace, int maxChars) {
        String out = "";
        for (int cap : APP_FRAME_CAPS) {
            out = render(trace, cap);
            if (out.length() <= maxChars) {
                return out;
            }
        }
        return RcaPrompts.clip(out, maxChars);
    }

    private static String render(List<String> trace, int appFrameCap) {
        List<String> out = new ArrayList<>();
        List<String> block = new ArrayList<>();
        for (String line : trace) {
            boolean header = !isFrame(line) && !line.isBlank() && !line.trim().startsWith("...");
            if (header && !block.isEmpty()) {
                flush(block, out, appFrameCap);
                block.clear();
            }
            block.add(line);
        }
        flush(block, out, appFrameCap);
        return String.join("\n", out);
    }

    private static void flush(List<String> block, List<String> out, int appFrameCap) {
        int framesKept = 0;
        int appKept = 0;
        int omitted = 0;
        int seenFrames = 0;
        for (String line : block) {
            Matcher m = FRAME.matcher(line);
            if (!m.find()) {
                if (omitted > 0) {
                    out.add("\t... " + omitted + " framework frames omitted");
                    omitted = 0;
                }
                out.add(RcaPrompts.clip(line.stripTrailing(), HEADER_MAX_CHARS));
                continue;
            }
            seenFrames++;
            boolean app = !FrameworkPackages.isFramework(m.group(1));
            boolean keep = seenFrames <= THROW_SITE_FRAMES || (app && appKept < appFrameCap);
            if (keep) {
                if (omitted > 0) {
                    out.add("\t... " + omitted + " framework frames omitted");
                    omitted = 0;
                }
                out.add(line.stripTrailing());
                framesKept++;
                if (app) {
                    appKept++;
                }
            } else {
                omitted++;
            }
        }
        if (omitted > 0) {
            out.add("\t... " + omitted + " framework frames omitted");
        }
    }

    /** The deepest cause: the last "Caused by" line, else the first exception line; null if the trace has none. */
    static String rootExceptionLine(List<String> trace) {
        String lastCause = null;
        String first = null;
        for (String line : trace) {
            Matcher cause = CAUSED_BY.matcher(line);
            if (cause.find()) {
                lastCause = cause.group(1).trim();
            } else if (first == null && !isFrame(line) && EXCEPTION.matcher(line).find()) {
                first = line.trim();
            }
        }
        String result = lastCause != null ? lastCause : first;
        return result == null ? null : RcaPrompts.clip(result, 300);
    }

    /** The first stack frame in application code (not a framework/JDK class), e.g. "com.acme.Foo.bar(Foo.java:12)". */
    static String firstApplicationFrame(List<String> trace) {
        for (String line : trace) {
            Matcher m = FRAME.matcher(line);
            if (m.find() && !FrameworkPackages.isFramework(m.group(1))) {
                return line.trim().substring(3).trim();
            }
        }
        return null;
    }

    private static boolean isFrame(String line) {
        return line.stripLeading().startsWith("at ");
    }
}
