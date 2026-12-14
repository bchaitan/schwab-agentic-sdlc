package dev.agentic.sdlc.policy;

import dev.agentic.sdlc.model.Artifacts.Finding;
import dev.agentic.sdlc.workspace.Workspace;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Policy guardrails for security, compliance and change control. These run as
 * deterministic exit-gate checks, independent of any agent prompt, so an agent
 * cannot argue its way past them. HIGH findings block; MEDIUM raise risk and so
 * pull a human into the loop; LOW are reported.
 */
public final class PolicyEngine {

    /** Blocking severity: fails the security gate. */
    public static final String HIGH = "HIGH";
    /** Raises the stage's risk but does not block. */
    public static final String MEDIUM = "MEDIUM";
    /** Informational. */
    public static final String LOW = "LOW";

    /** One regex rule; {@code mainSourcesOnly} limits it to {@code src/main/} files. */
    private record Rule(String id, String severity, Pattern pattern, String message, boolean mainSourcesOnly) {}

    private static final List<Rule> CODE_RULES = List.of(
            new Rule("SEC-SECRET-AWS", HIGH, Pattern.compile("AKIA[0-9A-Z]{16}"), "AWS access key literal", false),
            new Rule("SEC-SECRET-ANTHROPIC", HIGH, Pattern.compile("sk-ant-[A-Za-z0-9_\\-]{16,}"), "Anthropic API key literal", false),
            new Rule("SEC-PRIVATE-KEY", HIGH, Pattern.compile("-----BEGIN (RSA |EC |OPENSSH )?PRIVATE KEY-----"), "private key material", false),
            new Rule("SEC-HARDCODED-CREDENTIAL", HIGH,
                    Pattern.compile("(?i)(password|passwd|secret|api[_-]?key|access[_-]?token)\\s*[=:]\\s*\"[^\"\\s$]{8,}\""),
                    "hard-coded credential", true),
            new Rule("SEC-COMMAND-EXEC", HIGH, Pattern.compile("Runtime\\.getRuntime\\(\\)\\.exec\\(|new\\s+ProcessBuilder\\("),
                    "OS command execution", true),
            new Rule("SEC-SQL-CONCAT", HIGH,
                    Pattern.compile("(createQuery|createNativeQuery|executeQuery|executeUpdate|prepareStatement|queryForObject|query|update|execute)\\(\\s*\"[^\"]*\"\\s*\\+"),
                    "SQL built by string concatenation (use bind parameters)", true),
            new Rule("SEC-DESERIALIZATION", HIGH, Pattern.compile("new\\s+ObjectInputStream\\("), "unsafe Java deserialization", true),
            new Rule("SEC-TRUST-ALL", HIGH, Pattern.compile("(?i)trustall|NoopHostnameVerifier|ALLOW_ALL_HOSTNAME"), "TLS verification disabled", true),
            new Rule("SEC-WEAK-RANDOM", MEDIUM, Pattern.compile("new\\s+Random\\(|Math\\.random\\("),
                    "non-cryptographic RNG (use SecureRandom for identifiers)", true),
            new Rule("SEC-CORS-WILDCARD", MEDIUM, Pattern.compile("allowedOrigins\\(\\s*\"\\*\"|@CrossOrigin\\(\\s*(origins\\s*=\\s*)?\"\\*\""),
                    "CORS allows any origin", true),
            new Rule("SEC-STACKTRACE", LOW, Pattern.compile("\\.printStackTrace\\(\\)"), "stack trace printed (use logger)", true));

    /** Paths agents may never change without an explicit human-owned change. */
    public static final List<String> PROTECTED_PREFIXES = List.of(".github/", ".mvn/", "mvnw", "policy/", "infra/");

