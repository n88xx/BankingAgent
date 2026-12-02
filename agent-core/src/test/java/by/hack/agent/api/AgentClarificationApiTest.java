package by.hack.agent.api;

import by.hack.agent.TestBankData;
import by.hack.agent.audit.AuditEvent;
import by.hack.agent.audit.AuditLogger;
import by.hack.agent.audit.AuditType;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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
 * Уточнения с сохранением контекста (задача 3, DAY2 J1.8). В профиле клиента два BYN-счёта, а в документах счёт,
 * которого в профиле нет (как в реальных данных, PLAN.md §6): повтор спрашивает «с какого счёта платить?».
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(AgentApiTest.ClockConfig.class)
class AgentClarificationApiTest {

    static final String ACC_1 = "BY02BPSB30121962750139330010";
    static final String ACC_2 = "BY03BPSB30121692710539330020";
    private static final Path DATA = TestBankData.createTempDir("24950.00");

    static {
        TestBankData.writeClient(DATA, "190000001", ACC_1, ACC_2);
        TestBankData.writeBalances(DATA, TestBankData.balance(ACC_1, "933", "BYN", "8000.00"),
                TestBankData.balance(ACC_2, "933", "BYN", "20000.00"));
    }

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

    private JsonNode chat(String session, String text) throws Exception {
        MvcResult r = mvc.perform(post("/api/chat").contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsString(new AgentController.ChatRequest(session, text)))).andReturn();
        assertThat(r.getResponse().getStatus()).isEqualTo(200);
        return mapper.readTree(r.getResponse().getContentAsByteArray());
    }

    private List<AuditEvent> events(String s, AuditType type) {
        return audit.forSession(s).stream().filter(e -> e.type() == type).toList();
    }

    private long writes(String s) {
        return audit.forSession(s).stream().filter(e -> e.type() == AuditType.API_CALL && !"GET".equals(e.method())).count();
    }

    @Test
    void threeMessageChainEndsInDraft() throws Exception {
        String s = UUID.randomUUID().toString();

        JsonNode first = chat(s, "повтори последний платёж");
        assertThat(first.get("kind").asText()).isEqualTo("CLARIFICATION");
        assertThat(first.get("reply").asText()).contains("укажите получателя");

        JsonNode second = chat(s, "астре");
        assertThat(second.get("kind").asText()).isEqualTo("CLARIFICATION");
        assertThat(second.get("reply").asText()).startsWith("С какого счёта платить?").contains(ACC_1).contains(ACC_2);
        assertThat(second.get("suggestions").toString()).contains("Со счёта " + ACC_2);

        JsonNode third = chat(s, "со второго");
        assertThat(third.get("kind").asText()).isEqualTo("DRAFT");
        assertThat(third.get("reply").asText()).startsWith("Черновик платежа подготовлен. Подтвердите отправку.");
        JsonNode account = field(third, "COMMON_COLUMNS_CUSTOMER_ACCOUNT");
        assertThat(account.get("value").asText()).isEqualTo(ACC_2);
        assertThat(account.get("source").asText()).isEqualTo("API");
        assertThat(third.get("facts").toString()).contains("выбран вами");

        List<AuditEvent> asked = events(s, AuditType.CLARIFICATION_ASKED);
        assertThat(asked).hasSize(2);
        assertThat(asked.get(0).details()).containsEntry("reason", "slot_missing").containsEntry("missing", List.of("counterparty"));
        assertThat(asked.get(1).details()).containsEntry("reason", "payer_account")
                .containsEntry("missing", List.of("payerAccount"));
        assertThat(String.valueOf(asked.get(1).details().get("explanation"))).contains("несколько счетов в BYN");
        assertThat(writes(s)).isZero();
    }

    @Test
    void lastDigitsOfAccountAlsoSelect() throws Exception {
        String s = UUID.randomUUID().toString();
        chat(s, "повтори последний платёж астре");
        JsonNode r = chat(s, "0010");
        assertThat(r.get("kind").asText()).isEqualTo("DRAFT");
        assertThat(field(r, "COMMON_COLUMNS_CUSTOMER_ACCOUNT").get("value").asText()).isEqualTo(ACC_1);
        // остаток проверен по выбранному счёту: 8000 ≥ 5000
        assertThat(r.get("facts").toString()).contains("Остаток на счёте " + ACC_1 + ": 8000.00");
    }

    @Test
    void whyAskedExplainsWhatWasMissingAndKeepsWaiting() throws Exception {
        String s = UUID.randomUUID().toString();
        chat(s, "повтори последний платёж астре");

        JsonNode why = chat(s, "почему спросил?");
        assertThat(why.get("kind").asText()).isEqualTo("ANSWER");
        assertThat(why.get("reply").asText()).contains("Почему я переспросил:").contains("несколько счетов в BYN")
                .contains(ACC_1).contains("это решает владелец денег");

        // «почему?» ожидание не сбросило: ответ на вопрос продолжает запрос
        JsonNode r = chat(s, ACC_2);
        assertThat(r.get("kind").asText()).isEqualTo("DRAFT");
    }

    @Test
    void newExplicitIntentResetsWaiting() throws Exception {
        String s = UUID.randomUUID().toString();
        chat(s, "повтори последний платёж");
        // новый явный интент: не «получатель = …», а новый запрос
        JsonNode r = chat(s, "повтори последний платёж белтехсервису");
        assertThat(r.get("reply").asText()).startsWith("С какого счёта платить?");
        JsonNode d = chat(s, "первый");
        assertThat(d.get("kind").asText()).isEqualTo("DRAFT");
        assertThat(field(d, "COMMON_COLUMNS_CONTRAGENT").get("value").asText()).isEqualTo("УП Белтехсервис");
    }

    @Test
    void rejectResetsWaiting() throws Exception {
        String s = UUID.randomUUID().toString();
        chat(s, "повтори последний платёж астре");
        JsonNode no = chat(s, "нет");
        assertThat(no.get("reply").asText()).contains("запрос отменён");
        // ответ «второй» больше не продолжает отменённый запрос
        JsonNode after = chat(s, "второй");
        assertThat(after.get("kind").asText()).isNotEqualTo("DRAFT");
        assertThat(writes(s)).isZero();
    }

    @Test
    void notFoundCounterpartyKeepsContextForNextName() throws Exception {
        String s = UUID.randomUUID().toString();
        JsonNode r = chat(s, "повтори последний платёж ромашке");
        assertThat(r.get("kind").asText()).isEqualTo("CLARIFICATION");
        JsonNode next = chat(s, "астре");
        assertThat(next.get("reply").asText()).startsWith("С какого счёта платить?");
    }

    @Test
    void pickAccountUnderstandsAnswers() {
        List<String> options = List.of(ACC_1, ACC_2);
        assertThat(AgentService.pickAccount(options, "со счёта " + ACC_2)).isEqualTo(ACC_2);
        assertThat(AgentService.pickAccount(options, "BY03 BPSB 3012 1692 7105 3933 0020")).isEqualTo(ACC_2);
        assertThat(AgentService.pickAccount(options, "0010")).isEqualTo(ACC_1);
        assertThat(AgentService.pickAccount(options, "первый")).isEqualTo(ACC_1);
        assertThat(AgentService.pickAccount(options, "со второго")).isEqualTo(ACC_2);
        assertThat(AgentService.pickAccount(options, "2")).isEqualTo(ACC_2);
        assertThat(AgentService.pickAccount(options, "не знаю")).isNull();
    }

    private static JsonNode field(JsonNode response, String key) {
        for (JsonNode f : response.get("draft").get("fields")) {
            if (key.equals(f.get("key").asText())) {
                return f;
            }
        }
        throw new AssertionError("нет поля " + key);
    }
}
