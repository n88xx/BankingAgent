package by.hack.agent.api;

import by.hack.agent.TestBankData;
import by.hack.agent.audit.AuditLogger;
import by.hack.agent.audit.AuditType;
import by.hack.agent.bank.BankClient;
import by.hack.agent.bank.dto.BalanceDto;
import by.hack.agent.execution.Step;
import by.hack.agent.execution.StepResult;
import by.hack.agent.forecast.ForecastPlanFactory;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Lazy;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.temporal.TemporalAdjusters;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * Точка подключения прогноза (задача 8): реализация-заглушка ForecastPlanFactory пишет в трассу цифры, допущения
 * и пробелы, «почему?» их показывает. Так J2 видит, что от реализации ждёт ядро.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import({AgentApiTest.ClockConfig.class, AgentForecastApiTest.StubForecast.class})
class AgentForecastApiTest {

    private static final Path DATA = TestBankData.createTempDir("24950.00");

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("bank.mode", () -> "fake");
        r.add("data.dir", DATA::toString);
        r.add("audit.file", () -> DATA.resolve("logs/audit.jsonl").toString());
        r.add("confirmation.expiry-check-ms", () -> "3600000");
    }

    /** Заглушка J2: остаток по счёту − «регулярный» платёж АСТРА 3000.00 = запас. */
    @TestConfiguration
    static class StubForecast {
        @Bean
        @org.springframework.context.annotation.Primary
        ForecastPlanFactory forecastPlanFactory(@Lazy BankClient bank) {
            return () -> List.of(
                    new Step("Получить остатки", ctx -> {
                        BalanceDto b = bank.getBalance(TestBankData.PAYER);
                        ctx.cacheBalance(TestBankData.PAYER, b);
                        ctx.trace().fact("Остаток на счёте " + TestBankData.PAYER + ": " + b.balance() + " BYN",
                                "GET /api/v1/accounts/" + TestBankData.PAYER + "/balance → balance");
                        return StepResult.ok();
                    }),
                    new Step("Посчитать прогноз", ctx -> {
                        LocalDate to = ctx.request().dateTo() != null ? LocalDate.parse(ctx.request().dateTo())
                                : ctx.today().with(TemporalAdjusters.lastDayOfMonth());
                        BigDecimal balance = new BigDecimal(ctx.cachedBalance(TestBankData.PAYER).balance());
                        BigDecimal expected = new BigDecimal("3000.00");
                        ctx.trace().fact("Платёж ООО \"АСТРА\" 3000.00 BYN в октябре и 5000.00 в ноябре",
                                "GET /api/v1/clients/2000000020/documents → COMMON_COLUMNS_AMOUNT, COMMON_COLUMNS_DOC_DATE");
                        ctx.trace().assumption("Регулярный платёж ООО \"АСТРА\" повторится до " + to + " в сумме 3000.00 BYN"
                                + " — это предположение, сумма может отличаться");
                        ctx.trace().gap("Данных о поступлениях нет — прогноз их не учитывает, реальный остаток может быть больше");
                        ctx.setAnswer("Хватит: остаток " + balance.toPlainString() + " BYN, ожидаемые списания до " + to + " — "
                                + expected.toPlainString() + " BYN, запас " + balance.subtract(expected).toPlainString() + " BYN.");
                        return StepResult.ok();
                    }));
        }
    }

    @Autowired
    MockMvc mvc;
    @Autowired
    ObjectMapper mapper;
    @Autowired
    AuditLogger audit;

    private JsonNode chat(String s, String text) throws Exception {
        MvcResult r = mvc.perform(post("/api/chat").contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsString(new AgentController.ChatRequest(s, text)))).andReturn();
        assertThat(r.getResponse().getStatus()).isEqualTo(200);
        return mapper.readTree(r.getResponse().getContentAsByteArray());
    }

    /** Сценарий 7: «хватит денег до конца месяца?» → цифры, допущения, пробелы → «почему?». */
    @Test
    void forecastWithNumbersAssumptionsAndGaps() throws Exception {
        String s = UUID.randomUUID().toString();
        JsonNode r = chat(s, "Хватит денег до конца месяца?");
        assertThat(r.get("kind").asText()).isEqualTo("ANSWER");
        assertThat(r.get("reply").asText()).contains("Хватит").contains("24950.00").contains("3000.00")
                .contains("21950.00").contains("2026-12-31");
        assertThat(r.get("plan").toString()).contains("Получить остатки").contains("Посчитать прогноз");
        assertThat(r.get("facts").toString()).contains("/balance → balance");
        assertThat(r.get("assumptions").toString()).contains("предположение");
        assertThat(r.get("gaps").toString()).contains("поступлениях нет");
        assertThat(r.get("draft").isNull()).isTrue();

        JsonNode why = chat(s, "почему?");
        assertThat(why.get("reply").asText()).contains("Остаток на счёте " + TestBankData.PAYER + ": 24950.00 BYN")
                .contains("Допущения").contains("повторится").contains("Чего я не знаю").contains("поступлениях нет");
        assertThat(audit.forSession(s).stream().filter(e -> e.type() == AuditType.API_CALL)
                .noneMatch(e -> !"GET".equals(e.method()))).isTrue();
    }
}
