package ir.mehdiyasinzadeh.aiops.rca;

import ir.mehdiyasinzadeh.aiops.context.RollingContextBuffer;
import ir.mehdiyasinzadeh.aiops.ingestion.model.NormalizedLogEvent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RootCauseAnalysisServiceTest {

    /** Scripted model: returns queued replies and records every conversation it was given. */
    static class ScriptedModel implements RcaModel {
        final ArrayDeque<String> replies = new ArrayDeque<>();
        final List<List<ChatTurn>> calls = new ArrayList<>();

        ScriptedModel reply(String json) {
            replies.add(json);
            return this;
        }

        @Override
        public String complete(List<ChatTurn> conversation) {
            calls.add(List.copyOf(conversation));
            return replies.isEmpty() ? "" : replies.poll();
        }

        String lastUserMessage(int call) {
            List<ChatTurn> turns = calls.get(call);
            return turns.get(turns.size() - 1).text();
        }
    }

    private static final String DIAGNOSED =
            "{\"status\":\"DIAGNOSED\",\"root_cause\":\"Pool exhausted by a leaked connection.\",\"remediation\":\"1. Close the connection.\"}";
    private static String needMore(String direction, int count) {
        return "{\"status\":\"NEED_MORE_LOGS\",\"root_cause\":\"\",\"remediation\":\"\",\"more_logs_direction\":\""
                + direction + "\",\"more_logs_count\":" + count + ",\"more_logs_reason\":\"need history\"}";
    }

    private RollingContextBuffer buffer;
    private ScriptedModel model;
    private long failingSeq;
    private NormalizedLogEvent failing;

    @BeforeEach
    void setUp() {
        buffer = new RollingContextBuffer(500, 10);
        model = new ScriptedModel();
        for (int i = 1; i <= 100; i++) {
            buffer.append(event("INFO", "line-" + i));
        }
        failing = event("ERROR", "payment failed");
        failingSeq = buffer.append(failing); // 101
        for (int i = 102; i <= 120; i++) {
            buffer.append(event("INFO", "line-" + i));
        }
    }

    private static NormalizedLogEvent event(String level, String msg) {
        return new NormalizedLogEvent(Instant.now(), "svc", "prod", level, "unknown", "", msg, List.of(), "TEST");
    }

    private RootCauseAnalysisService service(int maxTurns) {
        return new RootCauseAnalysisService(model, buffer, new ObjectMapper(), maxTurns, 5, 3, 50, 150);
    }

    private RcaRequest request() {
        return new RcaRequest("svc", "IllegalStateException@Pay.charge", failingSeq, failing);
    }

    @Test
    @DisplayName("Single turn: initial prompt carries the failing event and surrounding lines")
    void diagnosedInOneTurn() {
        model.reply(DIAGNOSED);
        RcaResult result = service(3).analyze(request());

        assertEquals(RcaResult.Outcome.DIAGNOSED, result.outcome());
        assertEquals(1, result.turns());
        assertEquals("Pool exhausted by a leaked connection.", result.rootCause());
        String prompt = model.lastUserMessage(0);
        assertTrue(prompt.contains("payment failed"));
        assertTrue(prompt.contains("line-96") && prompt.contains("line-100"), "5 lines before");
        assertFalse(prompt.contains("line-95"));
        assertTrue(prompt.contains("line-102") && prompt.contains("line-104"), "3 lines after");
        assertFalse(prompt.contains("line-105"));
    }

    @Test
    @DisplayName("NEED_MORE_LOGS BEFORE: the service fetches older lines from the buffer and asks again")
    void needMoreLogsBefore() {
        model.reply(needMore("BEFORE", 10)).reply(DIAGNOSED);
        RcaResult result = service(3).analyze(request());

        assertEquals(RcaResult.Outcome.DIAGNOSED, result.outcome());
        assertEquals(2, result.turns());
        String second = model.lastUserMessage(1);
        // initial context started at line-96, so the next 10 older lines are line-86..line-95
        assertTrue(second.contains("line-86") && second.contains("line-95"));
        assertFalse(second.contains("line-96"), "already sent in turn 1");
        assertFalse(second.contains("line-102"), "AFTER lines were not requested");
        // the conversation keeps the model's own previous answer
        assertEquals(RcaPrompts.SYSTEM, model.calls.get(1).get(0).text());
        assertEquals(ChatTurn.Role.ASSISTANT, model.calls.get(1).get(2).role());
    }

    @Test
    @DisplayName("NEED_MORE_LOGS AFTER and BOTH fetch the right neighbours")
    void needMoreLogsAfterAndBoth() {
        model.reply(needMore("AFTER", 4)).reply(needMore("BOTH", 2)).reply(DIAGNOSED);
        RcaResult result = service(5).analyze(request());

        assertEquals(3, result.turns());
        String afterMsg = model.lastUserMessage(1);
        assertTrue(afterMsg.contains("line-105") && afterMsg.contains("line-108"));
        String bothMsg = model.lastUserMessage(2);
        assertTrue(bothMsg.contains("line-94") && bothMsg.contains("line-95"), "2 older");
        assertTrue(bothMsg.contains("line-109") && bothMsg.contains("line-110"), "2 newer");
    }

    @Test
    @DisplayName("Request size is clamped and total extra lines are budgeted")
    void limitsAreEnforced() {
        model.reply(needMore("BEFORE", 9999)).reply(DIAGNOSED);
        service(3).analyze(request());
        String second = model.lastUserMessage(1);
        long lineCount = second.lines().filter(l -> l.startsWith("[INFO]")).count();
        assertEquals(50, lineCount, "per-request cap is 50");
    }

    @Test
    @DisplayName("When no older lines exist the model is told so")
    void bufferExhausted() {
        var smallBuffer = new RollingContextBuffer(500, 10);
        long seq = smallBuffer.append(failing);
        model.reply(needMore("BEFORE", 10)).reply(DIAGNOSED);
        var svc = new RootCauseAnalysisService(model, smallBuffer, new ObjectMapper(), 3, 5, 3, 50, 150);
        RcaResult result = svc.analyze(new RcaRequest("svc", "sig", seq, failing));

        assertEquals(RcaResult.Outcome.DIAGNOSED, result.outcome());
        assertTrue(model.lastUserMessage(1).contains("no earlier lines are available"));
    }

    @Test
    @DisplayName("The last permitted turn forces a diagnosis; a stubborn model ends INCONCLUSIVE")
    void maxTurnsEnforced() {
        model.reply(needMore("BEFORE", 5)).reply(needMore("BEFORE", 5));
        RcaResult result = service(2).analyze(request());

        assertEquals(RcaResult.Outcome.INCONCLUSIVE, result.outcome());
        assertEquals(2, model.calls.size());
        assertTrue(model.lastUserMessage(1).contains("FINAL turn"));
        assertTrue(result.rootCause().startsWith("Analysis inconclusive"));
    }

    @Test
    @DisplayName("Invalid JSON gets one repair attempt; fences and <think> blocks are tolerated")
    void repairAndTolerantParsing() {
        model.reply("sorry, here is my answer: it broke").reply("<think>hmm</think>\n```json\n" + DIAGNOSED + "\n```");
        RcaResult result = service(3).analyze(request());

        assertEquals(RcaResult.Outcome.DIAGNOSED, result.outcome());
        assertEquals(1, result.turns());
        assertEquals(RcaPrompts.REPAIR_NOTE, model.lastUserMessage(1));
    }

    @Test
    @DisplayName("Two invalid replies in a row: INCONCLUSIVE, never an exception")
    void givesUpAfterRepairFails() {
        model.reply("nonsense").reply("still nonsense");
        RcaResult result = service(3).analyze(request());
        assertEquals(RcaResult.Outcome.INCONCLUSIVE, result.outcome());
    }

    @Test
    @DisplayName("DIAGNOSED with an empty root cause is treated as invalid")
    void emptyDiagnosisIsInvalid() {
        model.reply("{\"status\":\"DIAGNOSED\",\"root_cause\":\"  \",\"remediation\":\"x\"}").reply(DIAGNOSED);
        assertEquals(RcaResult.Outcome.DIAGNOSED, service(3).analyze(request()).outcome());
        assertEquals(2, model.calls.size());
    }
}
