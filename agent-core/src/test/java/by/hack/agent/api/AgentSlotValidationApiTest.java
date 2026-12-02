package by.hack.agent.api;

import by.hack.agent.TestBankData;
import by.hack.agent.audit.AuditEvent;
import by.hack.agent.audit.AuditLogger;
import by.hack.agent.audit.AuditType;
import by.hack.agent.nlu.FallbackParser;
import by.hack.agent.nlu.Intent;
import by.hack.agent.nlu.ParsedRequest;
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
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doReturn;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * R4: слоты проверяет код при любом интенте, а не только при том, для которого есть план.
 * FallbackParser интенты CREATE_PAYMENT / BALANCE не выдаёт — подменяем его ответ (как будет у LLM, контракт E).
 * Отдельный Spring-контекст: spy парсера не влияет на AgentApiTest; заглушки сбрасываются после каждого теста.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(AgentApiTest.ClockConfig.class)
class AgentSlotValidationApiTest {

    private static final Path DATA = TestBankData.createTempDir("24950.00");

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("bank.mode", () -> "fake");
        r.add("data.dir", DATA::toString);
        r.add("audit.file", () -> DATA.resolve("logs/audit.jsonl").toString());
        r.add("confirmation.timeout-seconds", () -> "120");
    }

    @Autowired
    MockMvc mvc;
    @Autowired
    ObjectMapper mapper;
    @Autowired
    AuditLogger audit;
    @MockitoSpyBean
    FallbackParser parser;

    private JsonNode chat(String session, String text) throws Exception {
        return AccountAnswer.auto(send(session, text), t -> send(session, t));
    }

    private JsonNode send(String session, String text) throws Exception {
        MvcResult r = mvc.perform(post("/api/chat").contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsString(new AgentController.ChatRequest(session, text)))).andReturn();
        assertThat(r.getResponse().getStatus()).isEqualTo(200);
        return mapper.readTree(r.getResponse().getContentAsByteArray());
    }

    private JsonNode confirm(String session, JsonNode draft) throws Exception {
        MvcResult r = mvc.perform(post("/api/drafts/" + draft.get("id").asText() + "/confirm")
                .contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsString(new AgentController.ConfirmRequest(session, draft.get("hash").asText()))))
                .andReturn();
        assertThat(r.getResponse().getStatus()).isEqualTo(200);
        return mapper.readTree(r.getResponse().getContentAsByteArray());
    }

    private void parsesAs(String text, ParsedRequest request) {
        doReturn(request).when(parser).parse(text);
    }

    private List<AuditEvent> events(String session, AuditType type) {
        return audit.forSession(session).stream().filter(e -> e.type() == type).toList();
    }

    @Test
    void createPaymentWithNegativeAmountAsksToFixIt() throws Exception {
        String s = UUID.randomUUID().toString();
        parsesAs("переведи -500 астре", new ParsedRequest(Intent.CREATE_PAYMENT, "астре", "-500", null, null, null, null));

        JsonNode r = chat(s, "переведи -500 астре");
        assertThat(r.get("kind").asText()).isEqualTo("CLARIFICATION");
        // ошибка слота названа, просим исправить (новый платёж агент выполняет с задачи 4)
        assertThat(r.get("reply").asText()).contains("Сумма должна быть больше нуля").contains("Исправьте")
                .contains("Черновик не создан, в банк ничего не отправлено").doesNotContain("пока не умею");
        assertThat(r.get("draft").isNull()).isTrue();
        assertThat(r.get("suggestions")).isEmpty();

        List<AuditEvent> asked = events(s, AuditType.CLARIFICATION_ASKED);
        assertThat(asked).hasSize(1);
        assertThat(asked.get(0).details()).containsEntry("reason", "slot_invalid")
                .containsEntry("intent", "CREATE_PAYMENT").containsEntry("slots", List.of("amount"))
                .containsEntry("supported", true);
        // ни одного вызова банка, плана нет
        assertThat(events(s, AuditType.API_CALL)).isEmpty();
        assertThat(events(s, AuditType.PLAN_BUILT)).isEmpty();
    }

    @Test
    void createPaymentWithoutPurposeAsksForIt() throws Exception {
        String s = UUID.randomUUID().toString();
        parsesAs("переведи 500 астре", new ParsedRequest(Intent.CREATE_PAYMENT, "астре", "500", null, null, null, null));

        JsonNode r = chat(s, "переведи 500 астре");
        assertThat(r.get("kind").asText()).isEqualTo("CLARIFICATION");
        assertThat(r.get("reply").asText()).contains("назначение платежа");
        assertThat(r.get("draft").isNull()).isTrue();
        assertThat(events(s, AuditType.CLARIFICATION_ASKED).get(0).details())
                .containsEntry("reason", "slot_missing").containsEntry("intent", "CREATE_PAYMENT")
                .containsEntry("missing", List.of("purpose"));
        assertThat(events(s, AuditType.API_CALL)).isEmpty();
    }

    @Test
    void balanceWithBadDateAsksAboutDate() throws Exception {
        String s = UUID.randomUUID().toString();
        parsesAs("остаток на 2026-13-01", new ParsedRequest(Intent.BALANCE, null, null, null, "2026-13-01", null, null));

        JsonNode r = chat(s, "остаток на 2026-13-01");
        assertThat(r.get("kind").asText()).isEqualTo("CLARIFICATION");
        // у запроса остатка черновика не бывает: про черновик не пишем; остаток агент выполняет с задачи 6
        assertThat(r.get("reply").asText()).contains("Дата «2026-13-01» не распознана").contains("Исправьте")
                .contains("В банк я не обращался").doesNotContainIgnoringCase("черновик не создан");
        assertThat(events(s, AuditType.CLARIFICATION_ASKED).get(0).details())
                .containsEntry("reason", "slot_invalid").containsEntry("slots", List.of("dateFrom"))
                .containsEntry("supported", true);
        assertThat(events(s, AuditType.API_CALL)).isEmpty();
    }

    /** Некорректный слот при висящем черновике: черновик не тронут, ответ несёт его, подтверждение проходит. */
    @Test
    void invalidSlotsKeepPendingDraft() throws Exception {
        String s = UUID.randomUUID().toString();
        JsonNode draft = chat(s, "повтори последний платёж астре").get("draft");
        long callsBefore = events(s, AuditType.API_CALL).size();
        parsesAs("переведи -500 астре", new ParsedRequest(Intent.CREATE_PAYMENT, "астре", "-500", null, null, null, null));

        JsonNode r = chat(s, "переведи -500 астре");
        assertThat(r.get("kind").asText()).isEqualTo("CLARIFICATION");
        assertThat(r.get("reply").asText()).contains("больше нуля").contains("Новый черновик не создан")
                .contains("по-прежнему ждёт подтверждения");
        assertThat(r.get("suggestions").size()).isZero();
        assertThat(r.get("draft").get("id").asText()).isEqualTo(draft.get("id").asText());
        assertThat(r.get("draft").get("state").asText()).isEqualTo("AWAITING_CONFIRM");
        assertThat(events(s, AuditType.API_CALL)).hasSize((int) callsBefore);
        assertThat(events(s, AuditType.CONFIRMATION_REJECTED)).isEmpty();

        JsonNode done = confirm(s, draft);
        assertThat(done.get("kind").asText()).isEqualTo("RESULT");
    }

    /** Повтор платежа: поведение прежнее (корректный запрос строит черновик, сумма при повторе — уточнение). */
    @Test
    void repeatPaymentUnchanged() throws Exception {
        String s = UUID.randomUUID().toString();
        JsonNode ok = chat(s, "повтори последний платёж астре");
        assertThat(ok.get("kind").asText()).isEqualTo("DRAFT");
        assertThat(ok.get("draft").get("state").asText()).isEqualTo("AWAITING_CONFIRM");

        String s2 = UUID.randomUUID().toString();
        parsesAs("повтори платёж астре на 300", new ParsedRequest(Intent.REPEAT_PAYMENT, "астре", "300", null, null, null, null));
        JsonNode r = chat(s2, "повтори платёж астре на 300");
        assertThat(r.get("kind").asText()).isEqualTo("CLARIFICATION");
        assertThat(r.get("reply").asText()).contains("прежней суммой")
                .contains("Черновик не создан, в банк ничего не отправлено").doesNotContain("пока не умею выполнять");
        assertThat(events(s2, AuditType.CLARIFICATION_ASKED).get(0).details())
                .containsEntry("reason", "slot_invalid").containsEntry("intent", "REPEAT_PAYMENT")
                .containsEntry("supported", true);
        assertThat(events(s2, AuditType.API_CALL)).isEmpty();
    }
}
