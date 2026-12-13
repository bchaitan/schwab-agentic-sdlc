package dev.agentic.sdlc.agents;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Runs Maven on a workspace and reads the Surefire reports. Shared by the QA Engineer (full {@code mvn test}) and the
 * Software Engineer's per-task check (compile plus the task's own tests).
 */
final class MavenRunner {
    private static final Pattern SUITE = Pattern.compile("<testsuite[^>]*?tests=\"(\\d+)\"[^>]*?>");
    private static final Pattern ATTR = Pattern.compile("(tests|failures|errors|skipped)=\"(\\d+)\"");
    private static final Pattern CASE_FAIL = Pattern.compile(
            "<testcase[^>]*name=\"([^\"]+)\"[^>]*classname=\"([^\"]+)\"[^>]*>\\s*<(failure|error)(?:\\s[^>]*?message=\"([^\"]*)\")?", Pattern.DOTALL);

    /** Not instantiable: static members only. */
    private MavenRunner() {}

    /**
     * Outcome of one Maven run.
     *
     * @param finished   false if the build hit the timeout
     * @param exitCode   process exit code (-1 on timeout)
     * @param total      tests run
     * @param failed     failed tests
     * @param errors     tests in error
     * @param skipped    skipped tests
     * @param failures   failing test names with messages, plus a build-failure line when the build itself failed
     * @param tail       last 60 lines of output (JVM banner lines removed)
     * @param durationMs wall-clock time
     */
    record Result(boolean finished, int exitCode, int total, int failed, int errors, int skipped,
                  List<String> failures, String tail, long durationMs) {
        /** @return true if the build finished with exit code 0 */
        boolean ok() { return finished && exitCode == 0; }
    }

