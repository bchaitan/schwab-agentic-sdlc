package dev.agentic.shortener;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import static org.hamcrest.Matchers.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
class LinkApiIntegrationTest {

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired dev.agentic.shortener.service.ClickRecorder clicks;

    String create(String url) throws Exception {
        String body = mvc.perform(post("/api/v1/links").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"url\":\"" + url + "\"}"))
                .andExpect(status().isCreated())
                .andExpect(header().string("Location", startsWith("/api/v1/links/")))
                .andExpect(jsonPath("$.shortUrl", startsWith("http://sho.rt/")))
                .andReturn().getResponse().getContentAsString();
        JsonNode node = json.readTree(body);
        return node.get("code").asText();
    }

    @Test
    void createRedirectAndCountClicks() throws Exception {
        String code = create("https://example.com/docs");

        mvc.perform(get("/" + code).header("Referer", "https://news.example"))
                .andExpect(status().isTemporaryRedirect())
                .andExpect(header().string("Location", "https://example.com/docs"))
                .andExpect(header().string("Cache-Control", "no-store"));
        mvc.perform(get("/" + code)).andExpect(status().isTemporaryRedirect());
        clicks.flush(); // analytics are persisted asynchronously

        mvc.perform(get("/api/v1/links/" + code + "/stats"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalClicks", is(2)))
                .andExpect(jsonPath("$.topReferrers[0].referrer", is("https://news.example")));
    }

    @Test
    void metadataAndDelete() throws Exception {
        String code = create("https://example.org");
        mvc.perform(get("/api/v1/links/" + code)).andExpect(status().isOk()).andExpect(jsonPath("$.targetUrl", is("https://example.org")));
        mvc.perform(delete("/api/v1/links/" + code)).andExpect(status().isNoContent());
        mvc.perform(get("/" + code)).andExpect(status().isNotFound());
        mvc.perform(delete("/api/v1/links/" + code)).andExpect(status().isNotFound());
    }

    @Test
    void rejectsInvalidInputWithProblemDetails() throws Exception {
        mvc.perform(post("/api/v1/links").contentType(MediaType.APPLICATION_JSON).content("{\"url\":\"http://localhost/admin\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.title", is("Invalid URL")));
        mvc.perform(post("/api/v1/links").contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isBadRequest());
        mvc.perform(get("/api/v1/links/no")).andExpect(status().isBadRequest());
    }

    @Test
    void unknownCodeIs404() throws Exception {
        mvc.perform(get("/zzzzzzz")).andExpect(status().isNotFound());
    }

    @Test
    void healthAndReadiness() throws Exception {
        mvc.perform(get("/healthz")).andExpect(status().isOk()).andExpect(jsonPath("$.status", is("UP")));
        mvc.perform(get("/readyz")).andExpect(status().isOk()).andExpect(jsonPath("$.database", is("UP")));
    }

    @Test
    void propagatesRequestId() throws Exception {
        mvc.perform(get("/healthz").header("X-Request-Id", "abc-12345678"))
                .andExpect(header().string("X-Request-Id", "abc-12345678"));
    }
}
