package by.hack.agent.api;

import by.hack.agent.FaultInjectingBankClient;
import by.hack.agent.TestBankData;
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
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * Поиск платежа и остаток (задача 6): сценарии 2, 3, 8 PLAN.md §5. Сегодня 01.12.2026. В профиле два счёта:
 * PAYER (остаток 24950.00) и второй, по которому банк остаток не отдаёт (404) — частичный ответ.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import({AgentApiTest.ClockConfig.class, FaultInjectingBankClient.Config.class})
class AgentLookupApiTest {

    static final String SECOND = "BY03BPSB30121692710539330020";
    private static final Path DATA = TestBankData.createTempDir("24950.00");

    static {
        TestBankData.writeClient(DATA, "190000001", TestBankData.PAYER, SECOND);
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
    @Autowired
    FaultInjectingBankClient faults;

    @AfterEach
    void heal() {
        faults.heal();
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

    private long writes(String s) {
        return audit.forSession(s).stream().filter(e -> e.type() == AuditType.API_CALL && !"GET".equals(e.method())).count();
    }

    /** Сценарий 2: дата, сумма, назначение, статус, номер — каждое с источником; «почему?» из трассы. */
    @Test
    void findLastAstraPayment() throws Exception {
        String s = UUID.randomUUID().toString();
        JsonNode r = chat(s, "Найди последний платёж АСТРА");
        assertThat(r.get("kind").asText()).isEqualTo("ANSWER");
        assertThat(r.get("reply").asText()).contains("ООО \"АСТРА\"").contains("№ 112").contains("10.11.2026")
                .contains("5000.00 BYN").contains("«Оплата по договору»").contains("«Исполнен»");
        assertThat(r.get("draft").isNull()).isTrue();
        String facts = r.get("facts").toString();
        assertThat(facts).contains("COMMON_COLUMNS_AMOUNT").contains("COMMON_COLUMNS_DOC_DATE")
                .contains("PAYMENT_PURPOSE").contains("status.name").contains("GET /api/v1/clients/2000000020/documents");
        assertThat(r.get("suggestions").toString()).contains("Повтори последний платёж ООО");
        assertThat(writes(s)).isZero();

        JsonNode why = chat(s, "почему?");
        assertThat(why.get("reply").asText()).contains("Шаги:").contains("Найти платежи — выполнен")
                .contains("Сумма: 5000.00 BYN [GET /api/v1/clients/2000000020/documents → документ 20095191, COMMON_COLUMNS_AMOUNT]");
    }

    @Test
    void findByMonthAndRelativePeriod() throws Exception {
        JsonNode oct = chat(UUID.randomUUID().toString(), "покажи платежи за октябрь");
        assertThat(oct.get("kind").asText()).isEqualTo("ANSWER");
        assertThat(oct.get("reply").asText()).contains("№ 105").contains("01.10.2026").contains("3000.00");

        JsonNode nov = chat(UUID.randomUUID().toString(), "найди платежи астре за прошлый месяц");
        assertThat(nov.get("reply").asText()).contains("№ 112");

        JsonNode any = chat(UUID.randomUUID().toString(), "найди последний платёж");
        assertThat(any.get("reply").asText()).contains("№ 118").contains("получатель УП Белтехсервис")
                .contains("Всего найдено платежей: 3");

        JsonNode byNumber = chat(UUID.randomUUID().toString(), "найди платёж № 105");
        assertThat(byNumber.get("reply").asText()).contains("№ 105").doesNotContain("Всего найдено");
    }

    /** Сценарий 3: несуществующий контрагент → подсказки из справочника. */
    @Test
    void unknownCounterpartyOffersAlternatives() throws Exception {
        String s = UUID.randomUUID().toString();
        JsonNode r = chat(s, "найди платёж ромашке");
        assertThat(r.get("kind").asText()).isEqualTo("CLARIFICATION");
        assertThat(r.get("reply").asText()).contains("Не нашёл «ромашке»");
        assertThat(r.get("suggestions").toString()).contains("Найди последний платёж ООО");

        JsonNode why = chat(s, "почему?");
        assertThat(why.get("reply").asText()).contains("Почему я переспросил").contains("нет в справочнике");
    }

    /** Сценарий 3: пустой период → «за этот период платежей нет» + «за 3 месяца», «за всё время», другой контрагент. */
    @Test
    void emptyPeriodOffersWiderSearch() throws Exception {
        String s = UUID.randomUUID().toString();
        JsonNode r = chat(s, "найди платежи белтехсервису за октябрь");
        assertThat(r.get("kind").asText()).isEqualTo("CLARIFICATION");
        assertThat(r.get("reply").asText()).contains("За этот период (01.10.2026–31.10.2026) платежей в адрес УП Белтехсервис нет")
                .contains("за 3 месяца").contains("за всё время").contains("по другому контрагенту");
        assertThat(r.get("suggestions").toString()).contains("Найди последний платёж УП Белтехсервис за всё время");

        JsonNode all = chat(s, "Найди последний платёж УП Белтехсервис за всё время");
        assertThat(all.get("kind").asText()).isEqualTo("ANSWER");
        assertThat(all.get("reply").asText()).contains("№ 118");
    }

    @Test
    void balanceShowsEachAccountAndTotalWithGapForFailedAccount() throws Exception {
        String s = UUID.randomUUID().toString();
        JsonNode r = chat(s, "какой у меня остаток?");
        assertThat(r.get("kind").asText()).isEqualTo("ANSWER");
        assertThat(r.get("reply").asText()).contains(TestBankData.PAYER + " — 24950.00 BYN")
                .contains("Итого в BYN: 24950.00 BYN").contains("неполный итог").contains(SECOND);
        assertThat(r.get("facts").toString()).contains("/balance → balance");
        assertThat(r.get("gaps").toString()).contains("Остаток по счёту " + SECOND + " не получен");
        assertThat(r.get("plan").toString()).contains("Получить счета клиента").contains("Получить остатки")
                .contains("Посчитать итог");
    }

    /** Сценарий 8: 500 на балансе → понятное сообщение и альтернатива → «почему не получилось?». */
    @Test
    void balance500GivesAlternativeAndExplanation() throws Exception {
        faults.fail("balance", 500);
        String s = UUID.randomUUID().toString();
        JsonNode r = chat(s, "какой у меня остаток?");
        assertThat(r.get("kind").asText()).isEqualTo("ERROR");
        assertThat(r.get("reply").asText()).contains("Не могу показать остаток").contains("Попробуйте чуть позже")
                .contains("последние платежи");
        assertThat(r.get("suggestions").toString()).contains("Найди последний платёж");
        assertThat(r.toString()).doesNotContain("Exception");

        JsonNode why = chat(s, "почему не получилось?");
        assertThat(why.get("reply").asText()).contains("Почему не получилось:").contains("/balance")
                .contains("500").contains("повторил один раз").contains("Не сделано: получить остаток");

        faults.heal();
        JsonNode ok = chat(s, "какой у меня остаток?");
        assertThat(ok.get("kind").asText()).isEqualTo("ANSWER");
    }

    @Test
    void statusByNumberAndUnknownNumber() throws Exception {
        JsonNode r = chat(UUID.randomUUID().toString(), "статус платежа № 105");
        assertThat(r.get("kind").asText()).isEqualTo("ANSWER");
        assertThat(r.get("reply").asText()).contains("№ 105").contains("«Исполнен»").contains("списание проведено");

        JsonNode none = chat(UUID.randomUUID().toString(), "что с платежом № 999");
        assertThat(none.get("kind").asText()).isEqualTo("CLARIFICATION");
        assertThat(none.get("reply").asText()).contains("№ 999 не нашёл");

        JsonNode latest = chat(UUID.randomUUID().toString(), "что с моим платежом?");
        assertThat(latest.get("kind").asText()).isEqualTo("ANSWER");
        assertThat(latest.get("assumptions").toString()).contains("беру последний по дате платёж");
    }

    /**
     * Прогноз (ForecastService, J2): остаток 24950.00; АСТРА платили в октябре (3000.00) и ноябре (5000.00) —
     * 2 из 3 месяцев, регулярный, медиана 4000.00; Белтехсервис один раз — не регулярный. Запас 20950.00.
     * Поступлений в данных нет — это пробел; «почему?» показывает факты, допущения и пробелы.
     */
    @Test
    void forecastFromHistory() throws Exception {
        String s = UUID.randomUUID().toString();
        JsonNode r = chat(s, "хватит денег до конца месяца?");
        assertThat(r.get("kind").asText()).isEqualTo("ANSWER");
        assertThat(r.get("reply").asText()).contains("хватит").contains("24950.00").contains("4000.00")
                .contains("20950.00").doesNotContain("Белтехсервис");
        assertThat(r.get("facts").toString()).contains("Регулярный платёж ООО \\\"АСТРА\\\": 2 из 3");
        assertThat(r.get("assumptions").toString()).contains("медиана");
        assertThat(r.get("gaps").toString()).contains("Поступлений");
        JsonNode why = chat(s, "почему?");
        assertThat(why.get("reply").asText()).contains("Поступлений").contains("медиана");
    }

    @Test
    void forecastWhenBalanceUnavailable() throws Exception {
        faults.fail("balance", 500);
        JsonNode r = chat(UUID.randomUUID().toString(), "хватит денег до конца месяца?");
        assertThat(r.get("kind").asText()).isEqualTo("ERROR");
        assertThat(r.get("reply").asText()).contains("Не могу построить прогноз").contains("В банк ничего не отправлено");
    }

    @Test
    void documentsUnavailableForSearch() throws Exception {
        faults.fail("documents", 500);
        JsonNode r = chat(UUID.randomUUID().toString(), "найди последний платёж астра");
        assertThat(r.get("kind").asText()).isEqualTo("ERROR");
        assertThat(r.get("reply").asText()).contains("Не могу найти платежи").contains("Попробуйте позже");
    }
}
