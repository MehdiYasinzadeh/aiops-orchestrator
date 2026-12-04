package ir.mehdiyasinzadeh.aiops.rca;

import ir.mehdiyasinzadeh.aiops.ingestion.model.NormalizedLogEvent;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class StackTraceCompactorTest {

    private static List<String> realTrace() throws Exception {
        List<String> lines = Arrays.asList(Files.readString(Path.of("src/test/resources/rca/jdbc-acquire.txt")).split("\\R"));
        return lines.subList(1, lines.size());
    }

    @Test
    void keepsCauseChainAndApplicationFramesButDropsFrameworkNoise() throws Exception {
        List<String> trace = realTrace();
        String compact = StackTraceCompactor.compact(trace, 4000);

        assertThat(compact).contains("JpaSystemException").contains("Caused by: javax.persistence.PersistenceException");
        assertThat(compact).contains("com.acme.service.dao.impl.core.HibernateDaoService.findByNamedQuery");
        assertThat(compact).contains("framework frames omitted").doesNotContain("AjcClosure");
        assertThat(compact.length()).isLessThan(String.join("\n", trace).length());
    }

    @Test
    void staysWithinBudgetAndStillKeepsEveryExceptionHeader() {
        List<String> trace = new ArrayList<>();
        trace.add("java.lang.IllegalStateException: top");
        for (int i = 0; i < 200; i++) {
            trace.add("\tat com.acme.Service.step" + i + "(Service.java:" + i + ")");
        }
        trace.add("Caused by: java.io.IOException: disk full");
        for (int i = 0; i < 200; i++) {
            trace.add("\tat com.acme.Repo.write" + i + "(Repo.java:" + i + ")");
        }
        String compact = StackTraceCompactor.compact(trace, 1500);

        assertThat(compact.length()).isLessThanOrEqualTo(1500 + " ...[truncated]".length());
        assertThat(compact).contains("IllegalStateException: top").contains("Caused by: java.io.IOException: disk full");
    }

    @Test
    void extractsDeepestExceptionAndFirstApplicationFrame() throws Exception {
        List<String> trace = realTrace();
        assertThat(StackTraceCompactor.rootExceptionLine(trace)).contains("Unable to acquire JDBC Connection");
        assertThat(StackTraceCompactor.firstApplicationFrame(trace)).startsWith("com.acme.service.dao.impl.core.HibernateDaoService.findByNamedQuery");
        assertThat(StackTraceCompactor.rootExceptionLine(List.of("\tat a.B.c(B.java:1)"))).isNull();
    }

    @Test
    void otherErrorsInTheContextCollapseToATypeMarker() {
        String other = "[ERROR] [t] com.acme.Svc - Failed to execute query\n"
                + "java.sql.SQLException: ERROR: syntax error at or near \"WHERE\"\n"
                + "\tat com.acme.Svc.run(Svc.java:7)";
        String line = RcaPrompts.contextLine(other);

        assertThat(line).contains("OTHER ERROR EVENT").contains("SQLException")
                .doesNotContain("syntax").doesNotContain("Svc.run").doesNotContain("Failed to execute");
        assertThat(RcaPrompts.contextLine("[INFO] plain line")).isEqualTo("[INFO] plain line");
    }

    @Test
    void failingEventPromptCarriesCompactedTraceAndKeyFacts() throws Exception {
        NormalizedLogEvent event = new NormalizedLogEvent(null, "svc", "prod", "ERROR", "t", "l", "boom", realTrace(), "TEST");
        String text = RcaPrompts.failingEvent(event);

        assertThat(text).startsWith("FAILING EVENT").contains("KEY FACTS").contains("Deepest exception:")
                .contains("First application frame: com.acme");
    }
}
