package ir.mehdiyasinzadeh.aiops.signature;

import java.util.List;

/** Class-name prefixes of frameworks, the JDK and drivers: frames that are rarely where the real bug is. */
public final class FrameworkPackages {

    private static final List<String> PREFIXES = List.of(
            "java.", "javax.", "jakarta.", "jdk.", "sun.", "com.sun.",
            "org.springframework.", "org.hibernate.", "org.apache.", "org.postgresql.", "org.h2.",
            "com.zaxxer.", "io.netty.", "io.micrometer.", "io.grpc.", "com.fasterxml.", "tools.jackson.",
            "reactor.", "kotlin.", "org.eclipse.", "org.jboss.", "ch.qos.logback.", "org.slf4j.",
            "org.aspectj.", "okhttp3.", "okio.", "oracle.jdbc.", "com.mysql.", "org.mariadb.", "com.microsoft.sqlserver.");

    private FrameworkPackages() {
    }

    /** True for framework/JDK classes and for AspectJ-generated closures, which only add noise to a trace. */
    public static boolean isFramework(String className) {
        if (className.contains("$AjcClosure") || className.contains("$$EnhancerBySpringCGLIB$$")
                || className.contains("$$FastClassBySpringCGLIB$$")) {
            return true;
        }
        for (String prefix : PREFIXES) {
            if (className.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }
}
