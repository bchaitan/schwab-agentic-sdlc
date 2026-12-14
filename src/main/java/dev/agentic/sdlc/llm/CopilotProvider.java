package dev.agentic.sdlc.llm;

import com.microsoft.copilot.CopilotClient;
import com.microsoft.copilot.CopilotSession;
import com.microsoft.copilot.SystemMessageMode;
import com.microsoft.copilot.generated.AssistantMessageEvent;
import com.microsoft.copilot.generated.AssistantUsageEvent;
import com.microsoft.copilot.generated.rpc.Model;
import com.microsoft.copilot.rpc.ClientGitHubOptions;
import com.microsoft.copilot.rpc.CopilotClientMode;
import com.microsoft.copilot.rpc.CopilotClientOptions;
import com.microsoft.copilot.rpc.CreateSessionOptions;
import com.microsoft.copilot.rpc.MessageOptions;
import com.microsoft.copilot.rpc.PermissionRequestResult;
import com.microsoft.copilot.rpc.RuntimeConnection;
import com.microsoft.copilot.rpc.SessionInferenceOptions;
import com.microsoft.copilot.rpc.SessionPermissionOptions;
import com.microsoft.copilot.rpc.SessionToolOptions;
import com.microsoft.copilot.rpc.SystemMessageConfig;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * GitHub Copilot as a model provider, through the GitHub Copilot SDK for Java. The SDK drives the Copilot CLI on this
 * machine, so calls use the developer's Copilot subscription (the CLI's sign-in, or a token in
 * {@code COPILOT_GITHUB_TOKEN} / {@code GH_TOKEN} / {@code GITHUB_TOKEN}).
 *
 * <p>Each request runs in a fresh Copilot session with no tools: the agent cannot run commands or edit files, it only
 * answers. The stage's system prompt replaces Copilot's own, and the artifact's JSON Schema is added to it, since the
 * Copilot API has no native structured-output option; the reply is parsed and validated like any other provider's,
 * and a reply that does not fit is an INVALID_OUTPUT the gateway hands to the next model.
 *
 * <p>Model names follow Copilot's own ids (for example {@code claude-sonnet-5.5}). A requested name is matched against
 * the models the subscription offers, ignoring punctuation, so {@code claude-sonnet-5-5} also works.
 */
public final class CopilotProvider implements LlmProvider {

    private static final AtomicReference<CopilotClient> CLIENT = new AtomicReference<>();
    private static volatile List<Model> models;
    /** The GitHub token the shared client was started with ("" for the CLI's own sign-in). */
    private static volatile String clientToken = "";

    private final String model;

    /** @param model Copilot model id */
    public CopilotProvider(String model) {
        this.model = model;
    }

    @Override
    public String name() {
        return "copilot:" + model;
    }

    /** @return the GitHub token to use, if one is set (otherwise the Copilot CLI's own sign-in is used) */
    static Optional<String> token() {
        return ProviderKeys.get("copilot");
    }

    /** @return the Copilot CLI path: {@code COPILOT_CLI_PATH}, else {@code copilot} on the PATH, if found */
    static Optional<String> cliPath() {
        String p = System.getenv("COPILOT_CLI_PATH");
        if (p != null && !p.isBlank()) return Files.isExecutable(Path.of(p)) ? Optional.of(p) : Optional.empty();
        String path = System.getenv().getOrDefault("PATH", "");
        for (String dir : path.split(File.pathSeparator)) {
            for (String exe : List.of("copilot", "copilot.exe", "copilot.cmd")) {
                Path c = Path.of(dir, exe);
                if (Files.isExecutable(c)) return Optional.of(c.toString());
            }
        }
        return Optional.empty();
    }

    /** @return true if Copilot can be called: the CLI is installed (sign-in is checked on first use) */
    public static boolean available() {
        return cliPath().isPresent();
    }

