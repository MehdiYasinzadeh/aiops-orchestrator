package ir.mehdiyasinzadeh.aiops.rca;

import java.util.List;
import java.util.Map;

/** Prompt text and the JSON schema enforced on the model's reply (English only for now). */
final class RcaPrompts {

    static final int MAX_LINE_CHARS = 500;
    static final int MAX_EVENT_CHARS = 6000;

    static final String SYSTEM = """
            You are an expert Site Reliability Engineer embedded in an AIOps platform.
            You receive ONE application error together with log lines that surround it from the same service.
            Find the ROOT cause (not just the symptom) and propose concrete fixes.

            Rules:
            - Answer in English.
            - Reply ONLY with a JSON object that follows the provided schema. No markdown, no prose outside the JSON.
            - If the provided lines are enough, set "status" to "DIAGNOSED" and fill "root_cause" and "remediation".
            - If you cannot determine the root cause because earlier or later log lines are missing, set "status" to
              "NEED_MORE_LOGS", set "more_logs_direction" (BEFORE, AFTER or BOTH), "more_logs_count" (1 to 50) and
              "more_logs_reason", and leave "root_cause" and "remediation" as empty strings.
            - Analyse ONLY the failing event. The surrounding lines may contain OTHER, unrelated errors from different
              code paths: ignore them unless the logs clearly show they caused the failing event.
            - Base every statement on the evidence in the logs. Do not invent facts. If something is uncertain, say so.
            - "root_cause": at most 3 sentences.
            - "remediation": 2 to 5 short numbered steps; concrete actions (code, configuration, infrastructure), no generic advice.
              Every step must address the failing event itself.
            """;

    /** JSON schema passed to Ollama's structured-output ("format") option. */
    static final Map<String, Object> SCHEMA = Map.of(
            "type", "object",
            "properties", Map.of(
                    "status", Map.of("type", "string", "enum", List.of("DIAGNOSED", "NEED_MORE_LOGS")),
                    "root_cause", Map.of("type", "string"),
                    "remediation", Map.of("type", "string"),
                    "more_logs_direction", Map.of("type", "string", "enum", List.of("BEFORE", "AFTER", "BOTH")),
                    "more_logs_count", Map.of("type", "integer"),
                    "more_logs_reason", Map.of("type", "string")),
            "required", List.of("status", "root_cause", "remediation"));

    private RcaPrompts() {
    }

    static String initialUserMessage(RcaRequest request, List<String> before, List<String> after, boolean finalTurn) {
        StringBuilder sb = new StringBuilder();
        sb.append("Service: ").append(request.serviceName()).append('\n');
        sb.append("Error signature: ").append(request.signature()).append("\n\n");
        sb.append("FAILING EVENT\n").append(clip(request.event().toFormattedLogLine(), MAX_EVENT_CHARS)).append("\n\n");
        appendLines(sb, "LOG LINES BEFORE THE ERROR (oldest first)", before, "none available");
        appendLines(sb, "LOG LINES AFTER THE ERROR", after, "none available");
        if (finalTurn) {
            sb.append(FINAL_TURN_NOTE);
        }
        return sb.toString();
    }

    static String moreLogsMessage(String direction, List<String> older, List<String> newer, boolean finalTurn) {
        StringBuilder sb = new StringBuilder("Here are the additional log lines you requested.\n\n");
        if (older != null) {
            appendLines(sb, "ADDITIONAL LINES BEFORE (older, oldest first)", older, "no earlier lines are available");
        }
        if (newer != null) {
            appendLines(sb, "ADDITIONAL LINES AFTER (newer)", newer, "no later lines are available");
        }
        if (finalTurn) {
            sb.append(FINAL_TURN_NOTE);
        } else {
            sb.append("Reply with the JSON object again.");
        }
        return sb.toString();
    }

    static final String FINAL_TURN_NOTE = """
            This is your FINAL turn: you cannot request more logs. Reply with status "DIAGNOSED" and your best,
            evidence-based root cause and remediation, stating any uncertainty in the root_cause text.""";

    static final String REPAIR_NOTE =
            "Your previous reply was not a valid JSON object matching the schema. Reply again with ONLY the JSON object.";

    private static void appendLines(StringBuilder sb, String title, List<String> lines, String emptyText) {
        sb.append(title).append(":\n");
        if (lines.isEmpty()) {
            sb.append('(').append(emptyText).append(")\n\n");
            return;
        }
        for (String line : lines) {
            sb.append(clip(line, MAX_LINE_CHARS)).append('\n');
        }
        sb.append('\n');
    }

    static String clip(String text, int max) {
        return text.length() <= max ? text : text.substring(0, max) + " ...[truncated]";
    }
}
