package ir.mehdiyasinzadeh.aiops.rca;

import ir.mehdiyasinzadeh.aiops.context.RollingContextBuffer;
import ir.mehdiyasinzadeh.aiops.context.RollingContextBuffer.Slice;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Multi-turn root-cause analysis (SDD "Agentic Multi-Turn Controller").
 *
 * The model receives the failing event plus surrounding lines. If it answers NEED_MORE_LOGS it names a
 * direction and a count; THIS class fetches those lines from the {@link RollingContextBuffer} and sends them
 * back, up to {@code max-turns}. The loop, the limits and the fetching stay in our code so the behaviour is
 * deterministic and bounded, whatever model sits behind {@link RcaModel}.
 */
@Slf4j
@Service
public class RootCauseAnalysisService {

    private static final Pattern THINK_BLOCK = Pattern.compile("(?s)<think>.*?</think>");
    private static final Pattern CODE_FENCE = Pattern.compile("(?s)^\\s*```(?:json)?\\s*(.*?)\\s*```\\s*$");

    private final RcaModel model;
    private final RollingContextBuffer buffer;
    private final ObjectMapper objectMapper;
    private final int maxTurns;
    private final int contextBefore;
    private final int contextAfter;
    private final int perRequestMaxLines;
    private final int maxExtraLines;

    public RootCauseAnalysisService(
            RcaModel model, RollingContextBuffer buffer, ObjectMapper objectMapper,
            @Value("${aiops.llm.max-turns:3}") int maxTurns,
            @Value("${aiops.llm.context-before:30}") int contextBefore,
            @Value("${aiops.llm.context-after:10}") int contextAfter,
            @Value("${aiops.llm.per-request-max-lines:50}") int perRequestMaxLines,
            @Value("${aiops.llm.max-extra-lines:150}") int maxExtraLines) {
        this.model = model;
        this.buffer = buffer;
        this.objectMapper = objectMapper;
        this.maxTurns = Math.max(1, maxTurns);
        this.contextBefore = Math.max(0, contextBefore);
        this.contextAfter = Math.max(0, contextAfter);
        this.perRequestMaxLines = Math.max(1, perRequestMaxLines);
        this.maxExtraLines = Math.max(0, maxExtraLines);
    }

    public RcaResult analyze(RcaRequest request) {
        String service = request.serviceName();
        long seq = request.sequence();

        Slice before = seq > 0 ? buffer.slice(service, seq - contextBefore, seq - 1) : Slice.EMPTY;
        Slice after = seq > 0 ? buffer.slice(service, seq + 1, seq + contextAfter) : Slice.EMPTY;
        long includedFrom = before.isEmpty() ? seq : before.startSeq();
        long includedTo = after.isEmpty() ? seq : after.endSeq();

        List<ChatTurn> conversation = new ArrayList<>();
        conversation.add(ChatTurn.system(RcaPrompts.SYSTEM));
        conversation.add(ChatTurn.user(RcaPrompts.initialUserMessage(
                request, before.lines(), after.lines(), maxTurns == 1)));

        int extraLines = 0;
        for (int turn = 1; turn <= maxTurns; turn++) {
            RcaModelOutput output = askModel(conversation);
            if (output == null) {
                return inconclusive("The model did not return a valid answer", turn);
            }
            if (output.status() == RcaStatus.DIAGNOSED) {
                return new RcaResult(RcaResult.Outcome.DIAGNOSED, output.rootCause().trim(),
                        nullToEmpty(output.remediation()).trim(), turn);
            }
            if (turn == maxTurns) {
                break; // asked for more logs on the final turn despite the instruction
            }

            // NEED_MORE_LOGS: fetch the requested lines from the buffer and continue the conversation.
            int wanted = clamp(output.moreLogsCount() == null ? 20 : output.moreLogsCount(), 1, perRequestMaxLines);
            wanted = Math.min(wanted, Math.max(0, maxExtraLines - extraLines));
            RcaModelOutput.Direction direction = output.moreLogsDirection() == null
                    ? RcaModelOutput.Direction.BEFORE : output.moreLogsDirection();

            List<String> older = null;
            List<String> newer = null;
            if (direction != RcaModelOutput.Direction.AFTER) {
                Slice slice = wanted > 0 && seq > 0 ? buffer.slice(service, includedFrom - wanted, includedFrom - 1) : Slice.EMPTY;
                older = slice.lines();
                if (!slice.isEmpty()) {
                    includedFrom = slice.startSeq();
                }
            }
            if (direction != RcaModelOutput.Direction.BEFORE) {
                Slice slice = wanted > 0 && seq > 0 ? buffer.slice(service, includedTo + 1, includedTo + wanted) : Slice.EMPTY;
                newer = slice.lines();
                if (!slice.isEmpty()) {
                    includedTo = slice.endSeq();
                }
            }
            extraLines += (older == null ? 0 : older.size()) + (newer == null ? 0 : newer.size());

            log.debug("RCA {}: model requested {} {} lines ({} supplied)", request.signature(), wanted, direction,
                    (older == null ? 0 : older.size()) + (newer == null ? 0 : newer.size()));
            conversation.add(ChatTurn.user(RcaPrompts.moreLogsMessage(
                    direction.name(), older, newer, turn + 1 == maxTurns)));
        }
        return inconclusive("The model kept requesting more logs than allowed", maxTurns);
    }

    /** One model call; on an unparsable reply, asks once more for valid JSON. Returns null if it still fails. */
    private RcaModelOutput askModel(List<ChatTurn> conversation) {
        String reply = model.complete(conversation);
        RcaModelOutput output = parse(reply);
        if (output != null) {
            conversation.add(ChatTurn.assistant(reply));
            return output;
        }
        log.debug("Unparsable model reply, requesting a repair: {}", RcaPrompts.clip(reply, 200));
        List<ChatTurn> repair = new ArrayList<>(conversation);
        repair.add(ChatTurn.assistant(reply));
        repair.add(ChatTurn.user(RcaPrompts.REPAIR_NOTE));
        String second = model.complete(repair);
        output = parse(second);
        if (output != null) {
            conversation.add(ChatTurn.assistant(second));
        }
        return output;
    }

    RcaModelOutput parse(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String text = THINK_BLOCK.matcher(raw).replaceAll("").trim();
        var fence = CODE_FENCE.matcher(text);
        if (fence.matches()) {
            text = fence.group(1);
        }
        try {
            RcaModelOutput output = objectMapper.readValue(text, RcaModelOutput.class);
            if (output.status() == null) {
                return null;
            }
            if (output.status() == RcaStatus.DIAGNOSED && (output.rootCause() == null || output.rootCause().isBlank())) {
                return null;
            }
            return output;
        } catch (Exception ex) {
            return null;
        }
    }

    private RcaResult inconclusive(String reason, int turns) {
        return new RcaResult(RcaResult.Outcome.INCONCLUSIVE,
                "Analysis inconclusive: " + reason + ".", "Review the raw stack trace and surrounding logs manually.", turns);
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    private static String nullToEmpty(String s) {
        return s == null ? "" : s;
    }
}