    /** Starts the shared client on first use; one Copilot CLI process serves every run. */
    private static CopilotClient client() {
        String want = token().orElse("");
        CopilotClient c = CLIENT.get();
        if (c != null && want.equals(clientToken)) return c;
        synchronized (CLIENT) {
            CopilotClient current = CLIENT.get();
            if (current != null && want.equals(clientToken)) return current;
            if (current != null) {
                // a different GitHub token was entered: restart the client with it
                CLIENT.set(null);
                models = null;
                current.close();
            }
            String cli = cliPath().orElseThrow(() -> new LlmException(LlmException.Kind.UNAVAILABLE,
                    "GitHub Copilot CLI not found: install it (version 1.0.55 or later) and sign in, or set COPILOT_CLI_PATH"));
            // CODING_AGENT mode keeps the CLI's own sign-in and settings; every session still turns all tools off
            CopilotClientOptions o = new CopilotClientOptions().setMode(CopilotClientMode.CODING_AGENT).setRuntime(RuntimeConnection.forSpawnedStdio(cli));
            token().ifPresent(t -> o.setGitHub(new ClientGitHubOptions().setToken(t)));
            CopilotClient created = new CopilotClient(o);
            try {
                created.start().get(60, TimeUnit.SECONDS);
                var auth = created.getAuthStatus().get(30, TimeUnit.SECONDS);
                if (!auth.isAuthenticated()) {
                    created.close();
                    throw new LlmException(LlmException.Kind.UNAVAILABLE, "GitHub Copilot is not signed in"
                            + (auth.getStatusMessage() == null ? "" : ": " + auth.getStatusMessage())
                            + ". Run `copilot` and sign in, or set COPILOT_GITHUB_TOKEN.");
                }
            } catch (LlmException e) {
                throw e;
            } catch (Exception e) {
                created.close();
                throw new LlmException(LlmException.Kind.UNAVAILABLE, "could not start GitHub Copilot: " + rootMessage(e), e);
            }
            Runtime.getRuntime().addShutdownHook(new Thread(created::close));
            clientToken = want;
            CLIENT.set(created);
            return created;
        }
    }

    /**
     * @return the model ids this Copilot subscription offers
     * @throws LlmException UNAVAILABLE if Copilot cannot be reached or is not signed in
     */
    public static List<String> listModels() {
        return modelInfos().stream().map(Model::id).toList();
    }

    private static List<Model> modelInfos() {
        if (models != null) return models;
        try {
            models = client().listModels().get(60, TimeUnit.SECONDS);
            return models;
        } catch (LlmException e) {
            throw e;
        } catch (Exception e) {
            throw new LlmException(LlmException.Kind.UNAVAILABLE, "could not list Copilot models: " + rootMessage(e), e);
        }
    }

    /** Strongest first: the order in which Copilot models are picked for the planning and review stages. */
    static final List<String> PREFERRED = List.of(
            "claude-opus-5.5", "gpt-6.3-astra", "claude-opus-5", "gpt-6.2-sol", "claude-sonnet-5.5", "gpt-6.1-terra",
            "gemini-4-carbon", "claude-opus-4.8", "claude-sonnet-5", "gemini-4-neon", "gpt-6-luna", "grok-4.7",
            "claude-sonnet-4.6", "gemini-4-hydrogen", "gpt-5.6-luna", "gemini-3.8-flash", "claude-haiku-5.5");

    /** Best value for code first: the order in which Copilot models are picked for the developer tasks. */
    static final List<String> PREFERRED_IMPLEMENT = List.of(
            "claude-sonnet-5.5", "gpt-6.1-terra", "gpt-6.2-sol", "gemini-4-neon", "claude-sonnet-5", "gpt-6.3-astra",
            "claude-opus-5.5", "gpt-5.3-codex", "gemini-4-carbon", "gpt-6-luna", "claude-sonnet-4.6", "gemini-4-hydrogen");

    /** @return the models this machine's Copilot subscription offers, if they were already listed in this process */
    public static Optional<List<String>> offeredIfKnown() {
        List<Model> m = models;
        return m == null ? Optional.empty() : Optional.of(m.stream().map(Model::id).toList());
    }

