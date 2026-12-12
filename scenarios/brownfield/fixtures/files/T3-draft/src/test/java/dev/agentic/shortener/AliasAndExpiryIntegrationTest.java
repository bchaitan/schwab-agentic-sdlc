package dev.agentic.shortener;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import java.time.Duration;
import java.time.Instant;

import static org.hamcrest.Matchers.is;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = "spring.main.allow-bean-definition-overriding=true")
@AutoConfigureMockMvc
class AliasAndExpiryIntegrationTest {

    static final Instant T0 = Instant.parse("2026-12-12T12:00:00Z");

    @TestConfiguration
    static class ClockOverride {
        @Bean
        @Primary
        MutableClock clock() {
            return new MutableClock(T0);
        }
    }

    @Autowired MockMvc mvc;
    @Autowired MutableClock clock;

    ResultActions create(String body) throws Exception {
        return mvc.perform(post("/api/v1/links").contentType(MediaType.APPLICATION_JSON).content(body));
    }

    @Test
    void customAliasIsUsedAndConflictsAreRejectedNotOverwritten() throws Exception {
        create("{\"url\":\"https://example.com/one\",\"customAlias\":\"launch-2026\"}")
                .andExpect(status().isCreated()).andExpect(jsonPath("$.code", is("launch-2026")));
        create("{\"url\":\"https://example.com/two\",\"customAlias\":\"launch-2026\"}")
                .andExpect(status().isConflict());
        mvc.perform(get("/launch-2026")).andExpect(status().isTemporaryRedirect())
                .andExpect(header().string("Location", "https://example.com/one"));
    }

    @Test
    void reservedAndMalformedAliasesAreRejected() throws Exception {
        create("{\"url\":\"https://example.com\",\"customAlias\":\"healthz\"}").andExpect(status().isBadRequest());
        create("{\"url\":\"https://example.com\",\"customAlias\":\"a b\"}").andExpect(status().isBadRequest());
        create("{\"url\":\"https://example.com\",\"customAlias\":\"ab\"}").andExpect(status().isBadRequest());
    }

    @Test
    void linkRedirectsUntilExpiryThenReturns410ButKeepsStats() throws Exception {
        String expires = T0.plus(Duration.ofHours(1)).toString();
        create("{\"url\":\"https://example.com/sale\",\"customAlias\":\"flash-sale\",\"expiresAt\":\"" + expires + "\"}")
                .andExpect(status().isCreated()).andExpect(jsonPath("$.expiresAt", is(expires)));

        mvc.perform(get("/flash-sale")).andExpect(status().isTemporaryRedirect());
        clock.advance(Duration.ofHours(2));
        mvc.perform(get("/flash-sale")).andExpect(status().isGone());

        mvc.perform(get("/api/v1/links/flash-sale/stats")).andExpect(status().isOk()).andExpect(jsonPath("$.totalClicks", is(1)));
    }

    @Test
    void expiryMustBeInTheFuture() throws Exception {
        create("{\"url\":\"https://example.com\",\"expiresAt\":\"" + T0.minusSeconds(1) + "\"}").andExpect(status().isBadRequest());
    }
}
