package dev.agentic.sdlc.llm;

import com.sun.net.httpserver.HttpServer;
import dev.agentic.sdlc.model.Artifacts.RequirementSpec;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** OpenAI and Gemini providers against a local mock of each API: same typed artifacts as Claude. */
class ProvidersTest {

    HttpServer mock;
    final AtomicReference<String> lastAuth = new AtomicReference<>();
    final AtomicReference<String> lastBody = new AtomicReference<>();
    volatile int status = 200;
    volatile String reply = "";

    @BeforeEach
    void start() throws Exception {
        mock = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mock.createContext("/", ex -> {
            lastAuth.set(ex.getRequestHeaders().getFirst(ex.getRequestURI().getPath().contains(":generateContent") ? "x-goog-api-key" : "Authorization"));
            lastBody.set(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] b = reply.getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(status, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        mock.start();
        String base = "http://127.0.0.1:" + mock.getAddress().getPort();
        System.setProperty("sdlc.openai.baseUrl", base + "/v1");
        System.setProperty("sdlc.gemini.baseUrl", base + "/v1beta");
        ProviderKeys.set("openai", "test-openai-key");
        ProviderKeys.set("gemini", "test-gemini-key");
    }

    @AfterEach
    void stop() {
        mock.stop(0);
        ProviderKeys.forget("openai");
        ProviderKeys.forget("gemini");
    }

    static String spec() throws Exception {
        return Files.readString(Path.of("scenarios/greenfield/fixtures/requirements.json"));
    }

    static String quote(String s) {
        return dev.agentic.sdlc.util.Json.write(s);
    }

    LlmRequest req() {
        return new LlmRequest("r1", "requirements", "You are the requirements analyst.", "Build a URL shortener.", List.of(), 4000);
    }

    @Test
    void openAiReturnsTypedArtifact() throws Exception {
        reply = "{\"status\":\"completed\",\"model\":\"gpt-test\",\"output\":[{\"type\":\"reasoning\"},{\"type\":\"message\",\"content\":"
                + "[{\"type\":\"output_text\",\"text\":" + quote("```json\n" + spec() + "\n```") + "}]}],"
                + "\"usage\":{\"input_tokens\":120,\"output_tokens\":800}}";
        LlmResult<RequirementSpec> r = new OpenAiProvider("gpt-test").generate(req(), RequirementSpec.class);
        assertThat(r.value().title()).isEqualTo("URL shortener service (v1)");
        assertThat(r.provider()).isEqualTo("openai:gpt-test");
        assertThat(r.outputTokens()).isEqualTo(800);
        assertThat(lastAuth.get()).isEqualTo("Bearer test-openai-key");
        assertThat(lastBody.get()).contains("json_object").contains("JSON Schema").contains("problemStatement");
    }

    @Test
    void openAiRefusalAndBadKeyMapToFailureKinds() {
        reply = "{\"status\":\"completed\",\"output\":[{\"type\":\"message\",\"content\":[{\"type\":\"refusal\",\"refusal\":\"no\"}]}]}";
        assertThatThrownBy(() -> new OpenAiProvider("m").generate(req(), RequirementSpec.class))
                .isInstanceOfSatisfying(LlmException.class, e -> assertThat(e.kind()).isEqualTo(LlmException.Kind.REFUSAL));
        status = 401;
        reply = "{\"error\":{\"message\":\"Incorrect API key provided\"}}";
        assertThatThrownBy(() -> new OpenAiProvider("m").generate(req(), RequirementSpec.class))
                .isInstanceOfSatisfying(LlmException.class, e -> {
                    assertThat(e.kind()).isEqualTo(LlmException.Kind.UNAVAILABLE);
                    assertThat(e.getMessage()).contains("Incorrect API key").doesNotContain("test-openai-key");
                });
    }

    @Test
    void geminiReturnsTypedArtifactAndMapsSafetyStops() throws Exception {
        reply = "{\"candidates\":[{\"finishReason\":\"STOP\",\"content\":{\"parts\":[{\"text\":" + quote(spec()) + "}]}}],"
                + "\"usageMetadata\":{\"promptTokenCount\":90,\"candidatesTokenCount\":700},\"modelVersion\":\"gemini-test\"}";
        LlmResult<RequirementSpec> r = new GeminiProvider("gemini-test").generate(req(), RequirementSpec.class);
        assertThat(r.value().functional()).isNotEmpty();
        assertThat(r.inputTokens()).isEqualTo(90);
        assertThat(lastAuth.get()).isEqualTo("test-gemini-key");
        assertThat(lastBody.get()).contains("application/json");

        reply = "{\"candidates\":[{\"finishReason\":\"SAFETY\",\"content\":{\"parts\":[]}}]}";
        assertThatThrownBy(() -> new GeminiProvider("gemini-test").generate(req(), RequirementSpec.class))
                .isInstanceOfSatisfying(LlmException.class, e -> assertThat(e.kind()).isEqualTo(LlmException.Kind.REFUSAL));
    }

    @Test
    void catalogBuildsChainsAndValidatesModes() {
        assertThat(ProviderCatalog.chain("openai", null)).extracting(LlmProvider::name)
                .containsExactly("openai:gpt-6.3-astra", "openai:gpt-6-luna");
        assertThat(ProviderCatalog.chain("gemini:gemini-4-hydrogen", null)).extracting(LlmProvider::name)
                .containsExactly("gemini:gemini-4-hydrogen", "gemini:gemini-4-neon");
        assertThat(ProviderCatalog.validateMode("openai:gpt-6.2-sol")).isEqualTo("openai:gpt-6.2-sol");
        assertThatThrownBy(() -> ProviderCatalog.validateMode("mistral")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ProviderCatalog.validateMode("openai:bad model!")).isInstanceOf(IllegalArgumentException.class);
        assertThat(ProviderCatalog.describe().toString()).doesNotContain("test-openai-key");
        assertThat(ProviderCatalog.describe()).extracting(m -> m.get("id")).containsExactly("claude", "gemini", "copilot");
    }

    @Test
    void springAiOpenAiReturnsTypedArtifactWithNativeSchema() throws Exception {
        reply = "{\"id\":\"c1\",\"object\":\"chat.completion\",\"created\":1,\"model\":\"gpt-test\",\"choices\":[{\"index\":0,"
                + "\"message\":{\"role\":\"assistant\",\"content\":" + quote(spec()) + "},\"finish_reason\":\"stop\"}],"
                + "\"usage\":{\"prompt_tokens\":120,\"completion_tokens\":800,\"total_tokens\":920}}";
        LlmResult<RequirementSpec> r = new SpringAiProvider("openai", "gpt-test").generate(req(), RequirementSpec.class);
        assertThat(r.value().title()).isEqualTo("URL shortener service (v1)");
        assertThat(r.provider()).isEqualTo("openai:gpt-test");
        assertThat(r.outputTokens()).isEqualTo(800);
        assertThat(lastAuth.get()).isEqualTo("Bearer test-openai-key");
        assertThat(lastBody.get()).contains("json_schema").contains("problemStatement").doesNotContain("$defs");
    }

    @Test
    void springAiMapsRefusalsAndApiErrors() {
        reply = "{\"id\":\"c1\",\"object\":\"chat.completion\",\"created\":1,\"model\":\"gpt-test\",\"choices\":[{\"index\":0,"
                + "\"message\":{\"role\":\"assistant\",\"content\":\"\"},\"finish_reason\":\"content_filter\"}]}";
        assertThatThrownBy(() -> new SpringAiProvider("openai", "m").generate(req(), RequirementSpec.class))
                .isInstanceOfSatisfying(LlmException.class, e -> assertThat(e.kind()).isEqualTo(LlmException.Kind.REFUSAL));
        status = 401;
        reply = "{\"error\":{\"message\":\"Incorrect API key provided\"}}";
        assertThatThrownBy(() -> new SpringAiProvider("openai", "m").generate(req(), RequirementSpec.class))
                .isInstanceOfSatisfying(LlmException.class, e -> {
                    assertThat(e.kind()).isEqualTo(LlmException.Kind.UNAVAILABLE);
                    assertThat(e.getMessage()).contains("401").doesNotContain("test-openai-key");
                });
    }

    @Test
    void springAiGeminiReturnsTypedArtifact() throws Exception {
        reply = "{\"candidates\":[{\"finishReason\":\"STOP\",\"content\":{\"role\":\"model\",\"parts\":[{\"text\":" + quote(spec()) + "}]}}],"
                + "\"usageMetadata\":{\"promptTokenCount\":90,\"candidatesTokenCount\":700},\"modelVersion\":\"gemini-test\"}";
        LlmResult<RequirementSpec> r = new SpringAiProvider("gemini", "gemini-test").generate(req(), RequirementSpec.class);
        assertThat(r.value().functional()).isNotEmpty();
        assertThat(r.inputTokens()).isEqualTo(90);
        assertThat(lastAuth.get()).isEqualTo("test-gemini-key");
    }

    @Test
    void catalogUsesSpringAiByDefault() {
        assertThat(ProviderCatalog.chain("claude", null)).allMatch(p -> p instanceof SpringAiProvider)
                .extracting(LlmProvider::name)
                .containsExactly("claude:claude-opus-5-5", "claude:claude-sonnet-5-5", "claude:claude-opus-4-8");
    }
}
