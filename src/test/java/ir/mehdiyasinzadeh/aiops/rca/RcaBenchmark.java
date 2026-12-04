package ir.mehdiyasinzadeh.aiops.rca;

import ir.mehdiyasinzadeh.aiops.context.RollingContextBuffer;
import ir.mehdiyasinzadeh.aiops.ingestion.model.NormalizedLogEvent;
import ir.mehdiyasinzadeh.aiops.signature.ErrorSignatureExtractor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Quality benchmark for the root-cause analysis against a REAL Ollama server. Not part of the normal test run.
 *
 *   AIOPS_RCA_BENCHMARK=true AIOPS_LLM_BASE_URL=http://host:11434 [AIOPS_LLM_MODEL=...] [AIOPS_RCA_BENCHMARK_LABEL=baseline] \
 *     ./mvnw test -Dtest=RcaBenchmark
 *
 * Each case replays real log events into the context buffer, analyses one failing event and checks the answer:
 * it must mention the real cause and must NOT drag in unrelated errors that happen to sit in the surrounding lines.
 * The report is written to target/rca-benchmark-<label>.md.
 */
@EnabledIfEnvironmentVariable(named = "AIOPS_RCA_BENCHMARK", matches = "true")
@SpringBootTest(properties = "aiops.llm.enabled=false")
class RcaBenchmark {

    private static final ErrorSignatureExtractor SIGNATURES = new ErrorSignatureExtractor();

    @DynamicPropertySource
    static void ollama(DynamicPropertyRegistry registry) {
        registry.add("spring.ai.ollama.base-url", () -> env("AIOPS_LLM_BASE_URL", "http://localhost:11434"));
        registry.add("spring.ai.ollama.chat.options.model", () -> env("AIOPS_LLM_MODEL", "qwen2.5-coder:7b"));
        registry.add("spring.ai.ollama.chat.options.temperature", () -> "0.1");
        registry.add("spring.ai.ollama.chat.options.num-ctx", () -> env("AIOPS_LLM_NUM_CTX", "8192"));
    }

    @Autowired
    private SpringAiRcaModel model;
    @Autowired
    private ObjectMapper mapper;

    record Case(String name, List<NormalizedLogEvent> events, int failingIndex, String mustMention, String mustNotMention) {
    }

    record Row(String name, boolean cause, boolean clean, int turns, long millis, String rootCause, String remediation) {
        int score() {
            return (cause ? 1 : 0) + (clean ? 1 : 0);
        }
    }

    @Test
    void run() throws Exception {
        List<Case> cases = new ArrayList<>(demoBurstCases());
        cases.add(jdbcAcquireCase());

        List<Row> rows = new ArrayList<>();
        for (Case c : cases) {
            RollingContextBuffer buffer = new RollingContextBuffer(500, 10);
            long failingSeq = 0;
            for (int i = 0; i < c.events().size(); i++) {
                long seq = buffer.append(c.events().get(i));
                if (i == c.failingIndex()) {
                    failingSeq = seq;
                }
            }
            NormalizedLogEvent failing = c.events().get(c.failingIndex());
            var service = new RootCauseAnalysisService(model, buffer, mapper, 3, 30, 10, 50, 150);
            long t0 = System.currentTimeMillis();
            RcaResult result = service.analyze(new RcaRequest(failing.serviceName(), SIGNATURES.extract(failing), failingSeq, failing));
            long ms = System.currentTimeMillis() - t0;

            String answer = result.rootCause() + "\n" + result.remediation();
            boolean cause = Pattern.compile(c.mustMention()).matcher(answer).find();
            boolean clean = c.mustNotMention().isEmpty() || !Pattern.compile(c.mustNotMention()).matcher(answer).find();
            rows.add(new Row(c.name(), cause, clean, result.turns(), ms, result.rootCause(), result.remediation()));
            System.out.printf("[bench] %-22s cause=%s clean=%s turns=%d %dms%n", c.name(), cause, clean, result.turns(), ms);
        }

        StringBuilder md = new StringBuilder("# RCA benchmark\n\n");
        md.append("model: ").append(env("AIOPS_LLM_MODEL", "qwen2.5-coder:7b")).append("\n\n");
        md.append("| case | mentions real cause | no unrelated errors | turns | ms |\n|---|---|---|---|---|\n");
        int total = 0;
        for (Row r : rows) {
            total += r.score();
            md.append("| ").append(r.name()).append(" | ").append(r.cause() ? "yes" : "NO").append(" | ")
                    .append(r.clean() ? "yes" : "NO").append(" | ").append(r.turns()).append(" | ").append(r.millis()).append(" |\n");
        }
        md.append("\n**Score: ").append(total).append(" / ").append(rows.size() * 2).append("**\n");
        for (Row r : rows) {
            md.append("\n## ").append(r.name()).append("\n\nRoot cause: ").append(r.rootCause()).append("\n\nRemediation:\n")
                    .append(r.remediation()).append("\n");
        }
        Path out = Path.of("target", "rca-benchmark-" + env("AIOPS_RCA_BENCHMARK_LABEL", "run") + ".md");
        Files.writeString(out, md.toString());
        System.out.println("[bench] SCORE " + total + "/" + rows.size() * 2 + " -> " + out);
    }

