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
        synchronized (lines) {
            // JVM banner lines ("Picked up JAVA_TOOL_OPTIONS ...") can carry host proxy settings: keep them out of artifacts
            List<String> kept = lines.stream().filter(l -> !l.startsWith("Picked up ")).toList();
            tail = String.join("\n", kept.subList(Math.max(0, kept.size() - 60), kept.size()));
        }
        int total = 0, failed = 0, errors = 0, skipped = 0;
        List<String> failures = new ArrayList<>();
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
                    while (cm.find()) failures.add(cm.group(2) + "#" + cm.group(1) + ": " + (cm.group(4) == null ? cm.group(3) : unescape(cm.group(4))));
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
