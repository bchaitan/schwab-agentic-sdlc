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
import dev.agentic.sdlc.report.Metrics;
import dev.agentic.sdlc.report.RunReport;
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
    private final Map<String, Deque<String>> console = new ConcurrentHashMap<>();
    private HttpServer http;

    public ApiServer(Path home, int port, Path uiDir) {
        this.home = home;
        this.port = port;
        this.uiDir = uiDir;
        this.store = new RunStore(home.resolve("runs").resolve("sdlc.db"));
        this.routes = buildRoutes();
    }

    public void start() throws IOException {
        http = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
        http.setExecutor(Executors.newFixedThreadPool(8));
        http.createContext("/api/", this::api);
        http.createContext("/", this::staticFiles);
        http.start();
    }

    public void stop() {
        for (String runId : active.keySet()) store.setStopRequested(runId, true);
        if (http != null) http.stop(0);
        pool.shutdown();
        store.close();
    }

    // ================================================================ routing

    private record Route(String method, Pattern path, Handler handler) {}

    @FunctionalInterface
    private interface Handler {
        Object handle(Matcher m, JsonNode body, Map<String, String> query) throws Exception;
    }

    private final List<Route> routes;

    private List<Route> buildRoutes() {
        return List.of(
            get("/api/health", (m, b, q) -> Map.of("status", "UP", "liveModeAvailable", ProviderCatalog.anyLive())),
            get("/api/providers", (m, b, q) -> ProviderCatalog.describe()),
            post("/api/providers/(claude|openai|gemini)/key", (m, b, q) -> saveKey(m.group(1), b)),
            post("/api/providers/(claude|openai|gemini)/forget", (m, b, q) -> { ProviderKeys.forget(m.group(1)); return Map.of("ok", true); }),
            get("/api/providers/(claude|openai|gemini)/models", (m, b, q) -> listModels(m.group(1))),
            get("/api/graph", (m, b, q) -> graphJson()),
            get("/api/scenarios", (m, b, q) -> scenarios()),
            get("/api/runs", (m, b, q) -> runs()),
            post("/api/runs", (m, b, q) -> startRun(b)),
            get("/api/runs/([^/]+)", (m, b, q) -> runDetail(m.group(1))),
            get("/api/runs/([^/]+)/events", (m, b, q) -> events(m.group(1), Long.parseLong(q.getOrDefault("after", "0")))),
            get("/api/runs/([^/]+)/artifacts", (m, b, q) -> store.artifactHistory(m.group(1))),
            get("/api/runs/([^/]+)/artifacts/([0-9a-f]+)", (m, b, q) -> rawJson(store.artifactJson(m.group(1), m.group(2))
                    .orElseThrow(() -> new NoSuchElementException("no artifact " + m.group(2))))),
            get("/api/runs/([^/]+)/decisions", (m, b, q) -> decisions(m.group(1))),
            get("/api/runs/([^/]+)/metrics", (m, b, q) -> Metrics.compute(store, m.group(1))),
            get("/api/runs/([^/]+)/llm", (m, b, q) -> store.llmCalls(m.group(1))),
            get("/api/runs/([^/]+)/report", (m, b, q) -> report(m.group(1))),
            get("/api/runs/([^/]+)/commits", (m, b, q) -> commits(m.group(1))),
            get("/api/audit/verify", (m, b, q) -> verifyAudit()),
            post("/api/runs/([^/]+)/approve", (m, b, q) -> decide(m.group(1), b, true)),
            post("/api/runs/([^/]+)/reject", (m, b, q) -> decide(m.group(1), b, false)),
            post("/api/runs/([^/]+)/clarify", (m, b, q) -> clarify(m.group(1), b)),
            post("/api/runs/([^/]+)/amend", (m, b, q) -> amend(m.group(1), b)),
            post("/api/runs/([^/]+)/stop", (m, b, q) -> stopRun(m.group(1), b)),
            post("/api/runs/([^/]+)/resume", (m, b, q) -> resume(m.group(1))),
            post("/api/runs/([^/]+)/retry", (m, b, q) -> retry(m.group(1), b)));
    }

    private static Route get(String p, Handler h) {
        return new Route("GET", Pattern.compile(p), h);
    }

    private static Route post(String p, Handler h) {
        return new Route("POST", Pattern.compile(p), h);
    }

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

    private record RawJson(String json) {}

    private static RawJson rawJson(String s) {
        return new RawJson(s);
    }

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

    private static void sendError(HttpExchange ex, int code, String message) throws IOException {
        send(ex, code, Json.write(Map.of("error", message == null ? "error" : message)), "application/json");
    }

    private static void send(HttpExchange ex, int code, String body, String type) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        send(ex, code, bytes, type);
    }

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

    private Map<String, String> report(String runId) throws IOException {
        Path dir = home.resolve("runs").resolve(runId);
        Path p = RunReport.write(store, graph, runId, dir);
        return Map.of("markdown", Files.readString(p));
    }

    private Map<String, Object> commits(String runId) throws Exception {
        Path ws = Path.of(store.requireRun(runId).workspace());
        if (!Files.isDirectory(ws.resolve(".git"))) return Map.of("log", "");
        Process p = new ProcessBuilder("git", "-C", ws.toString(), "log", "--stat", "--format=%h %s%n%n").redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        p.waitFor(30, TimeUnit.SECONDS);
        return Map.of("log", out);
    }

    private Map<String, Object> verifyAudit() {
        try {
            long n = store.verifyAuditChain();
            return Map.of("intact", true, "events", n);
        } catch (IllegalStateException e) {
            return Map.of("intact", false, "error", e.getMessage());
        }
    }

    // ================================================================ commands

    private boolean isBusy(String runId) {
        Future<?> f = active.get(runId);
        return f != null && !f.isDone();
    }

    private Orchestrator orchestrator(String runId, String mode, String scenario) {
        Path scDir = home.resolve("scenarios").resolve(scenario);
        Path fixtures = Scenario.load(scDir).fixturesDir(scDir);
        OrchestratorConfig cfg = OrchestratorConfig.defaults(home);
        LlmGateway llm = new LlmGateway(SdlcCli.providers(mode, fixtures), store, cfg.maxLlmCalls());
        Deque<String> lines = console.computeIfAbsent(runId, k -> new ConcurrentLinkedDeque<>());
        return new Orchestrator(store, graph, SdlcCli.agents(), cfg, llm, new ApprovalBroker(false), line -> {
            lines.addLast(line);
            while (lines.size() > 500) lines.pollFirst();
        });
    }

    private Orchestrator orchestrator(String runId) {
        RunStore.RunRow run = store.requireRun(runId);
        return orchestrator(runId, run.mode(), run.scenario());
    }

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

    private void requireIdle(String runId) {
        store.requireRun(runId);
        if (isBusy(runId)) throw new IllegalStateException("run is executing; wait for it to pause");
    }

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

    private Map<String, Object> listModels(String provider) {
        String key = ProviderKeys.get(provider).orElseThrow(() -> new IllegalArgumentException("no API key for " + provider));
        try {
            return Map.of("models", ProviderCatalog.listModels(provider, key));
        } catch (LlmException e) {
            throw new IllegalArgumentException(e.getMessage());
        }
    }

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

    private Map<String, Object> stopRun(String runId, JsonNode b) {
        store.requireRun(runId);
        String reason = text(b, "reason", "operator request (web console)");
        store.setStopRequested(runId, true);
        store.event(runId, "SAFE_STOP_REQUESTED", null, Map.of("reason", reason));
        if (!isBusy(runId)) store.setRunStatus(runId, "HALTED");
        return Map.of("ok", true);
    }

    private Map<String, Object> resume(String runId) {
        requireIdle(runId);
        Orchestrator o = orchestrator(runId);
        o.clearStop(runId);
        launch(runId, o);
        return Map.of("ok", true);
    }

    private Map<String, Object> retry(String runId, JsonNode b) {
        requireIdle(runId);
        Orchestrator o = orchestrator(runId);
        o.retryFailed(runId, required(b, "stage"), text(b, "by", "presenter"), text(b, "note", ""));
        launch(runId, o);
        return Map.of("ok", true);
    }

    private static String text(JsonNode b, String field, String dflt) {
        JsonNode n = b == null ? null : b.get(field);
        return n == null || n.isNull() ? dflt : n.asText();
    }

    private static String required(JsonNode b, String field) {
        String v = text(b, field, null);
        if (v == null || v.isBlank()) throw new IllegalArgumentException(field + " is required");
        return v;
    }
}