    /**
     * Builds a fallback chain from the models a subscription actually offers: the first offered model in
     * {@code preference} (or the requested one), then the best offered model from a <i>different vendor</i>, so one
     * vendor's refusal or outage does not stop the run, then the next best offered model.
     *
     * @param requested  model the run asked for, or null to pick the best offered one
     * @param preference model ids, best first
     * @param offered    model ids the subscription offers
     * @param size       chain length wanted
     * @return offered model ids, best first; empty if none of the preferred models is offered
     */
    static List<String> adaptChain(String requested, List<String> preference, List<String> offered, int size) {
        List<String> ranked = new java.util.ArrayList<>();
        if (requested != null) resolve(requested, offered).ifPresent(ranked::add);
        for (String want : preference) {
            resolve(want, offered).filter(id -> !ranked.contains(id)).ifPresent(ranked::add);
        }
        if (ranked.isEmpty()) return List.of();
        List<String> chain = new java.util.ArrayList<>(List.of(ranked.get(0)));
        ranked.stream().filter(id -> !vendor(id).equals(vendor(chain.get(0)))).findFirst().ifPresent(chain::add);
        for (String id : ranked) {
            if (chain.size() >= size) break;
            if (!chain.contains(id)) chain.add(id);
        }
        return List.copyOf(chain.subList(0, Math.min(size, chain.size())));
    }

    /** @return the vendor part of a Copilot model id: {@code claude}, {@code gpt}, {@code gemini}, ... */
    static String vendor(String id) {
        int dash = id.indexOf('-');
        return (dash < 0 ? id : id.substring(0, dash)).toLowerCase(Locale.ROOT);
    }

    /**
     * Matches a requested model name to one the subscription offers, ignoring case and punctuation
     * ({@code claude-sonnet-5-5} matches {@code claude-sonnet-5.5}).
     *
     * @param requested requested name
     * @param offered   ids the subscription offers
     * @return the matching id, if any
     */
    static Optional<String> resolve(String requested, List<String> offered) {
        if (offered.contains(requested)) return Optional.of(requested);
        String want = normalize(requested);
        return offered.stream().filter(id -> normalize(id).equals(want)).findFirst();
    }

