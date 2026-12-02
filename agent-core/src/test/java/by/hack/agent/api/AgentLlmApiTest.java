package by.hack.agent.api;

import by.hack.agent.TestBankData;
import by.hack.agent.audit.AuditEvent;
import by.hack.agent.audit.AuditLogger;
import by.hack.agent.audit.AuditType;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * Агент с llm.enabled=true на заглушке Ollama (задача 9): ответ модели идёт через тот же SlotValidator и план,
 * подтверждение по-прежнему решает код по исходному тексту; мусор модели → регулярки, причина в журнале.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(AgentApiTest.ClockConfig.class)
class AgentLlmApiTest {

    private static final Path DATA = TestBankData.createTempDir("24950.00");
    private static final Path PROMPTS = DATA.resolve("prompts");
    /** Ответы «модели» по тексту пользователя; нет в карте — мусор. */
    private static final Map<String, String> ANSWERS = new ConcurrentHashMap<>();
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final HttpServer OLLAMA;

    static {
        try {
            Files.createDirectories(PROMPTS);
            by.hack.agent.nlu.OllamaIntentExtractorTest.writePrompts(PROMPTS);
            OLLAMA = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            OLLAMA.createContext("/api/chat", ex -> {
                JsonNode body = JSON.readTree(ex.getRequestBody());
                String user = body.get("messages").get(1).get("content").asText();
                String content = ANSWERS.getOrDefault(user, "не знаю, что ответить");
                byte[] out = JSON.writeValueAsBytes(Map.of("message", Map.of("role", "assistant", "content", content)));
                ex.getResponseHeaders().add("Content-Type", "application/json");
                ex.sendResponseHeaders(200, out.length);
                ex.getResponseBody().write(out);
                ex.close();
            });
            OLLAMA.start();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @AfterAll
    static void stop() {
        OLLAMA.stop(0);
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("bank.mode", () -> "fake");
        r.add("data.dir", DATA::toString);
        r.add("audit.file", () -> DATA.resolve("logs/audit.jsonl").toString());
        r.add("confirmation.expiry-check-ms", () -> "3600000");
        r.add("llm.enabled", () -> "true");
        r.add("llm.base-url", () -> "http://127.0.0.1:" + OLLAMA.getAddress().getPort());
        r.add("llm.prompts-dir", PROMPTS::toString);
        r.add("llm.timeout-seconds", () -> "2");
    }

    @Autowired
    MockMvc mvc;
    @Autowired
    ObjectMapper mapper;
    @Autowired
    AuditLogger audit;

    private static String nlu(String intent, String cp, String amount, String purpose) {
        return "{\"intent\":\"" + intent + "\",\"counterparty\":" + q(cp) + ",\"amount\":" + q(amount)
                + ",\"purpose\":" + q(purpose) + ",\"dateFrom\":null,\"dateTo\":null,\"documentRef\":null}";
    }

    private static String q(String s) {
        return s == null ? "null" : "\"" + s + "\"";
    }

    private JsonNode chat(String s, String text) throws Exception {
        return AccountAnswer.auto(send(s, text), t -> send(s, t));
    }

    private JsonNode send(String s, String text) throws Exception {
        MvcResult r = mvc.perform(post("/api/chat").contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsString(new AgentController.ChatRequest(s, text)))).andReturn();
        assertThat(r.getResponse().getStatus()).isEqualTo(200);
        return mapper.readTree(r.getResponse().getContentAsByteArray());
    }

    private AuditEvent parsed(String s, int index) {
        return audit.forSession(s).stream().filter(e -> e.type() == AuditType.INTENT_PARSED).toList().get(index);
    }

    @Test
    void modelParsesAndCodeValidates() throws Exception {
        // модель разобрала текст, который регулярки не понимают; минус в сумме ловит SlotValidator, а не модель
        ANSWERS.put("скинь астре минус пятьсот", nlu("CREATE_PAYMENT", "астре", "-500", null));
        String s = UUID.randomUUID().toString();
        JsonNode r = chat(s, "скинь астре минус пятьсот");
        assertThat(r.get("reply").asText()).contains("Сумма должна быть больше нуля");
        assertThat(parsed(s, 0).details()).containsEntry("parser", "llm").doesNotContainKey("fallbackReason");
    }

    @Test
    void continuationWithModelSlots() throws Exception {
        ANSWERS.put("надо заплатить", nlu("CREATE_PAYMENT", null, null, null));
        ANSWERS.put("пять тысяч астре за договор", nlu("UNKNOWN", "астре", "5000", "за договор"));
        String s = UUID.randomUUID().toString();
        assertThat(chat(s, "надо заплатить").get("kind").asText()).isEqualTo("CLARIFICATION");
        JsonNode d = chat(s, "пять тысяч астре за договор");
        assertThat(d.get("kind").asText()).isEqualTo("DRAFT");
        assertThat(AgentCreatePaymentApiTest.field(d, "COMMON_COLUMNS_AMOUNT").get("value").asText()).isEqualTo("5000.00");
    }

    @Test
    void garbageFromModelFallsBackToRegexAndIsAudited() throws Exception {
        String s = UUID.randomUUID().toString();
        JsonNode r = chat(s, "повтори последний платёж астре");
        assertThat(r.get("kind").asText()).isEqualTo("DRAFT");
        assertThat(parsed(s, 0).details()).containsEntry("parser", "fallback").containsEntry("fallbackReason", "invalid_json");
    }

    @Test
    void modelConfirmDoesNotSignWithoutExplicitYes() throws Exception {
        // модель решила, что «ну давай, наверное» — подтверждение; подписывает только код по точной фразе
        ANSWERS.put("ну давай, наверное", nlu("CONFIRM", null, null, null));
        String s = UUID.randomUUID().toString();
        chat(s, "повтори последний платёж астре");
        JsonNode r = chat(s, "ну давай, наверное");
        assertThat(r.get("draft").get("state").asText()).isEqualTo("AWAITING_CONFIRM");
        assertThat(audit.forSession(s).stream().filter(e -> e.type() == AuditType.API_CALL)
                .allMatch(e -> "GET".equals(e.method()))).isTrue();
        assertThat(audit.forSession(s).stream().noneMatch(e -> e.type() == AuditType.CONFIRMATION_GRANTED)).isTrue();
    }

}