    /**
     * Runs {@code <maven> -B -q -f <workspace>/pom.xml <args>}.
     *
     * @param mavenCommand the Maven launcher, e.g. the project's wrapper
     * @param ws           workspace root (must contain pom.xml)
     * @param args         goals and properties, e.g. {@code test}
     * @param timeout      build timeout
     * @return the build outcome
     * @throws IOException          if the process cannot be started
     * @throws InterruptedException if interrupted while waiting
     */
    static Result run(List<String> mavenCommand, Path ws, List<String> args, Duration timeout) throws IOException, InterruptedException {
        deleteRecursively(ws.resolve("target/surefire-reports"));
        List<String> cmd = new ArrayList<>(mavenCommand);
        cmd.addAll(List.of("-B", "-q", "-f", ws.resolve("pom.xml").toString()));
        cmd.addAll(args);
        long start = System.currentTimeMillis();
        Process p = new ProcessBuilder(cmd).directory(ws.toFile()).redirectErrorStream(true).start();
        List<String> lines = new ArrayList<>();
        Thread reader = new Thread(() -> {
            try (var r = p.inputReader(StandardCharsets.UTF_8)) {
                String l;
                while ((l = r.readLine()) != null) synchronized (lines) { lines.add(l); }
            } catch (IOException ignored) {
                // process ended
            }
        });
        reader.start();
        boolean finished = p.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS);
        if (!finished) p.destroyForcibly();
        reader.join(5000);
        long duration = System.currentTimeMillis() - start;
        String tail;
        List<String> compileErrors;
        synchronized (lines) {
            // JVM banner lines ("Picked up JAVA_TOOL_OPTIONS ...") can carry host proxy settings: keep them out of artifacts,
            // and Maven's closing boilerplate would otherwise push the real errors out of the tail
            List<String> kept = lines.stream().filter(l -> !l.startsWith("Picked up ") && !BOILERPLATE.matcher(l).find()).toList();
            tail = String.join("\n", kept.subList(Math.max(0, kept.size() - 60), kept.size()));
            compileErrors = compileErrors(kept, ws);
        }
        int total = 0, failed = 0, errors = 0, skipped = 0;
        List<String> failures = new ArrayList<>(compileErrors);
        Path reports = ws.resolve("target/surefire-reports");
        if (Files.isDirectory(reports)) {
            try (Stream<Path> s = Files.list(reports)) {
                for (Path f : s.filter(x -> x.getFileName().toString().startsWith("TEST-") && x.toString().endsWith(".xml")).toList()) {
                    String xml = Files.readString(f);
                    Matcher sm = SUITE.matcher(xml);
                    if (sm.find()) {
                        Matcher am = ATTR.matcher(sm.group(0));
                        while (am.find()) {
                            int v = Integer.parseInt(am.group(2));
                            switch (am.group(1)) {
                                case "tests" -> total += v;
                                case "failures" -> failed += v;
                                case "errors" -> errors += v;
                                default -> skipped += v;
                            }
                        }
                    }
                    Matcher cm = CASE_FAIL.matcher(xml);
                    while (cm.find()) {
                        String msg = cm.group(2) + "#" + cm.group(1) + ": " + (cm.group(4) == null ? cm.group(3) : unescape(cm.group(4)));
                        int close = xml.indexOf("</" + cm.group(3) + ">", cm.end());
                        String cause = rootCause(close < 0 ? "" : xml.substring(cm.end(), close));
                        failures.add(cause == null ? msg : msg + " | root cause: " + cause);
                    }
                }
            }
        }
        if (!finished) failures.add("build timed out after " + timeout);
        int exit = finished ? p.exitValue() : -1;
        if (!finished || (exit != 0 && failed + errors == 0)) {
            failures.add("build failed (exit " + (finished ? exit : "timeout") + ") - see output tail");
        }
        return new Result(finished, exit, total, failed, errors, skipped, failures, tail, duration);
    }

    private static final Pattern BOILERPLATE = Pattern.compile(
            "^\\[ERROR\\] (-> \\[Help|To see the full stack trace|Re-run Maven|For more information about|\\[Help \\d\\] http|Failed to execute goal|\\s*$)");
    private static final Pattern COMPILE_ERROR = Pattern.compile("^\\[ERROR\\] (.+?\\.java):\\[(\\d+),\\d+\\] (.*)$");

    /**
     * Compiler errors as one line each, with the workspace-relative file, the line, the message and javac's
     * {@code symbol:} / {@code location:} details, deduplicated (Maven prints each error twice) and capped at 30.
     *
     * @param lines build output
     * @param ws    workspace root, stripped from absolute paths
     * @return e.g. {@code compile error src/main/java/a/B.java:52: cannot find symbol (symbol: method x(); location: class a.C)}
     */
    static List<String> compileErrors(List<String> lines, Path ws) {
        java.util.LinkedHashSet<String> out = new java.util.LinkedHashSet<>();
        String root = ws.toAbsolutePath().normalize().toString().replace('\\', '/');
        for (int i = 0; i < lines.size() && out.size() < 30; i++) {
            Matcher m = COMPILE_ERROR.matcher(lines.get(i));
            if (!m.find()) continue;
            String file = m.group(1).replace('\\', '/');
            if (file.startsWith(root + "/")) file = file.substring(root.length() + 1);
            int src = file.indexOf("src/");
            if (src > 0) file = file.substring(src);
            StringBuilder e = new StringBuilder("compile error " + file + ":" + m.group(2) + ": " + m.group(3).trim());
            List<String> details = new ArrayList<>();
            for (int j = i + 1; j < lines.size() && j <= i + 4; j++) {
                String d = lines.get(j).trim();
                if (d.startsWith("symbol:") || d.startsWith("location:") || d.startsWith("required:") || d.startsWith("found:")
                        || d.startsWith("reason:")) details.add(d.replaceAll("\\s+", " "));
                else break;
            }
            if (!details.isEmpty()) e.append(" (").append(String.join("; ", details)).append(")");
            out.add(e.toString());
        }
        return new ArrayList<>(out);
    }

    /**
     * The innermost {@code Caused by:} line of a stack trace. Spring wraps most startup problems in "Failed to load
     * ApplicationContext", whose message says nothing about the cause (a bad schema.sql line, a missing bean, a
     * missing property); the last cause in the trace does.
     *
     * @param trace stack trace text from a surefire report (XML-escaped)
     * @return that line without the "Caused by: " prefix, capped at 600 characters, or null if there is none
     */
    static String rootCause(String trace) {
        String last = null;
        for (String line : unescapeLines(trace).split("\n")) {
            String t = line.strip();
            if (t.startsWith("Caused by: ")) last = t.substring("Caused by: ".length());
        }
        if (last == null) return null;
        last = last.replaceAll("\\s+", " ");
        return last.length() > 600 ? last.substring(0, 597) + "..." : last;
    }

    private static String unescapeLines(String s) {
        return s.replace("&quot;", "\"").replace("&lt;", "<").replace("&gt;", ">").replace("&#10;", "\n").replace("&apos;", "'")
                .replace("<![CDATA[", "").replace("]]>", "").replace("&amp;", "&");
    }

    /**
     * @param s XML attribute text
     * @return the text unescaped, whitespace-collapsed and capped at 400 characters
     */
    private static String unescape(String s) {
        String u = s.replace("&quot;", "\"").replace("&lt;", "<").replace("&gt;", ">").replace("&#10;", " ").replace("&apos;", "'").replace("&amp;", "&");
        u = u.replaceAll("\\s+", " ").trim();
        return u.length() > 400 ? u.substring(0, 397) + "..." : u;
    }

    /**
     * @param p file or directory to delete; missing paths are ignored
     * @throws IOException if a file cannot be deleted
     */
    private static void deleteRecursively(Path p) throws IOException {
        if (!Files.exists(p)) return;
        try (Stream<Path> s = Files.walk(p)) {
            for (Path x : s.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(x);
        }
    }
}