    private static String normalize(String s) {
        return s.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "");
    }

    @Override
    public <T> LlmResult<T> generate(LlmRequest req, Class<T> type) {
        long start = System.currentTimeMillis();
        List<Model> infos = modelInfos();
        String id = resolve(model, infos.stream().map(Model::id).toList())
                .orElseThrow(() -> new LlmException(LlmException.Kind.UNAVAILABLE, "model " + model
                        + " is not offered by this Copilot subscription (available: "
                        + String.join(", ", infos.stream().map(Model::id).toList()) + ")"));
        Model info = infos.stream().filter(m -> m.id().equals(id)).findFirst().orElseThrow();
        ArtifactOutputConverter<T> converter = new ArtifactOutputConverter<>(type);

        CreateSessionOptions cfg = new CreateSessionOptions()
                .setClientName("agentic-sdlc")
                .setModel(id)
                // answer only: no built-in or custom tools, and every permission request is refused
                .setTools(new SessionToolOptions().setAvailableTools(List.of()))
                .setPermissions(new SessionPermissionOptions().setOnRequest((r, inv) -> CompletableFuture.completedFuture(
                        PermissionRequestResult.reject("tools are disabled: reply with JSON only"))))
                .setSystemMessage(new SystemMessageConfig().setMode(SystemMessageMode.REPLACE)
                        .setContent(req.system() + "\n\n" + converter.getFormat()));
        String effort = req.effort();
        if (effort != null && !effort.isBlank() && info.supportedReasoningEfforts() != null
                && info.supportedReasoningEfforts().contains(effort)) {
            cfg.setInference(new SessionInferenceOptions().setReasoningEffort(effort));
        }
        try {
            cfg.setWorkingDirectory(Files.createTempDirectory("sdlc-copilot").toString());
        } catch (java.io.IOException e) {
            throw new LlmException(LlmException.Kind.TRANSIENT, "could not create a Copilot working directory", e);
        }

        AtomicLong in = new AtomicLong(), out = new AtomicLong();
        AtomicReference<String> finish = new AtomicReference<>("");
        java.util.concurrent.atomic.AtomicBoolean contentFilter = new java.util.concurrent.atomic.AtomicBoolean();
        AssistantMessageEvent reply;
        CopilotSession session;
        try {
            session = client().createSession(cfg).get(60, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw classify(e);
        }
        try (session) {
            session.on(AssistantUsageEvent.class, u -> {
                if (u.getData().inputTokens() != null) in.addAndGet(u.getData().inputTokens());
                if (u.getData().outputTokens() != null) out.addAndGet(u.getData().outputTokens());
                if (u.getData().finishReason() != null) finish.set(u.getData().finishReason());
                if (Boolean.TRUE.equals(u.getData().contentFilterTriggered())) contentFilter.set(true);
            });
            reply = session.sendAndWait(new MessageOptions().setPrompt(req.user()), TimeUnit.MINUTES.toMillis(10))
                    .get(11, TimeUnit.MINUTES);
        } catch (Exception e) {
            throw classify(e);
        }
        String f = finish.get().toLowerCase(Locale.ROOT);
        if (f.contains("content_filter") || f.contains("refus") || contentFilter.get()) {
            throw new LlmException(LlmException.Kind.REFUSAL, "model declined the request (finish reason " + f + ")");
        }
        if (f.contains("length") || f.contains("max_tokens")) {
            throw new LlmException(LlmException.Kind.INVALID_OUTPUT, "output truncated (finish reason " + f + ")");
        }
        String text = reply == null || reply.getData() == null ? null : reply.getData().content();
        if (text == null || text.isBlank()) {
            throw new LlmException(LlmException.Kind.INVALID_OUTPUT, "empty reply from Copilot model " + id);
        }
        T entity = converter.convert(stripFences(text));
        String servedBy = reply.getData().model() == null ? id : reply.getData().model();
        return new LlmResult<>(entity, name(), servedBy, in.get(), out.get(), System.currentTimeMillis() - start);
    }

    /** Removes a Markdown code fence around the JSON, which chat models add despite being asked not to. */
    static String stripFences(String text) {
        String t = text.strip();
        if (t.startsWith("```")) {
            int nl = t.indexOf('\n');
            int end = t.lastIndexOf("```");
            if (nl > 0 && end > nl) t = t.substring(nl + 1, end).strip();
        }
        int a = t.indexOf('{'), b = t.lastIndexOf('}');
        return a >= 0 && b > a ? t.substring(a, b + 1) : t;
    }

    /** Maps a Copilot SDK failure onto the gateway's failure kinds. */
    static LlmException classify(Throwable e) {
        if (e instanceof LlmException l) return l;
        Throwable t = e instanceof ExecutionException && e.getCause() != null ? e.getCause() : e;
        if (t instanceof LlmException l) return l;
        String msg = rootMessage(t);
        String m = msg.toLowerCase(Locale.ROOT);
        if (t instanceof TimeoutException || m.contains("timeout") || m.contains("timed out")) {
            return new LlmException(LlmException.Kind.TRANSIENT, "Copilot request timed out: " + msg, e);
        }
        if (m.contains("429") || m.contains("rate limit") || m.contains("503") || m.contains("502") || m.contains("overloaded")) {
            return new LlmException(LlmException.Kind.TRANSIENT, "Copilot is busy: " + msg, e);
        }
        if (m.contains("quota") || m.contains("premium request")) {
            return new LlmException(LlmException.Kind.UNAVAILABLE, "Copilot quota exhausted: " + msg, e);
        }
        return new LlmException(LlmException.Kind.UNAVAILABLE, "Copilot error: " + msg, e);
    }

    private static String rootMessage(Throwable e) {
        Throwable t = e;
        while (t.getCause() != null && t.getCause() != t) t = t.getCause();
        return t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage();
    }
}
