package dev.agentic.sdlc.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.agentic.sdlc.cli.SdlcCli;
import dev.agentic.sdlc.engine.*;
import dev.agentic.sdlc.graph.PipelineGraph;
import dev.agentic.sdlc.graph.StageSpec;
import dev.agentic.sdlc.graph.StageStatus;
import dev.agentic.sdlc.llm.LlmException;
import dev.agentic.sdlc.llm.ProviderCatalog;
import dev.agentic.sdlc.llm.ProviderKeys;
import dev.agentic.sdlc.llm.LlmGateway;
import dev.agentic.sdlc.report.ArtifactMarkdown;
import dev.agentic.sdlc.report.Metrics;
import dev.agentic.sdlc.report.RunReport;
import dev.agentic.sdlc.workspace.Workspace;
import dev.agentic.sdlc.store.RunStore;
import dev.agentic.sdlc.util.Json;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Web console backend: a small REST API over the same RunStore and Orchestrator the CLI uses, plus static hosting
 * of the Angular UI. Runs execute on a background thread per run; the UI polls state and the event log.
 * Binds to localhost only: it is a demo console, not a multi-user service.
 */
public final class ApiServer {

    private final Path home;
    private final int port;
    private final Path uiDir;
    private final RunStore store;
    private final PipelineGraph graph = PipelineGraph.defaultSdlc();
    private final ExecutorService pool = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "run-executor");
        t.setDaemon(true);
        return t;
    });
    private final Map<String, Future<?>> active = new ConcurrentHashMap<>();
    /** The gateway each run's latest orchestrator uses, so a model switch reaches a run that is executing. */
    private final Map<String, LlmGateway> gateways = new ConcurrentHashMap<>();
    private final Map<String, Deque<String>> console = new ConcurrentHashMap<>();
    private HttpServer http;

    /**
     * @param home  project root (scenarios/ and runs/)
     * @param port  port to listen on (bound to 127.0.0.1 only)
     * @param uiDir folder to serve the UI from, or {@code null} to use the copy bundled in the jar
     */
    public ApiServer(Path home, int port, Path uiDir) {
        this.home = home;
        this.port = port;
        this.uiDir = uiDir;
        this.store = new RunStore(home.resolve("runs").resolve("sdlc.db"));
        this.routes = buildRoutes();
    }

    /**
     * Starts listening: {@code /api/*} goes to the REST handlers, everything else to the static UI.
     *
     * @throws IOException if the port cannot be bound
     */
    public void start() throws IOException {
        http = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
        http.setExecutor(Executors.newFixedThreadPool(8));
        http.createContext("/api/", this::api);
        http.createContext("/", this::staticFiles);
        http.start();
    }

    /** Asks every executing run to safe-stop, stops the HTTP server and closes the store. */
    public void stop() {
        for (String runId : active.keySet()) store.setStopRequested(runId, true);
        if (http != null) http.stop(0);
        pool.shutdown();
        store.close();
    }

    // ================================================================ routing

    /** One REST route: method, path regex and handler. */
    private record Route(String method, Pattern path, Handler handler) {}

    /** Handles a matched route; the returned object is serialized to JSON. */
    @FunctionalInterface
    private interface Handler {
        /**
         * @param m     path match (groups hold ids)
         * @param body  parsed JSON body, or {@code null}
         * @param query query parameters
         * @return the response object
         * @throws Exception mapped to 400, 404, 409 or 500 by {@link #api}
         */
        Object handle(Matcher m, JsonNode body, Map<String, String> query) throws Exception;
    }

    private final List<Route> routes;

    /**
     * @return the REST API: health, providers and keys, graph, scenarios, runs (start, detail, events, artifacts,
     * decisions, metrics, model calls, report, commits) and run actions (approve, reject, clarify, amend, stop, resume, retry)
     */
    private List<Route> buildRoutes() {
        return List.of(
            get("/api/health", (m, b, q) -> Map.of("status", "UP", "liveModeAvailable", ProviderCatalog.anyLive())),
            get("/api/providers", (m, b, q) -> ProviderCatalog.describe()),
            post("/api/providers/(claude|openai|gemini|copilot)/key", (m, b, q) -> saveKey(m.group(1), b)),
            post("/api/providers/(claude|openai|gemini|copilot)/forget", (m, b, q) -> { ProviderKeys.forget(m.group(1)); return Map.of("ok", true); }),
            get("/api/providers/(claude|openai|gemini|copilot)/models", (m, b, q) -> listModels(m.group(1))),
            get("/api/graph", (m, b, q) -> graphJson()),
            get("/api/scenarios", (m, b, q) -> scenarios()),
            get("/api/runs", (m, b, q) -> runs()),
            post("/api/runs", (m, b, q) -> startRun(b)),
            get("/api/runs/([^/]+)", (m, b, q) -> runDetail(m.group(1))),
            get("/api/runs/([^/]+)/events", (m, b, q) -> events(m.group(1), Long.parseLong(q.getOrDefault("after", "0")))),
            get("/api/runs/([^/]+)/artifacts", (m, b, q) -> store.artifactHistory(m.group(1))),
            get("/api/runs/([^/]+)/artifacts/([0-9a-f]+)", (m, b, q) -> rawJson(store.artifactJson(m.group(1), m.group(2))
                    .orElseThrow(() -> new NoSuchElementException("no artifact " + m.group(2))))),
            get("/api/runs/([^/]+)/artifacts/([0-9a-f]+)/markdown", (m, b, q) -> artifactMarkdown(m.group(1), m.group(2))),
            get("/api/runs/([^/]+)/decisions", (m, b, q) -> decisions(m.group(1))),
            get("/api/runs/([^/]+)/metrics", (m, b, q) -> Metrics.compute(store, m.group(1))),
            get("/api/runs/([^/]+)/llm", (m, b, q) -> store.llmCalls(m.group(1))),
            get("/api/runs/([^/]+)/report", (m, b, q) -> report(m.group(1))),
            get("/api/runs/([^/]+)/commits", (m, b, q) -> commits(m.group(1))),
            get("/api/runs/([^/]+)/download", (m, b, q) -> download(m.group(1), q.get("stage"))),
            get("/api/audit/verify", (m, b, q) -> verifyAudit()),
            post("/api/runs/([^/]+)/approve", (m, b, q) -> decide(m.group(1), b, true)),
            post("/api/runs/([^/]+)/reject", (m, b, q) -> decide(m.group(1), b, false)),
            post("/api/runs/([^/]+)/clarify", (m, b, q) -> clarify(m.group(1), b)),
            post("/api/runs/([^/]+)/amend", (m, b, q) -> amend(m.group(1), b)),
            post("/api/runs/([^/]+)/stop", (m, b, q) -> stopRun(m.group(1), b)),
            post("/api/runs/([^/]+)/model", (m, b, q) -> switchModel(m.group(1), b)),
            post("/api/runs/([^/]+)/resume", (m, b, q) -> resume(m.group(1))),
            post("/api/runs/([^/]+)/retry", (m, b, q) -> retry(m.group(1), b)));
    }

    /**
     * @param p path regex
     * @param h handler
     * @return a GET route
     */
    private static Route get(String p, Handler h) {
        return new Route("GET", Pattern.compile(p), h);
    }

    /**
     * @param p path regex
     * @param h handler
     * @return a POST route
     */
    private static Route post(String p, Handler h) {
        return new Route("POST", Pattern.compile(p), h);
    }

    /**
     * Dispatches an API request and maps exceptions to status codes: not found 404, bad input 400, wrong state 409, other 500.
     *
     * @param ex the exchange
     * @throws IOException if the response cannot be written
     */
    private void api(HttpExchange ex) throws IOException {
        try {
            String path = ex.getRequestURI().getPath();
            if (ex.getRequestMethod().equals("OPTIONS")) {
                send(ex, 204, "", "text/plain");
                return;
            }
            for (Route r : routes) {
                if (!r.method().equals(ex.getRequestMethod())) continue;
                Matcher m = r.path().matcher(path);
                if (!m.matches()) continue;
                JsonNode body = null;
                if (r.method().equals("POST")) {
                    byte[] bytes = ex.getRequestBody().readAllBytes();
                    body = bytes.length == 0 ? Json.mapper().createObjectNode() : Json.mapper().readTree(bytes);
                }
                Object result = r.handler().handle(m, body, query(ex));
                if (result instanceof RawJson raw) send(ex, 200, raw.json(), "application/json");
                else if (result instanceof Download d) {
                    ex.getResponseHeaders().set("Content-Disposition", "attachment; filename=\"" + d.filename() + "\"");
                    send(ex, 200, d.bytes(), d.contentType());
                }
                else send(ex, 200, Json.write(result), "application/json");
                return;
            }
            sendError(ex, 404, "no route for " + ex.getRequestMethod() + " " + path);
        } catch (NoSuchElementException | IllegalArgumentException e) {
            sendError(ex, e instanceof NoSuchElementException ? 404 : 400, e.getMessage());
        } catch (IllegalStateException e) {
            sendError(ex, 409, e.getMessage());
        } catch (Exception e) {
            sendError(ex, 500, e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    /** A pre-serialized JSON response, sent as is. */
    private record RawJson(String json) {}

    /** A file download: sent with Content-Disposition so the browser saves it. */
    private record Download(byte[] bytes, String contentType, String filename) {}

    /**
     * @param s JSON text
     * @return a raw JSON response
     */
    private static RawJson rawJson(String s) {
        return new RawJson(s);
    }

    /**
     * @param ex the exchange
     * @return decoded query parameters
     */
    private static Map<String, String> query(HttpExchange ex) {
        Map<String, String> q = new HashMap<>();
        String raw = ex.getRequestURI().getRawQuery();
        if (raw == null) return q;
        for (String kv : raw.split("&")) {
            int i = kv.indexOf('=');
            if (i > 0) q.put(URLDecoder.decode(kv.substring(0, i), StandardCharsets.UTF_8),
                    URLDecoder.decode(kv.substring(i + 1), StandardCharsets.UTF_8));
        }
        return q;
    }

    /**
     * @param ex      the exchange
     * @param code    HTTP status
     * @param message error message, sent as {@code {"error": ...}}
     * @throws IOException on a write error
     */
    private static void sendError(HttpExchange ex, int code, String message) throws IOException {
        send(ex, code, Json.write(Map.of("error", message == null ? "error" : message)), "application/json");
    }

    /**
     * @param ex   the exchange
     * @param code HTTP status
     * @param body UTF-8 response body
     * @param type content type
     * @throws IOException on a write error
     */
    private static void send(HttpExchange ex, int code, String body, String type) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        send(ex, code, bytes, type);
    }

    /**
     * Writes a response with no-store caching and CORS for the Angular dev server on port 4200.
     *
     * @param ex    the exchange
     * @param code  HTTP status
     * @param bytes response body
     * @param type  content type
     * @throws IOException on a write error
     */
    private static void send(HttpExchange ex, int code, byte[] bytes, String type) throws IOException {
        ex.getResponseHeaders().set("Content-Type", type + (type.startsWith("text/") || type.contains("json") || type.contains("javascript") ? "; charset=utf-8" : ""));
        ex.getResponseHeaders().set("Cache-Control", "no-store");
        // Allow the Angular dev server (ng serve on :4200) to call the API during UI development
        ex.getResponseHeaders().set("Access-Control-Allow-Origin", "http://localhost:4200");
        ex.getResponseHeaders().set("Access-Control-Allow-Headers", "Content-Type");
        ex.getResponseHeaders().set("Access-Control-Allow-Methods", "GET, POST, OPTIONS");
        if (code == 204) {
            ex.sendResponseHeaders(204, -1);
        } else {
            ex.sendResponseHeaders(code, bytes.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(bytes);
            }
        }
        ex.close();
    }

    // ================================================================ static UI

    private static final Map<String, String> TYPES = Map.of(
            "html", "text/html", "js", "text/javascript", "css", "text/css", "json", "application/json",
            "svg", "image/svg+xml", "png", "image/png", "ico", "image/x-icon", "woff2", "font/woff2", "txt", "text/plain");

    /**
     * Serves the Angular UI; unknown paths fall back to index.html so client-side routes work.
     *
     * @param ex the exchange
     * @throws IOException on a read or write error
     */
    private void staticFiles(HttpExchange ex) throws IOException {
        String path = ex.getRequestURI().getPath();
        if (path.contains("..")) {
            send(ex, 400, "bad path", "text/plain");
            return;
        }
        String rel = path.equals("/") ? "index.html" : path.substring(1);
        byte[] bytes = readUi(rel);
        if (bytes == null) {
            // client-side routes fall back to the SPA entry point
            rel = "index.html";
            bytes = readUi(rel);
        }
        if (bytes == null) {
            send(ex, 404, "UI not bundled. Build it with: (cd ui && npm install && npm run build)", "text/plain");
            return;
        }
        String ext = rel.contains(".") ? rel.substring(rel.lastIndexOf('.') + 1) : "html";
        send(ex, 200, bytes, TYPES.getOrDefault(ext, "application/octet-stream"));
    }

    /**
     * @param rel path relative to the UI root
     * @return the file's bytes, or {@code null} if missing or outside the UI root
     * @throws IOException on a read error
     */
    private byte[] readUi(String rel) throws IOException {
        if (uiDir != null) {
            Path p = uiDir.resolve(rel).normalize();
            if (!p.startsWith(uiDir.normalize()) || !Files.isRegularFile(p)) return null;
            return Files.readAllBytes(p);
        }
        try (InputStream in = ApiServer.class.getResourceAsStream("/ui/" + rel)) {
            return in == null ? null : in.readAllBytes();
        }
    }

    // ================================================================ queries

    /** @return the stage graph as JSON plus its Mermaid rendering */
    private Map<String, Object> graphJson() {
        List<Map<String, Object>> stages = new ArrayList<>();
        for (String name : graph.topologicalOrder()) {
            StageSpec s = graph.get(name);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", s.name());
            m.put("dependsOn", s.dependsOn());
            m.put("mutating", s.mutating());
            m.put("maxAttempts", s.maxAttempts());
            m.put("approval", s.approval().name());
            m.put("feedbackTarget", s.feedbackTarget());
            stages.add(m);
        }
        return Map.of("stages", stages, "mermaid", graph.toMermaid());
    }

    /**
     * @return every scenario with its requirement and whether it has seed code
     * @throws IOException on a read error
     */
    private List<Map<String, Object>> scenarios() throws IOException {
        List<Map<String, Object>> out = new ArrayList<>();
        Path dir = home.resolve("scenarios");
        if (!Files.isDirectory(dir)) return out;
        try (var s = Files.list(dir)) {
            for (Path p : s.sorted().toList()) {
                if (!Files.isRegularFile(p.resolve("scenario.yaml"))) continue;
                Scenario sc = Scenario.load(p);
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("name", sc.name());
                m.put("type", sc.type());
                m.put("description", sc.description());
                m.put("requirement", sc.requirement());
                m.put("hasSeed", sc.seedDir(p) != null);
                out.add(m);
            }
        }
        return out;
    }

    /** @return all runs, newest first, with whether each is executing */
    private List<Map<String, Object>> runs() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (RunStore.RunRow r : store.runs()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", r.id());
            m.put("scenario", r.scenario());
            m.put("status", r.status());
            m.put("mode", r.mode());
            m.put("createdAt", r.createdAt());
            m.put("updatedAt", r.updatedAt());
            m.put("busy", isBusy(r.id()));
            out.add(m);
        }
        Collections.reverse(out);
        return out;
    }

    /**
     * @param runId run id
     * @return the run, stage states, approvals, busy flag, console lines and open questions
     */
    private Map<String, Object> runDetail(String runId) {
        RunStore.RunRow run = store.run(runId).orElseThrow(() -> new NoSuchElementException("no such run: " + runId));
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("run", run);
        m.put("stages", store.stages(runId));
        m.put("approvals", store.approvals(runId));
        m.put("busy", isBusy(runId));
        m.put("console", List.copyOf(console.getOrDefault(runId, new ArrayDeque<>())));
        m.put("pendingQuestions", pendingQuestions(runId));
        return m;
    }

    /**
     * @param runId run id
     * @return the latest clarification questions if requirements is waiting for input, else empty
     */
    private List<Object> pendingQuestions(String runId) {
        if (store.stage(runId, PipelineGraph.REQUIREMENTS).status() != StageStatus.AWAITING_INPUT) return List.of();
        return store.events(runId).stream().filter(e -> e.type().equals("CLARIFICATION_REQUESTED")).reduce((a, b) -> b)
                .map(e -> {
                    JsonNode n = Json.readTree(e.payload());
                    List<Object> qs = new ArrayList<>();
                    n.path("questions").forEach(x -> qs.add(x.asText()));
                    return qs;
                }).orElse(List.of());
    }

    /**
     * @param runId run id
     * @param after only events with a higher sequence number (for polling)
     * @return {@code {"events": [...]}}
     */
    private Map<String, Object> events(String runId, long after) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (RunStore.EventRow e : store.events(runId)) {
            if (e.seq() <= after) continue;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("seq", e.seq());
            m.put("ts", e.ts());
            m.put("type", e.type());
            m.put("stage", e.stage());
            m.put("payload", Json.readTree(e.payload()));
            m.put("hash", e.hash());
            out.add(m);
        }
        return Map.of("events", out);
    }

    /**
     * @param runId run id
     * @return all decisions with their stage and artifact
     */
    private List<Map<String, Object>> decisions(String runId) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (RunStore.DecisionRow d : store.decisions(runId)) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("stage", d.stage());
            m.put("artifactHash", d.artifactHash());
            m.put("decisionId", d.decisionId());
            m.put("decision", Json.readTree(d.body()));
            out.add(m);
        }
        return out;
    }

    /**
     * Renders one stored artifact as a Markdown document for reviewers.
     *
     * @param runId run id
     * @param hash  artifact content hash
     * @return {@code {stage, markdown}}
     * @throws NoSuchElementException if the artifact is not part of the run
     */
    private Map<String, String> artifactMarkdown(String runId, String hash) {
        String json = store.artifactJson(runId, hash).orElseThrow(() -> new NoSuchElementException("no artifact " + hash));
        String stage = store.artifactHistory(runId).stream().filter(a -> a.hash().equals(hash)).map(RunStore.ArtifactRow::stage)
                .findFirst().orElse("artifact");
        return Map.of("stage", stage, "markdown", ArtifactMarkdown.render(stage, Json.readTree(json), hash));
    }

    /**
     * @param runId run id
     * @return the freshly written REPORT.md as Markdown
     * @throws IOException on a write error
     */
    private Map<String, String> report(String runId) throws IOException {
        Path dir = home.resolve("runs").resolve(runId);
        Path p = RunReport.write(store, graph, runId, dir);
        return Map.of("markdown", Files.readString(p));
    }

    /**
     * @param runId run id
     * @return {@code git log --stat} of the run's workspace
     * @throws Exception if git cannot run
     */
    private Map<String, Object> commits(String runId) throws Exception {
        Path ws = Path.of(store.requireRun(runId).workspace());
        if (!Files.isDirectory(ws.resolve(".git"))) return Map.of("log", "");
        Process p = new ProcessBuilder("git", "-C", ws.toString(), "log", "--stat", "--format=%h %s%n%n").redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        p.waitFor(30, TimeUnit.SECONDS);
        return Map.of("log", out);
    }

    /**
     * Packages everything a run produced into one ZIP: the generated source code, the engineering report,
     * the latest artifact of each stage and every earlier version, decisions, approvals, model calls,
     * metrics, the run's audit log and the workspace git history.
     *
     * <p>Works at any point in a run. When {@code reviewStage} is given (from an approval checkpoint), the artifact
     * waiting for approval is also placed at the top as {@code UNDER-REVIEW-<stage>.md}, a Markdown document with the
     * reasons approval is needed followed by the artifact, and the file is named {@code <run-id>-<stage>-review.zip}.
     *
     * @param runId       run id
     * @param reviewStage stage being reviewed, or {@code null}
     * @return the ZIP as a download
     * @throws Exception if the report cannot be written or git cannot run
     */
    private Download download(String runId, String reviewStage) throws Exception {
        RunStore.RunRow run = store.run(runId).orElseThrow(() -> new NoSuchElementException("no such run: " + runId));
        if (reviewStage != null && !graph.topologicalOrder().contains(reviewStage)) {
            throw new IllegalArgumentException("unknown stage " + reviewStage);
        }
        Path runDir = home.resolve("runs").resolve(runId);
        Path reportFile = RunReport.write(store, graph, runId, runDir);
        Workspace ws = new Workspace(Path.of(run.workspace()));
        String root = runId + "/";
        java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream();
        try (java.util.zip.ZipOutputStream zip = new java.util.zip.ZipOutputStream(buf)) {
            zipEntry(zip, root + "README.md", zipReadme(runId, run, ws));
            zipEntry(zip, root + "REPORT.md", Files.readString(reportFile));
            zipEntry(zip, root + "ENGINEERING_SUMMARY.md", Files.readString(reportFile.resolveSibling("ENGINEERING_SUMMARY.md")));
            Path trace = reportFile.resolveSibling("TRACEABILITY.md");
            if (Files.exists(trace)) zipEntry(zip, root + "TRACEABILITY.md", Files.readString(trace));
            if (reviewStage != null) {
                RunStore.StageRow row = store.stage(runId, reviewStage);
                List<RunStore.ApprovalRow> pending = store.approvals(runId).stream()
                        .filter(a -> a.stage().equals(reviewStage) && a.status().equals("PENDING")).toList();
                StringBuilder why = new StringBuilder("# Under review: ").append(reviewStage).append("\n\n")
                        .append("| Status | Risk |\n|---|---|\n| ").append(row.status()).append(" | ").append(row.risk()).append(" |\n\n")
                        .append("## Why approval is needed\n\n");
                pending.forEach(a -> Json.readTree(a.reasons()).forEach(r -> why.append("- ").append(r.asText()).append('\n')));
                why.append("\nEverything produced so far (code, earlier artifacts, decisions, audit log) is in the rest of this archive.\n\n---\n\n");
                if (row.artifactHash() != null) store.artifactJson(runId, row.artifactHash()).ifPresent(j ->
                        why.append(ArtifactMarkdown.render(reviewStage, Json.readTree(j), row.artifactHash()).replaceAll("(?m)^#", "##")));
                zipEntry(zip, root + "UNDER-REVIEW-" + reviewStage + ".md", why.toString());
            }
            StringBuilder req = new StringBuilder("# Requirement\n\n").append(run.requirement().strip()).append("\n");
            if (!run.clarifications().isEmpty()) {
                req.append("\n## Clarifications\n\n");
                run.clarifications().forEach((k, v) -> req.append("- **").append(k).append(":** ").append(v).append('\n'));
            }
            zipEntry(zip, root + "requirement.md", req.toString());
            for (Map.Entry<String, RunStore.StageRow> e : store.stages(runId).entrySet()) {
                String hash = e.getValue().artifactHash();
                if (hash != null) store.artifactJson(runId, hash).ifPresent(j -> {
                    JsonNode tree = Json.readTree(j);
                    zipEntry(zip, root + "artifacts/" + e.getKey() + ".md", ArtifactMarkdown.render(e.getKey(), tree, hash));
                    zipEntry(zip, root + "artifacts/json/" + e.getKey() + ".json", Json.pretty(tree));
                });
            }
            Set<String> written = new HashSet<>();
            for (RunStore.ArtifactRow a : store.artifactHistory(runId)) {
                // A stage that re-runs and produces the same artifact again appears twice in the history; ZIP names must be unique.
                if (!written.add(a.stage() + "-" + a.hash())) continue;
                store.artifactJson(runId, a.hash()).ifPresent(j -> {
                    JsonNode tree = Json.readTree(j);
                    String name = a.stage() + "-" + a.hash().substring(0, 12);
                    zipEntry(zip, root + "artifacts/history/" + name + ".md", ArtifactMarkdown.render(a.stage(), tree, a.hash()));
                    zipEntry(zip, root + "artifacts/history/json/" + name + ".json", Json.pretty(tree));
                });
            }
            zipEntry(zip, root + "decisions.json", Json.pretty(decisions(runId)));
            zipEntry(zip, root + "approvals.json", Json.pretty(store.approvals(runId)));
            zipEntry(zip, root + "llm-calls.json", Json.pretty(store.llmCalls(runId)));
            zipEntry(zip, root + "metrics.json", Json.pretty(Metrics.compute(store, runId)));
            zipEntry(zip, root + "audit-log.json", Json.pretty(events(runId, 0).get("events")));
            zipEntry(zip, root + "git-log.txt", String.valueOf(commits(runId).get("log")));
            if (Files.isDirectory(ws.root())) {
                for (String f : ws.listFiles()) {
                    zip.putNextEntry(new java.util.zip.ZipEntry(root + "code/" + f));
                    zip.write(Files.readAllBytes(ws.resolveSafe(f)));
                    zip.closeEntry();
                }
            }
        }
        return new Download(buf.toByteArray(), "application/zip", runId + (reviewStage == null ? "" : "-" + reviewStage + "-review") + ".zip");
    }

    /**
     * The ZIP's top-level README.md: what each file is, and how to install, build, test and run the generated code.
     * The commands follow the generated project: {@code ./mvnw} when it has the Maven wrapper, otherwise {@code mvn};
     * the Java version comes from its pom.xml.
     *
     * @param runId run id
     * @param run   the run
     * @param ws    the run's workspace
     * @return the README text
     */
    static String zipReadme(String runId, RunStore.RunRow run, Workspace ws) {
        boolean hasPom = Files.isDirectory(ws.root()) && ws.exists("pom.xml");
        String pom = hasPom ? ws.read("pom.xml") : "";
        String mvn = Files.isDirectory(ws.root()) && ws.exists("mvnw") ? "./mvnw" : "mvn";
        Matcher jv = Pattern.compile("<(?:java\\.version|maven\\.compiler\\.release|maven\\.compiler\\.source)>\\s*([0-9.]+)\\s*<").matcher(pom);
        String java = jv.find() ? jv.group(1) : "17";
        boolean boot = pom.contains("spring-boot-maven-plugin");
        boolean ownReadme = Files.isDirectory(ws.root()) && ws.exists("README.md");
        StringBuilder b = new StringBuilder();
        b.append("# Agentic SDLC run ").append(runId).append("\n\n")
         .append("| Scenario | Mode | Status |\n|---|---|---|\n| ").append(run.scenario()).append(" | ")
         .append(run.mode()).append(" | ").append(run.status()).append(" |\n\n");
        b.append("""
                ## What is in this archive

                | Path | Contents |
                |---|---|
                | `ENGINEERING_SUMMARY.md` | Final engineering summary: plan and rationale, artifacts, risks and trade-offs, validation, assumptions, limitations |
                | `TRACEABILITY.md` | Requirements traceability: each requirement, the tasks that build it, their tests and result, and any gaps |
                | `REPORT.md` | Full engineering report: the summary above, then stages, decisions, approvals, metrics, model calls |
                | `UNDER-REVIEW-<stage>.md` | (review downloads only) why approval is needed, and the artifact under review |
                | `code/` | The generated source code (workspace at its latest commit) |
                | `artifacts/<stage>.md` | Latest output of each agent, as a readable document |
                | `artifacts/json/` | The same artifacts as machine-readable JSON |
                | `artifacts/history/` | Every artifact version, named `<stage>-<hash>.md` (JSON under `history/json/`) |
                | `decisions.json` | Every recorded decision with its rationale |
                | `approvals.json` | Who approved or rejected what, and when |
                | `llm-calls.json` | Every model call: provider, model, tokens, latency, outcome |
                | `metrics.json` | Reliability metrics |
                | `audit-log.json` | This run's hash-chained audit events |
                | `git-log.txt` | Commit history of the workspace (one commit per checkpoint) |
                | `requirement.md` | The final requirement, with clarification answers |

                """);
        if (!hasPom) {
            b.append("## Using the code\n\nThis run produced no Maven project (`code/pom.xml` is missing), so there is nothing to build.\n");
            return b.toString();
        }
        String wrapper = mvn.equals("./mvnw") ? "chmod +x mvnw        # the ZIP does not keep file permissions\n" : "";
        b.append("## Prerequisites\n\n")
         .append("- JDK ").append(java).append(" or newer. Check with `java -version`.\n")
         .append(mvn.equals("./mvnw") ? "- Nothing else: the project includes the Maven wrapper (`mvnw`), which downloads Maven on first use.\n"
                                       : "- Maven 3.9 or newer. Check with `mvn -v`.\n")
         .append("- Internet access on the first build, to download dependencies.\n\n");
        b.append("## Installation\n\nUnzip the archive, then fetch the dependencies:\n\n```bash\n")
         .append("unzip ").append(runId).append(".zip\ncd ").append(runId).append("/code\n").append(wrapper)
         .append(mvn).append(" -q dependency:resolve\n```\n\n");
        b.append("## Build\n\nCompile and package (tests are skipped here; see Test):\n\n```bash\n")
         .append(mvn).append(" -q package -DskipTests\n```\n\nThe packaged application is written to `target/*.jar`.\n\n");
        b.append("## Test\n\n```bash\n")
         .append(mvn).append(" test                       # all tests\n")
         .append(mvn).append(" test -Dtest=SomeClassTest  # one test class\n```\n\n")
         .append("Reports are written to `target/surefire-reports/`.\n\n");
        b.append("## Run\n\n```bash\n")
         .append(boot ? mvn + " spring-boot:run\n# or, after Build:\njava -jar target/*.jar\n" : "java -jar target/*.jar\n")
         .append("```\n\n");
        if (boot) b.append("The application listens on http://localhost:8080 unless `server.port` is set in `src/main/resources/application.*`.\n\n");
        b.append(databaseSection(ws, pom, mvn));
        if (ownReadme) b.append("See `code/README.md` for the API reference, configuration and example requests.\n");
        return b.toString();
    }

    /**
     * The database part of the ZIP README: what the generated code uses for development, and how to run it on MySQL
     * when it has a "prod" profile and the MySQL driver.
     *
     * @param ws  workspace
     * @param pom pom.xml content
     * @param mvn Maven command
     * @return the Markdown section, or "" when the project uses no database
     */
    public static String databaseSection(Workspace ws, String pom, String mvn) {
        boolean h2 = pom.contains("<artifactId>h2</artifactId>");
        boolean mysql = pom.contains("<artifactId>mysql-connector-j</artifactId>");
        boolean flyway = pom.contains("<artifactId>flyway-core</artifactId>");
        boolean prod = Files.isDirectory(ws.root()) && (ws.exists("src/main/resources/application-prod.yml")
                || ws.exists("src/main/resources/application-prod.yaml") || ws.exists("src/main/resources/application-prod.properties"));
        if (!h2 && !mysql) return "";
        // database name: the project's artifactId (after the parent block), made SQL-safe
        Matcher art = Pattern.compile("</parent>.*?<artifactId>([^<]+)</artifactId>", Pattern.DOTALL).matcher(pom);
        String db = (art.find() ? art.group(1) : "app").replaceAll("[^A-Za-z0-9_]", "_").toLowerCase(java.util.Locale.ROOT);
        StringBuilder b = new StringBuilder("## Database\n\n");
        if (h2) b.append("For development and tests the application uses an embedded H2 database: nothing to install. ")
                .append("Its data is kept under `data/` in the project folder (delete that folder to start empty).\n\n");
        if (mysql && prod) {
            b.append("### Production database (MySQL 8)\n\nCreate the database and a user (as a MySQL administrator):\n\n```sql\n")
             .append("CREATE DATABASE ").append(db).append(" CHARACTER SET utf8mb4;\n")
             .append("CREATE USER '").append(db).append("'@'%' IDENTIFIED BY 'choose-a-password';\n")
             .append("GRANT ALL PRIVILEGES ON ").append(db).append(".* TO '").append(db).append("'@'%';\n```\n\n")
             .append("Then start the application with the `prod` profile and the connection settings in environment variables ")
             .append("(never in a file):\n\n```bash\n")
             .append("export DB_URL='jdbc:mysql://localhost:3306/").append(db).append("?connectionTimeZone=UTC'\n")
             .append("export DB_USERNAME=").append(db).append("\nexport DB_PASSWORD='choose-a-password'\n")
             .append("SPRING_PROFILES_ACTIVE=prod java -jar target/*.jar\n")
             .append("# or: SPRING_PROFILES_ACTIVE=prod ").append(mvn).append(" spring-boot:run\n```\n\n")
             .append(flyway ? "Flyway creates the tables on the first start and applies new migrations "
                     + "(`src/main/resources/db/migration/V<n>__<name>.sql`) on later starts.\n\n" : "")
             .append("Any database name works; `code/README.md` documents the project's own settings.\n\n");
        } else if (mysql || prod) {
            b.append("A production database profile is configured; see `code/README.md` and `src/main/resources/application-prod.*`.\n\n");
        } else {
            b.append("No production database profile was generated: to use MySQL, add `com.mysql:mysql-connector-j` and a ")
             .append("`prod` profile with `spring.datasource.url/username/password` taken from environment variables.\n\n");
        }
        return b.toString();
    }

    /**
     * @param zip  ZIP being written
     * @param name entry path
     * @param text UTF-8 content
     */
    private static void zipEntry(java.util.zip.ZipOutputStream zip, String name, String text) {
        try {
            zip.putNextEntry(new java.util.zip.ZipEntry(name));
            zip.write(text.getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    /** @return whether the whole audit hash chain is intact, with the number of events checked */
    private Map<String, Object> verifyAudit() {
        try {
            long broken = store.verifyAuditChain();
            if (broken >= 0) return Map.of("intact", false, "error", "hash chain broken at event " + broken);
            long events = store.runs().stream().mapToLong(r -> store.events(r.id()).size()).sum();
            return Map.of("intact", true, "events", events);
        } catch (IllegalStateException e) {
            return Map.of("intact", false, "error", e.getMessage());
        }
    }

    // ================================================================ commands

    /**
     * @param runId run id
     * @return true if the run is executing on a background thread
     */
    private boolean isBusy(String runId) {
        Future<?> f = active.get(runId);
        return f != null && !f.isDone();
    }

    /**
     * @param runId    run id
     * @param mode     run mode (decides the provider chain)
     * @param scenario scenario name (decides the fixtures)
     * @return an orchestrator whose console output goes to the run's ring buffer (last 500 lines)
     */
    private Orchestrator orchestrator(String runId, String mode, String scenario) {
        Path scDir = home.resolve("scenarios").resolve(scenario);
        Path fixtures = Scenario.load(scDir).fixturesDir(scDir);
        OrchestratorConfig cfg = OrchestratorConfig.defaults(home);
        LlmGateway llm = SdlcCli.gateway(mode, fixtures, store, cfg.maxLlmCalls());
        gateways.put(runId, llm);
        Deque<String> lines = console.computeIfAbsent(runId, k -> new ConcurrentLinkedDeque<>());
        return new Orchestrator(store, graph, SdlcCli.agents(), cfg, llm, new ApprovalBroker(false), line -> {
            lines.addLast(line);
            while (lines.size() > 500) lines.pollFirst();
        });
    }

    /**
     * @param runId existing run
     * @return an orchestrator for the run's stored mode and scenario
     */
    private Orchestrator orchestrator(String runId) {
        RunStore.RunRow run = store.requireRun(runId);
        return orchestrator(runId, run.mode(), run.scenario());
    }

    /**
     * Executes the run on the background pool and writes its report when it pauses or ends.
     *
     * @param runId run id
     * @param o     orchestrator for the run
     * @throws IllegalStateException if the run is already executing
     */
    private synchronized void launch(String runId, Orchestrator o) {
        if (isBusy(runId)) throw new IllegalStateException("run " + runId + " is already executing");
        active.put(runId, pool.submit(() -> {
            try {
                Orchestrator.RunStatus status = o.execute(runId);
                RunReport.write(store, graph, runId, home.resolve("runs").resolve(runId));
                console.computeIfAbsent(runId, k -> new ConcurrentLinkedDeque<>()).addLast("Run " + runId + " → " + status);
            } catch (Exception e) {
                console.computeIfAbsent(runId, k -> new ConcurrentLinkedDeque<>()).addLast("✖ " + e);
            }
        }));
    }

    /**
     * @param runId run id
     * @throws IllegalStateException if the run is executing (actions are only allowed while it is paused)
     */
    private void requireIdle(String runId) {
        store.requireRun(runId);
        if (isBusy(runId)) throw new IllegalStateException("run is executing; wait for it to pause");
    }

    /**
     * Starts a run from {@code {scenario, mode, autoApprove, requirement?}}. A custom requirement replaces the scenario's;
     * the mode must name a provider with a key.
     *
     * @param b request body
     * @return {@code {"runId": ...}}
     */
    private Map<String, Object> startRun(JsonNode b) {
        String scenarioName = text(b, "scenario", null);
        if (scenarioName == null || !scenarioName.matches("[A-Za-z0-9_-]+")) throw new IllegalArgumentException("scenario is required");
        Path dir = home.resolve("scenarios").resolve(scenarioName);
        Scenario sc = Scenario.load(dir);
        String requirement = text(b, "requirement", null);
        if (requirement != null && !requirement.isBlank()) {
            sc = new Scenario(sc.name(), sc.type(), sc.description(), requirement, sc.seed(), sc.fixtures());
        }
        String mode = text(b, "mode", "fixture");
        if (mode.equals("auto")) mode = ProviderCatalog.anyLive()
                ? ProviderCatalog.PROVIDERS.stream().map(ProviderCatalog.Info::id).filter(ProviderCatalog::keyPresent).findFirst().orElseThrow()
                : "fixture";
        mode = ProviderCatalog.validateMode(mode);
        if (!ProviderCatalog.keyPresent(mode)) {
            throw new IllegalArgumentException("no API key for " + ProviderCatalog.providerOf(mode)
                    + ": enter one in the console or set " + String.join(" / ", ProviderKeys.envVars(ProviderCatalog.providerOf(mode))));
        }
        String auto = text(b, "autoApprove", "none");
        if (!Set.of("none", "low", "medium", "high", "all").contains(auto)) throw new IllegalArgumentException("bad autoApprove " + auto);
        String runId = Orchestrator.newRunId(sc.name());
        Orchestrator o = orchestrator(runId, mode, sc.name());
        o.createRun(runId, sc, sc.seedDir(dir), home.resolve("runs").resolve(runId).resolve("workspace"), mode, auto);
        launch(runId, o);
        return Map.of("runId", runId);
    }

    /** Stores a key in memory after checking it with a read-only "list models" call. The key is never echoed back. */
    private Map<String, Object> saveKey(String provider, JsonNode b) {
        String key = text(b, "apiKey", null);
        if (key == null || key.isBlank()) throw new IllegalArgumentException("apiKey is required");
        boolean verify = !b.path("verify").isBoolean() || b.path("verify").asBoolean();
        List<String> models = List.of();
        if (verify) {
            try {
                models = ProviderCatalog.listModels(provider, key.strip());
            } catch (LlmException e) {
                throw new IllegalArgumentException("key check failed: " + e.getMessage());
            }
        }
        ProviderKeys.set(provider, key);
        return Map.of("ok", true, "verified", verify, "models", models);
    }

    /**
     * @param provider provider id
     * @return the models the stored key can use
     * @throws IllegalArgumentException if no key is set or the provider rejects it
     */
    private Map<String, Object> listModels(String provider) {
        // Copilot needs no key here: without a token, the Copilot CLI's own sign-in is used
        String key = provider.equals("copilot") ? ProviderKeys.get(provider).orElse("")
                : ProviderKeys.get(provider).orElseThrow(() -> new IllegalArgumentException("no API key for " + provider));
        try {
            return Map.of("models", ProviderCatalog.listModels(provider, key));
        } catch (LlmException e) {
            throw new IllegalArgumentException(e.getMessage());
        }
    }

    /**
     * @param runId   run id
     * @param b       body with stage, by and note
     * @param approve true to approve, false to reject (a note is required)
     * @return {@code {"ok": true}} after resuming the run
     */
    private Map<String, Object> decide(String runId, JsonNode b, boolean approve) {
        requireIdle(runId);
        String stage = required(b, "stage");
        String by = text(b, "by", "presenter");
        String note = text(b, "note", "");
        if (store.stage(runId, stage).status() != StageStatus.AWAITING_APPROVAL) {
            throw new IllegalStateException(stage + " is not awaiting approval");
        }
        if (!approve && note.isBlank()) throw new IllegalArgumentException("a rejection needs a note for the agent");
        Orchestrator o = orchestrator(runId);
        if (approve) o.approve(runId, stage, by, note);
        else o.reject(runId, stage, by, note);
        launch(runId, o);
        return Map.of("ok", true);
    }

    /**
     * @param runId run id
     * @param b     body with {@code answers} keyed by question id
     * @return {@code {"ok": true}} after resuming the run
     */
    private Map<String, Object> clarify(String runId, JsonNode b) {
        requireIdle(runId);
        Map<String, String> answers = new LinkedHashMap<>();
        b.path("answers").fields().forEachRemaining(e -> {
            if (!e.getValue().asText().isBlank()) answers.put(e.getKey(), e.getValue().asText());
        });
        if (answers.isEmpty()) throw new IllegalArgumentException("no answers given");
        Orchestrator o = orchestrator(runId);
        o.clarify(runId, answers);
        launch(runId, o);
        return Map.of("ok", true);
    }

    /**
     * @param runId run id
     * @param b     body with {@code requirement} (replace) or {@code append}
     * @return {@code {"ok": true}} after resuming the run
     */
    private Map<String, Object> amend(String runId, JsonNode b) {
        requireIdle(runId);
        String cur = store.requireRun(runId).requirement();
        String replace = text(b, "requirement", null);
        String append = text(b, "append", null);
        String next = replace != null && !replace.isBlank() ? replace : cur + "\n" + Objects.requireNonNull(append, "append or requirement required");
        Orchestrator o = orchestrator(runId);
        o.amend(runId, next);
        launch(runId, o);
        return Map.of("ok", true);
    }

    /**
     * @param runId run id
     * @param b     body with an optional reason
     * @return {@code {"ok": true}}; an idle run is marked HALTED at once
     */
    private Map<String, Object> stopRun(String runId, JsonNode b) {
        store.requireRun(runId);
        String reason = text(b, "reason", "operator request (web console)");
        store.setStopRequested(runId, true);
        store.event(runId, "SAFE_STOP_REQUESTED", null, Map.of("reason", reason));
        if (!isBusy(runId)) store.setRunStatus(runId, "HALTED");
        return Map.of("ok", true);
    }

    /**
     * Switches a live run to another provider and model, for example to a stronger model when the code is poor.
     * A run that is executing picks it up on its next model call (a call in flight finishes on the old model);
     * a paused run uses it when resumed or approved. Replay runs cannot switch: their answers are recorded.
     *
     * @param runId run id
     * @param b     body with {@code mode} ({@code provider} or {@code provider:model}) and an optional {@code by}
     * @return {@code {"ok": true, "from": ..., "mode": ..., "appliesTo": "next model call" | "next resume"}}
     */
    private Map<String, Object> switchModel(String runId, JsonNode b) {
        RunStore.RunRow run = store.requireRun(runId);
        if (!ProviderCatalog.isLive(run.mode())) throw new IllegalArgumentException("a replay run cannot switch model; start a live run instead");
        String mode = ProviderCatalog.validateMode(required(b, "mode"));
        if (!ProviderCatalog.isLive(mode)) throw new IllegalArgumentException("switch to a live provider (claude, gemini or copilot)");
        if (!ProviderCatalog.keyPresent(mode)) {
            throw new IllegalArgumentException("no API key for " + ProviderCatalog.providerOf(mode)
                    + ": enter one in the console or set " + String.join(" / ", ProviderKeys.envVars(ProviderCatalog.providerOf(mode))));
        }
        Path scDir = home.resolve("scenarios").resolve(run.scenario());
        var chain = SdlcCli.providers(mode, Scenario.load(scDir).fixturesDir(scDir));
        store.setMode(runId, mode);
        LlmGateway g = gateways.get(runId);
        boolean live = g != null && isBusy(runId);
        if (g != null) g.switchTo(chain).withStageChains(ProviderCatalog.stageChains(mode));
        String appliesTo = live ? "next model call" : "next resume";
        store.event(runId, "MODEL_SWITCHED", null, Map.of("from", run.mode(), "to", mode,
                "chain", chain.stream().map(p -> p.name()).toList(), "by", text(b, "by", "presenter"), "appliesTo", appliesTo));
        return Map.of("ok", true, "from", run.mode(), "mode", mode, "appliesTo", appliesTo);
    }

    /**
     * @param runId run id
     * @return {@code {"ok": true}} after clearing the stop flag and resuming
     */
    private Map<String, Object> resume(String runId) {
        requireIdle(runId);
        Orchestrator o = orchestrator(runId);
        o.clearStop(runId);
        launch(runId, o);
        return Map.of("ok", true);
    }

    /**
     * @param runId run id
     * @param b     body with stage, by and note
     * @return {@code {"ok": true}} after restoring the stage's retry budget and resuming
     */
    private Map<String, Object> retry(String runId, JsonNode b) {
        requireIdle(runId);
        Orchestrator o = orchestrator(runId);
        o.retryFailed(runId, required(b, "stage"), text(b, "by", "presenter"), text(b, "note", ""));
        launch(runId, o);
        return Map.of("ok", true);
    }

    /**
     * @param b     JSON body, may be {@code null}
     * @param field field name
     * @param dflt  default value
     * @return the field as text, or the default
     */
    private static String text(JsonNode b, String field, String dflt) {
        JsonNode n = b == null ? null : b.get(field);
        return n == null || n.isNull() ? dflt : n.asText();
    }

    /**
     * @param b     JSON body
     * @param field field name
     * @return the non-blank field value
     * @throws IllegalArgumentException if it is missing
     */
    private static String required(JsonNode b, String field) {
        String v = text(b, field, null);
        if (v == null || v.isBlank()) throw new IllegalArgumentException(field + " is required");
        return v;
    }
}
