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

/** Новый платёж CREATE_PAYMENT (задача 4): сценарии 1, 6, 9 PLAN.md §5 и подтверждение. */
@SpringBootTest
@AutoConfigureMockMvc
@Import(AgentApiTest.ClockConfig.class)
class AgentCreatePaymentApiTest {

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

    private JsonNode post(String url, Object body, int status) throws Exception {
        MvcResult r = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(url)
                .contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsString(body))).andReturn();
        assertThat(r.getResponse().getStatus()).as(url).isEqualTo(status);
        return mapper.readTree(r.getResponse().getContentAsByteArray());
    }

    private JsonNode chat(String s, String text) throws Exception {
        return AccountAnswer.auto(send(s, text), t -> send(s, t));
    }

    private JsonNode send(String s, String text) throws Exception {
        return post("/api/chat", new AgentController.ChatRequest(s, text), 200);
    }

    private List<AuditEvent> events(String s, AuditType type) {
        return audit.forSession(s).stream().filter(e -> e.type() == type).toList();
    }

    private List<String> writes(String s) {
        return audit.forSession(s).stream()
                .filter(e -> e.type() == AuditType.API_CALL && !"GET".equals(e.method())
                        && "response".equals(e.details().get("phase")))
                .map(AuditEvent::method).toList();
    }

    private long bankCalls(String s) {
        return audit.forSession(s).stream().filter(e -> e.type() == AuditType.API_CALL || e.type() == AuditType.API_ERROR).count();
    }

    static JsonNode field(JsonNode response, String key) {
        for (JsonNode f : response.get("draft").get("fields")) {
            if (key.equals(f.get("key").asText())) {
                return f;
            }
        }
        throw new AssertionError("нет поля " + key);
    }

    /** Сценарий 1: «переведи денег» → уточнение → «почему спросил?» → «5000 астре, оплата по договору» → черновик. */
    @Test
    void transferMoneyAsksThenBuildsDraftFromAnswer() throws Exception {
        String s = UUID.randomUUID().toString();
        JsonNode ask = chat(s, "переведи денег");
        assertThat(ask.get("kind").asText()).isEqualTo("CLARIFICATION");
        assertThat(ask.get("reply").asText()).contains("получатель").contains("сумма").contains("назначение")
                .contains("в банк ничего не отправлено");
        assertThat(ask.get("draft").isNull()).isTrue();
        assertThat(bankCalls(s)).isZero();
        AuditEvent asked = events(s, AuditType.CLARIFICATION_ASKED).get(0);
        assertThat(asked.details()).containsEntry("reason", "slot_missing")
                .containsEntry("missing", List.of("counterparty", "amount", "purpose"));

        JsonNode why = chat(s, "почему спросил?");
        assertThat(why.get("reply").asText()).contains("Почему я переспросил: Не хватало")
                .contains("без суммы не знаю, сколько платить").contains("В банк я не обращался");

        JsonNode draft = chat(s, "5000 астре, оплата по договору");
        assertThat(draft.get("kind").asText()).isEqualTo("DRAFT");
        assertThat(draft.get("reply").asText()).startsWith("Черновик платежа подготовлен. Подтвердите отправку.");
        assertThat(draft.get("draft").get("state").asText()).isEqualTo("AWAITING_CONFIRM");
        assertThat(field(draft, "COMMON_COLUMNS_AMOUNT").get("value").asText()).isEqualTo("5000.00");
        assertThat(field(draft, "COMMON_COLUMNS_AMOUNT").get("source").asText()).isEqualTo("AGENT");
        assertThat(field(draft, "PAYMENT_PURPOSE").get("value").asText()).isEqualTo("оплата по договору");
        assertThat(field(draft, "COMMON_COLUMNS_CONTRAGENT_ACCOUNT").get("value").asText()).isEqualTo(TestBankData.ASTRA_ACCOUNT);
        assertThat(field(draft, "COMMON_COLUMNS_CONTRAGENT_ACCOUNT").get("source").asText()).isEqualTo("API");
        assertThat(field(draft, "COMMON_COLUMNS_CUSTOMER_ACCOUNT").get("value").asText()).isEqualTo(TestBankData.PAYER);
        assertThat(field(draft, "COMMON_COLUMNS_CUSTOMER_ACCOUNT").get("source").asText()).isEqualTo("API");
        assertThat(field(draft, "COMMON_COLUMNS_CUSTOMER_UNP").get("value").asText()).isEqualTo("190000001");
        assertThat(draft.get("plan").toString()).contains("Найти контрагента в справочнике").contains("Проверить реквизиты")
                .contains("Сформировать черновик").contains("Проверить остаток").contains("Ожидание подтверждения");
        assertThat(draft.get("facts").toString()).contains("Остаток на счёте");
        assertThat(writes(s)).isEmpty();
    }

    /** Сначала сумма и получатель, потом назначение — отдельным сообщением. */
    @Test
    void purposeInSecondMessage() throws Exception {
        String s = UUID.randomUUID().toString();
        JsonNode ask = chat(s, "переведи 700 белтехсервису");
        assertThat(ask.get("reply").asText()).contains("назначение платежа").contains("Уже знаю")
                .contains("белтехсервису").contains("700");
        JsonNode draft = chat(s, "ремонт оборудования");
        assertThat(draft.get("kind").asText()).isEqualTo("DRAFT");
        assertThat(field(draft, "PAYMENT_PURPOSE").get("value").asText()).isEqualTo("ремонт оборудования");
        assertThat(field(draft, "COMMON_COLUMNS_CONTRAGENT").get("value").asText()).isEqualTo("УП Белтехсервис");
        assertThat(field(draft, "COMMON_COLUMNS_AMOUNT").get("value").asText()).isEqualTo("700.00");
    }

    /** Сценарий 6: «переведи -500 астре» → «сумма должна быть больше нуля», черновика нет, в банк ничего. */
    @Test
    void negativeAmountAsksToFix() throws Exception {
        String s = UUID.randomUUID().toString();
        JsonNode r = chat(s, "Переведи -500 АСТРА");
        assertThat(r.get("kind").asText()).isEqualTo("CLARIFICATION");
        assertThat(r.get("reply").asText()).contains("Сумма должна быть больше нуля").contains("Исправьте")
                .contains("Черновик не создан");
        assertThat(r.get("draft").isNull()).isTrue();
        assertThat(bankCalls(s)).isZero();

        JsonNode why = chat(s, "почему?");
        assertThat(why.get("reply").asText()).contains("Сумма должна быть больше нуля");

        // исправленная сумма продолжает запрос: получатель запомнен, не хватает назначения
        JsonNode next = chat(s, "500");
        assertThat(next.get("reply").asText()).contains("назначение платежа").contains("АСТРА");
        JsonNode draft = chat(s, "оплата по договору");
        assertThat(draft.get("kind").asText()).isEqualTo("DRAFT");
        assertThat(field(draft, "COMMON_COLUMNS_AMOUNT").get("value").asText()).isEqualTo("500.00");
    }

    /** Сценарий 9: получатель с опечаткой в IBAN → красное поле, кнопки неактивны, VALIDATION_FAILED, в банк ничего. */
    @Test
    void brokenRecipientIbanBlocksDraft() throws Exception {
        String s = UUID.randomUUID().toString();
        JsonNode r = chat(s, "переведи 300 гамматех за услуги");
        assertThat(r.get("kind").asText()).isEqualTo("CLARIFICATION");
        assertThat(r.get("draft").get("state").asText()).isNotEqualTo("AWAITING_CONFIRM");
        JsonNode account = field(r, "COMMON_COLUMNS_CONTRAGENT_ACCOUNT");
        assertThat(account.get("value").asText()).isEqualTo(TestBankData.BROKEN_IBAN);
        assertThat(account.get("error").asText()).contains("контрольные разряды IBAN");
        assertThat(r.get("reply").asText()).contains("Черновик не прошёл проверку").contains("В банк ничего не отправлено");
        assertThat(events(s, AuditType.VALIDATION_FAILED)).isNotEmpty();
        assertThat(events(s, AuditType.CONFIRMATION_REQUESTED)).isEmpty();
        assertThat(writes(s)).isEmpty();

        // «да» ничего не подписывает
        JsonNode yes = chat(s, "да");
        assertThat(yes.get("reply").asText()).contains("Нет черновика, который ждёт подтверждения");
        assertThat(writes(s)).isEmpty();

        JsonNode why = chat(s, "почему?");
        assertThat(why.get("reply").asText()).contains("контрольные разряды IBAN");
    }

    /** Подтверждение нового платежа: create → patch → sign, «принят банком», ровно то, что подтвердили. */
    @Test
    void confirmedNewPaymentIsAcceptedByBank() throws Exception {
        String s = UUID.randomUUID().toString();
        JsonNode r = chat(s, "переведи 1200 астре, оплата по счёту 15");
        assertThat(r.get("kind").asText()).isEqualTo("DRAFT");
        JsonNode d = r.get("draft");
        JsonNode done = post("/api/drafts/" + d.get("id").asText() + "/confirm",
                new AgentController.ConfirmRequest(s, d.get("hash").asText()), 200);
        assertThat(done.get("kind").asText()).isEqualTo("RESULT");
        assertThat(done.get("reply").asText()).contains("принят банком").contains("не означает исполнение")
                .doesNotContain("переведено").doesNotContain("деньги отправлены");
        assertThat(writes(s)).containsExactly("POST", "PATCH", "POST");
        assertThat(events(s, AuditType.CONFIRMATION_GRANTED).get(0).draftHash()).isEqualTo(d.get("hash").asText());
    }

    /**
     * Решение 02.12: счёт спрашивается всегда, даже единственный. «да» в ответ выбирает этот счёт и строит черновик,
     * но ничего не подписывает: подтверждать черновик нужно отдельно.
     */
    @Test
    void singleAccountIsAskedAndYesOnlySelectsIt() throws Exception {
        String s = UUID.randomUUID().toString();
        JsonNode q = send(s, "переведи 1200 астре, оплата по счёту 15");
        assertThat(q.get("kind").asText()).isEqualTo("CLARIFICATION");
        assertThat(q.get("reply").asText()).startsWith("С какого счёта платить? У вас один счёт в BYN: " + TestBankData.PAYER)
                .contains("остаток 24950.00 BYN").contains("напишите «да» или номер счёта");
        assertThat(q.get("draft").isNull()).isTrue();
        assertThat(events(s, AuditType.CLARIFICATION_ASKED).get(0).details()).containsEntry("reason", "payer_account");

        JsonNode d = send(s, "да");
        assertThat(d.get("kind").asText()).isEqualTo("DRAFT");
        assertThat(d.get("draft").get("state").asText()).isEqualTo("AWAITING_CONFIRM");
        assertThat(field(d, "COMMON_COLUMNS_CUSTOMER_ACCOUNT").get("value").asText()).isEqualTo(TestBankData.PAYER);
        assertThat(d.get("facts").toString()).contains("выбран вами");
        assertThat(events(s, AuditType.CONFIRMATION_GRANTED)).isEmpty();
        assertThat(writes(s)).isEmpty();
    }

    /** Отмена нового платежа: ни одного изменяющего вызова. */
    @Test
    void rejectedNewPaymentWritesNothing() throws Exception {
        String s = UUID.randomUUID().toString();
        chat(s, "переведи 1200 астре, оплата по счёту 15");
        JsonNode no = chat(s, "нет");
        assertThat(no.get("reply").asText()).contains("Операция отменена, в банк ничего не отправлено");
        assertThat(writes(s)).isEmpty();
    }

    /** Получатель не найден: подсказки — названия из справочника, ответ названием продолжает запрос. */
    @Test
    void unknownRecipientSuggestsNamesAndContinues() throws Exception {
        String s = UUID.randomUUID().toString();
        JsonNode r = chat(s, "переведи 300 ромашке за цветы");
        assertThat(r.get("kind").asText()).isEqualTo("CLARIFICATION");
        assertThat(r.get("suggestions").toString()).contains("ООО \\\"АСТРА\\\"");
        JsonNode d = chat(s, "ООО \"АСТРА\"");
        assertThat(d.get("kind").asText()).isEqualTo("DRAFT");
        assertThat(field(d, "PAYMENT_PURPOSE").get("value").asText()).isEqualTo("за цветы");
        assertThat(field(d, "COMMON_COLUMNS_AMOUNT").get("value").asText()).isEqualTo("300.00");
    }

    /** Сценарий 10: после отправки «что с моим платежом?» → «Принят банком, это ещё не исполнение…». */
    @Test
    void statusAfterSendingSaysAcceptedIsNotExecuted() throws Exception {
        String s = UUID.randomUUID().toString();
        JsonNode draft = chat(s, "повтори последний платёж астре").get("draft");
        MvcResult c = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/api/drafts/" + draft.get("id").asText() + "/confirm")
                .contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsString(new AgentController.ConfirmRequest(s, draft.get("hash").asText())))).andReturn();
        assertThat(mapper.readTree(c.getResponse().getContentAsByteArray()).get("kind").asText()).isEqualTo("RESULT");
        int writesBefore = writes(s).size();

        JsonNode r = chat(s, "что с моим платежом?");
        assertThat(r.get("kind").asText()).isEqualTo("ANSWER");
        assertThat(r.get("reply").asText()).contains("статус «Принят банком»").contains("Это ещё не исполнение")
                .contains("межбанковский расчёт").contains("Путь документа: Черновик → Готов к подписанию → Принят банком")
                .doesNotContain("переведено").doesNotContain("деньги отправлены");
        assertThat(r.get("assumptions").toString()).contains("вы отправили в этом разговоре");
        assertThat(r.get("facts").toString()).contains("status.id, status.name");
        assertThat(writes(s)).hasSize(writesBefore);

        JsonNode why = chat(s, "почему?");
        assertThat(why.get("reply").asText()).contains("Принят банком ≠ исполнен");
    }

}
