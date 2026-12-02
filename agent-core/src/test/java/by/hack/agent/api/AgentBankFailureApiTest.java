package by.hack.agent.api;

import by.hack.agent.FaultInjectingBankClient;
import by.hack.agent.TestBankData;
import by.hack.agent.audit.AuditEvent;
import by.hack.agent.audit.AuditLogger;
import by.hack.agent.audit.AuditType;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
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

import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * Ошибки API банка (задача 5, DAY2 J1.10): один повтор GET и альтернатива на каждом шаге, без стектрейсов;
 * «почему не получилось?» называет вызов, код и что не сделано. Запись не повторяется.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import({AgentApiTest.ClockConfig.class, FaultInjectingBankClient.Config.class})
class AgentBankFailureApiTest {

    private static final Path DATA = TestBankData.createTempDir("24950.00");

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("bank.mode", () -> "fake");
        r.add("data.dir", DATA::toString);
        r.add("audit.file", () -> DATA.resolve("logs/audit.jsonl").toString());
        r.add("confirmation.expiry-check-ms", () -> "3600000");
    }

    @Autowired
    MockMvc mvc;
    @Autowired
    ObjectMapper mapper;
    @Autowired
    AuditLogger audit;
    @Autowired
    FaultInjectingBankClient faults;

    @AfterEach
    void heal() {
        faults.heal();
        faults.resetCalls();
    }

    private JsonNode post(String url, Object body) throws Exception {
        MvcResult r = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(url)
                .contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsString(body))).andReturn();
        assertThat(r.getResponse().getStatus()).as(url).isEqualTo(200);
        return mapper.readTree(r.getResponse().getContentAsByteArray());
    }

    private JsonNode chat(String s, String text) throws Exception {
        return AccountAnswer.auto(send(s, text), t -> send(s, t));
    }

    private JsonNode send(String s, String text) throws Exception {
        return post("/api/chat", new AgentController.ChatRequest(s, text));
    }

    private List<AuditEvent> bankEvents(String s, String endpointPart) {
        return audit.forSession(s).stream()
                .filter(e -> (e.type() == AuditType.API_CALL || e.type() == AuditType.API_ERROR)
                        && e.endpoint() != null && e.endpoint().contains(endpointPart)).toList();
    }

    private static void noTechnicalLeak(JsonNode r) {
        assertThat(r.toString()).doesNotContain("Exception").doesNotContain("at by.hack").doesNotContain("java.");
    }

    @Test
    void counterpartiesUnavailableSaysTryLater() throws Exception {
        faults.fail("counterparties", 500);
        String s = UUID.randomUUID().toString();
        JsonNode r = chat(s, "повтори последний платёж астре");
        assertThat(r.get("kind").asText()).isEqualTo("ERROR");
        assertThat(r.get("reply").asText()).contains("Не могу найти получателя").contains("Попробуйте позже")
                .contains("В банк ничего не отправлено");
        noTechnicalLeak(r);
        // ровно один повтор, у каждой попытки свой X-Request-ID
        List<AuditEvent> calls = bankEvents(s, "/counterparties");
        assertThat(calls).extracting(e -> e.details().get("attempt")).containsExactly(1, 2);
        assertThat(calls.get(0).requestId()).isNotEqualTo(calls.get(1).requestId());
        assertThat(faults.calls("counterparties")).isEqualTo(2);

        JsonNode why = chat(s, "почему не получилось?");
        assertThat(why.get("reply").asText()).contains("Почему не получилось:")
                .contains("GET /api/v1/clients/2000000020/counterparties").contains("500")
                .contains("повторил один раз").contains("Не сделано: найти получателя");
    }

    @Test
    void documentsUnavailableOffersNewPayment() throws Exception {
        faults.fail("documents", 503);
        String s = UUID.randomUUID().toString();
        JsonNode r = chat(s, "повтори последний платёж астре");
        assertThat(r.get("reply").asText()).contains("Не могу найти прошлый платёж")
                .contains("Могу подготовить новый платёж").contains("если назовёте сумму");
        assertThat(r.get("suggestions").toString()).contains("Переведи ООО");
        assertThat(faults.calls("documents")).isEqualTo(2);
        noTechnicalLeak(r);
    }

    @Test
    void balanceUnavailableStillShowsDraftWithGap() throws Exception {
        faults.fail("balance", 500);
        String s = UUID.randomUUID().toString();
        JsonNode r = chat(s, "повтори последний платёж астре");
        assertThat(r.get("kind").asText()).isEqualTo("DRAFT");
        assertThat(r.get("draft").get("state").asText()).isEqualTo("AWAITING_CONFIRM");
        assertThat(r.get("gaps").toString()).contains("не проверен").contains("банк может отклонить");
        // по 2 попытки (с повтором): при вопросе «с какого счёта?» (показать остатки) и на шаге «Проверить остаток»
        assertThat(faults.calls("balance")).isEqualTo(4);

        JsonNode why = chat(s, "почему?");
        assertThat(why.get("reply").asText()).contains("Остаток по счёту").contains("ошибкой 500")
                .contains("банк может отклонить");
    }

    @Test
    void transientFailureIsHiddenByRetry() throws Exception {
        String s = UUID.randomUUID().toString();
        // разовый сбой: первая попытка 500, повтор успешен — пользователь сбоя не замечает, в журнале обе попытки
        faults.failTimes("counterparties", 500, 1);
        JsonNode r = chat(s, "повтори последний платёж астре");
        assertThat(r.get("kind").asText()).isEqualTo("DRAFT");
        List<AuditEvent> calls = bankEvents(s, "/counterparties");
        // первое сообщение: сбой и успешный повтор; второе («первый» — выбор счёта) снова читает справочник
        assertThat(calls.subList(0, 2)).extracting(AuditEvent::type).containsExactly(AuditType.API_ERROR, AuditType.API_CALL);
        assertThat(calls.subList(0, 2)).extracting(e -> e.details().get("attempt")).containsExactly(1, 2);
    }

    @Test
    void writeFailureIsNotRetriedAndOutcomeUnknown() throws Exception {
        String s = UUID.randomUUID().toString();
        JsonNode draft = chat(s, "повтори последний платёж астре").get("draft");
        faults.fail("sign", 500);
        JsonNode r = post("/api/drafts/" + draft.get("id").asText() + "/confirm",
                new AgentController.ConfirmRequest(s, draft.get("hash").asText()));
        assertThat(r.get("kind").asText()).isEqualTo("ERROR");
        assertThat(r.get("reply").asText()).contains("Результат неизвестен").contains("Не отправляйте платёж повторно")
                .doesNotContain("ничего не отправлено");
        assertThat(faults.calls("sign")).isEqualTo(1);
        assertThat(r.get("suggestions").size()).isZero();
    }

    @Test
    void createPaymentWithClientProfileUnavailable() throws Exception {
        faults.fail("client", 500);
        String s = UUID.randomUUID().toString();
        JsonNode r = chat(s, "переведи 300 астре за услуги");
        assertThat(r.get("kind").asText()).isEqualTo("ERROR");
        assertThat(r.get("reply").asText()).contains("Не удалось получить ваши счета").contains("ничего не отправлено");
        assertThat(faults.calls("client")).isEqualTo(2);
        JsonNode why = chat(s, "почему не получилось?");
        assertThat(why.get("reply").asText()).contains("GET /api/v1/clients/2000000020").contains("500");
    }
}