    /** Real events captured from the demo client; the three errors are unrelated and sit next to each other. */
    private List<Case> demoBurstCases() throws Exception {
        JsonNode root = mapper.readTree(Files.readString(Path.of("src/test/resources/rca/demo-burst.json")));
        List<NormalizedLogEvent> events = new ArrayList<>();
        for (JsonNode n : root) {
            events.add(parseFormatted(n.get("level").asString(), n.get("line").asString(), "checkout-service"));
        }
        List<Case> cases = new ArrayList<>();
        for (int i = 0; i < events.size(); i++) {
            String msg = events.get(i).message() + String.join("\n", events.get(i).stackTrace());
            if (!"ERROR".equals(events.get(i).level())) {
                continue;
            }
            if (msg.contains("syntax error")) {
                cases.add(new Case("demo-sql-syntax", events, i,
                        "(?i)syntax|WHERE|invalid sql|malformed|incomplete", "(?i)NullPointer|trim\\(|targetPayload|Hikari|pool|timed out"));
            } else if (msg.contains("Hikari")) {
                cases.add(new Case("demo-hikari-timeout", events, i,
                        "(?i)pool|connection", "(?i)NullPointer|syntax|trim\\(|targetPayload|WHERE"));
            } else if (msg.contains("NullPointer")) {
                cases.add(new Case("demo-null-pointer", events, i,
                        "(?i)null", "(?i)syntax|WHERE|Hikari|pool|timed out"));
            }
        }
        return cases;
    }

    /** A real production stack trace (Spring/Hibernate), with a few synthetic INFO lines from the same thread around it. */
    private Case jdbcAcquireCase() throws Exception {
        String thread = "billing-batch-thread-9";
        List<NormalizedLogEvent> events = new ArrayList<>();
        for (String msg : List.of(
                "NightlyInvoiceDraftSchedule started, fetching pending invoices",
                "Opening transaction for getPendingInvoices",
                "Executing named query Invoice.findNotProcessed")) {
            events.add(new NormalizedLogEvent(Instant.now(), "billing-batch", "prod", "INFO", thread, "", msg, List.of(), "TEST"));
        }
        List<String> lines = Arrays.asList(Files.readString(Path.of("src/test/resources/rca/jdbc-acquire.txt")).split("\\R"));
        String header = lines.getFirst();
        events.add(new NormalizedLogEvent(Instant.now(), "billing-batch", "prod", "ERROR", thread, "",
                header.substring(header.indexOf("ERROR") + 6), lines.subList(1, lines.size()), "TEST"));
        int failing = events.size() - 1;
        events.add(new NormalizedLogEvent(Instant.now(), "billing-batch", "prod", "INFO", thread, "",
                "Next scheduled run of NightlyInvoiceDraftSchedule in 60 seconds", List.of(), "TEST"));
        return new Case("jdbc-acquire-real", events, failing,
                "(?i)(acquire|obtain|get).{0,40}connection|connection pool|database", "(?i)NullPointer|syntax error");
    }

    private static NormalizedLogEvent parseFormatted(String level, String formatted, String service) {
        List<String> lines = Arrays.asList(formatted.split("\\R"));
        String first = lines.getFirst();
        String body = first.replaceFirst("^\\[[A-Z]+\\] ", "");
        String thread = "unknown";
        if (body.startsWith("[")) {
            thread = body.substring(1, body.indexOf(']'));
            body = body.substring(body.indexOf(']') + 2);
        }
        String logger = "";
        int dash = body.indexOf(" - ");
        if (dash > 0) {
            logger = body.substring(0, dash);
            body = body.substring(dash + 3);
        }
        return new NormalizedLogEvent(Instant.now(), service, "prod", level, thread, logger, body,
                lines.size() > 1 ? lines.subList(1, lines.size()) : List.of(), "TEST");
    }

    private static String env(String name, String fallback) {
        String v = System.getenv(name);
        return v == null || v.isBlank() ? fallback : v;
    }
}