    /** Compliance: dependencies an agent may add without HIGH risk. */
    public static final Set<String> DEPENDENCY_ALLOWLIST = Set.of(
            "spring-boot-starter-web", "spring-boot-starter-validation", "spring-boot-starter-actuator",
            "spring-boot-starter-jdbc", "spring-boot-starter-test", "spring-boot-starter-data-jpa",
            "h2", "jackson-databind", "junit-jupiter", "assertj-core", "mockito-core", "micrometer-core",
            // production databases and schema migrations: MySQL (the default for production), PostgreSQL, Flyway
            "mysql-connector-j", "postgresql", "flyway-core", "flyway-mysql", "flyway-database-postgresql");

    private static final Pattern DEP_ARTIFACT = Pattern.compile(
            "<dependency>\\s*<groupId>[^<]+</groupId>\\s*<artifactId>([^<]+)</artifactId>", Pattern.DOTALL);

    /**
     * Runs the code rules over the given text files and checks any pom.xml against the dependency allowlist.
     *
     * @param ws    workspace to read from
     * @param paths workspace-relative paths to scan; missing and binary files are skipped
     * @return all findings, one per matching line
     */
    public List<Finding> scan(Workspace ws, Collection<String> paths) {
        List<Finding> out = new ArrayList<>();
        for (String path : paths) {
            if (!ws.exists(path)) continue;
            boolean isText = path.endsWith(".java") || path.endsWith(".properties") || path.endsWith(".yml")
                    || path.endsWith(".yaml") || path.endsWith(".xml") || path.endsWith(".md") || path.endsWith(".json");
            if (!isText) continue;
            String content = ws.read(path);
            boolean main = path.contains("src/main/");
            String[] lines = content.split("\n", -1);
            for (int i = 0; i < lines.length; i++) {
                for (Rule r : CODE_RULES) {
                    if (r.mainSourcesOnly() && !main) continue;
                    if (r.pattern().matcher(lines[i]).find()) {
                        out.add(new Finding(r.id(), r.severity(), path, i + 1, r.message()));
                    }
                }
            }
            if (path.equals("pom.xml") || path.endsWith("/pom.xml")) out.addAll(dependencyFindings(path, content));
        }
        return out;
    }

    /**
     * @param path pom.xml path (for the finding)
     * @param pom  pom.xml content
     * @return a HIGH finding for each dependency not on {@link #DEPENDENCY_ALLOWLIST}
     */
    List<Finding> dependencyFindings(String path, String pom) {
        List<Finding> out = new ArrayList<>();
        Matcher m = DEP_ARTIFACT.matcher(pom);
        while (m.find()) {
            String artifact = m.group(1).trim();
            if (!DEPENDENCY_ALLOWLIST.contains(artifact)) {
                out.add(new Finding("COMP-DEPENDENCY-NOT-ALLOWLISTED", HIGH, path, lineOf(pom, m.start()),
                        "dependency '" + artifact + "' is not on the approved allowlist"));
            }
        }
        return out;
    }

    /** Change-control check over the set of paths a stage changed. */
    public List<Finding> changeControl(Collection<String> changedPaths, int changedLines, int maxChangedLines) {
        List<Finding> out = new ArrayList<>();
        for (String p : changedPaths) {
            for (String prefix : PROTECTED_PREFIXES) {
                if (p.startsWith(prefix)) out.add(new Finding("CC-PROTECTED-PATH", HIGH, p, 0, "protected path changed by an agent"));
            }
        }
        if (changedLines > maxChangedLines) {
            out.add(new Finding("CC-CHANGE-SIZE", HIGH, "*", 0,
                    "change of " + changedLines + " lines exceeds the limit of " + maxChangedLines));
        }
        return out;
    }

    /**
     * @param findings findings to check
     * @return true if any finding is HIGH severity
     */
    public static boolean blocking(List<Finding> findings) {
        return findings.stream().anyMatch(f -> HIGH.equals(f.severity()));
    }

    /**
     * @param s      text
     * @param offset character offset
     * @return the 1-based line number of the offset
     */
    private static int lineOf(String s, int offset) {
        int line = 1;
        for (int i = 0; i < offset && i < s.length(); i++) if (s.charAt(i) == '\n') line++;
        return line;
    }
}
