package by.hack.agent.api;

import by.hack.agent.TestBankData;
import by.hack.agent.audit.AuditEvent;
import by.hack.agent.audit.AuditLogger;
import by.hack.agent.audit.AuditType;
import by.hack.agent.draft.ConfirmationService;
import by.hack.agent.execution.ExecutionContext;
import by.hack.agent.execution.ExecutionOutcome;
import by.hack.agent.response.ResponseComposer;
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
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * R3: внутренние сбои при висящем черновике и после записи в банк. Сбои провоцируются подменой бинов (spy);
 * заглушки Mockito сбрасываются после каждого теста.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(AgentApiTest.ClockConfig.class)
class AgentFailureApiTest {

    private static final Path DATA = TestBankData.createTempDir("24950.00");

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("bank.mode", () -> "fake");
        r.add("data.dir", DATA::toString);
        r.add("audit.file", () -> DATA.resolve("logs/audit.jsonl").toString());
        r.add("confirmation.timeout-seconds", () -> "120");
        // фоновая проверка истечения вызывает шпион ConfirmationService в другом потоке и ломает doThrow/doAnswer
        r.add("confirmation.expiry-check-ms", () -> "3600000");
    }

    @Autowired
    MockMvc mvc;
    @Autowired
    ObjectMapper mapper;
    @Autowired
    AuditLogger audit;
    @MockitoSpyBean
    ResponseComposer composer;
    @MockitoSpyBean
    ConfirmationService confirmation;

    private JsonNode call(String url, String body) throws Exception {
        MvcResult r = mvc.perform(post(url).contentType(MediaType.APPLICATION_JSON).content(body)).andReturn();
        assertThat(r.getResponse().getStatus()).as(url).isEqualTo(200);
        return mapper.readTree(r.getResponse().getContentAsByteArray());
    }

    private JsonNode chat(String session, String text) throws Exception {
        return AccountAnswer.auto(send(session, text), t -> send(session, t));
    }

    private JsonNode send(String session, String text) throws Exception {
        return call("/api/chat", mapper.writeValueAsString(new AgentController.ChatRequest(session, text)));
    }

    private JsonNode confirm(String session, JsonNode draft) throws Exception {
        return call("/api/drafts/" + draft.get("id").asText() + "/confirm",
                mapper.writeValueAsString(new AgentController.ConfirmRequest(session, draft.get("hash").asText())));
    }

    private List<AuditEvent> writes(String session) {
        return audit.forSession(session).stream()
                .filter(e -> e.type() == AuditType.API_CALL && !"GET".equals(e.method())
                        && "response".equals(e.details().get("phase"))).toList();
    }

    /** R3.2: сбой после подписи — не «в банк ничего не отправлено», а «результат неизвестен», без подсказки повтора. */
    @Test
    void failureAfterSignSaysOutcomeUnknown() throws Exception {
        String s = UUID.randomUUID().toString();
        JsonNode draft = chat(s, "повтори последний платёж астре").get("draft");
        doAnswer(inv -> {
            ExecutionContext ctx = inv.getArgument(0);
            if (ctx.outcome() == ExecutionOutcome.COMPLETED) {
                throw new IllegalStateException("сбой после подписи");
            }
            return inv.callRealMethod();
        }).when(composer).compose(any(), anyLong());

        JsonNode r = confirm(s, draft);
        assertThat(r.get("kind").asText()).isEqualTo("ERROR");
        assertThat(r.get("reply").asText()).contains("результат неизвестен").contains("Не отправляйте платёж повторно")
                .doesNotContain("ничего не отправлено").doesNotContain("Попробуйте ещё раз");
        assertThat(r.get("suggestions").size()).isZero();
        assertThat(r.get("draft").get("state").asText()).isEqualTo("CONFIRMED");
        assertThat(writes(s)).extracting(AuditEvent::method).containsExactly("POST", "PATCH", "POST");

        // следующий сбой, не связанный с записью, уже не выдаётся за «результат неизвестен»
        doThrow(new IllegalStateException("сбой")).when(composer).nothingToConfirm(any());
        JsonNode next = chat(s, "да");
        assertThat(next.get("reply").asText()).contains("Внутренняя ошибка").doesNotContain("результат неизвестен");
    }

    /** R3.3: сбой при ответе, когда висящий черновик тот же, что на входе, — ответ несёт его, подтверждение проходит. */
    @Test
    void failureWithSamePendingDraftKeepsIt() throws Exception {
        String s = UUID.randomUUID().toString();
        JsonNode draft = chat(s, "повтори последний платёж астре").get("draft");
        doThrow(new IllegalStateException("сбой")).when(composer).pendingDraftHint(any(), anyLong());

        JsonNode r = chat(s, "ок");
        assertThat(r.get("kind").asText()).isEqualTo("ERROR");
        assertThat(r.get("reply").asText()).contains("Внутренняя ошибка").contains("по-прежнему ждёт подтверждения");
        assertThat(r.get("draft").get("id").asText()).isEqualTo(draft.get("id").asText());
        assertThat(r.get("draft").get("state").asText()).isEqualTo("AWAITING_CONFIRM");

        JsonNode done = confirm(s, draft);
        assertThat(done.get("kind").asText()).isEqualTo("RESULT");
        assertThat(done.get("reply").asText()).contains("принят банком");
    }

    /**
     * R3.3: сбой после построения нового черновика (до запроса подтверждения) — новый не выдаётся за «прежний»
     * и закрывается (без срока он бы не истёк), прежний уже отменён заменой — так и говорим.
     */
    @Test
    void failureAfterNewDraftClosesItAndDoesNotCallItPrevious() throws Exception {
        String s = UUID.randomUUID().toString();
        String firstId = chat(s, "повтори последний платёж астре").get("draft").get("id").asText();
        doThrow(new IllegalStateException("сбой")).when(confirmation).requestConfirmation(any());

        // новый запрос сразу отменяет прежний черновик, и ответ (вопрос о счёте) прямо об этом говорит
        JsonNode q = send(s, "повтори последний платёж белтехсервису");
        assertThat(q.get("reply").asText()).contains("С какого счёта платить?")
                .contains("Прежний черновик платежа (получатель ООО \"АСТРА\", сумма 5000.00 BYN) отменён");
        JsonNode r = send(s, "первый");
        assertThat(r.get("kind").asText()).isEqualTo("ERROR");
        assertThat(r.get("draft").isNull()).isTrue();
        assertThat(r.get("reply").asText()).contains("ничего не отправлено").doesNotContain("по-прежнему");
        List<AuditEvent> rejected = audit.forSession(s).stream()
                .filter(e -> e.type() == AuditType.CONFIRMATION_REJECTED).toList();
        assertThat(rejected).hasSize(2);
        assertThat(rejected.get(0).draftId()).isEqualTo(firstId);
        assertThat(rejected.get(1).draftId()).isNotEqualTo(firstId);
        assertThat(rejected.get(1).details()).containsEntry("actor", "agent");

        // подтверждать нечего, в банк ничего не ушло
        assertThat(chat(s, "да").get("reply").asText()).contains("Нет черновика");
        assertThat(writes(s)).isEmpty();
    }

    /** Доработка 1: закрытие черновика упало уже после reject() — запасная ветка не бросает, ответ нормальный. */
    @Test
    void fallbackCloseDoesNotThrowWhenDraftAlreadyRejected() throws Exception {
        String s = UUID.randomUUID().toString();
        doThrow(new IllegalStateException("сбой")).when(confirmation).requestConfirmation(any());
        doAnswer(inv -> {
            ExecutionContext ctx = inv.getArgument(0);
            ctx.draft().reject();
            throw new IllegalStateException("сбой внутри закрытия");
        }).when(confirmation).closeUnconfirmable(any(), anyString());

        JsonNode r = chat(s, "повтори последний платёж астре");
        assertThat(r.get("kind").asText()).isEqualTo("ERROR");
        assertThat(r.get("reply").asText()).contains("Внутренняя ошибка агента");
        assertThat(r.get("draft").isNull()).isTrue();
        // план отменён запасной веткой: «почему?» не говорит, что что-то ждёт подтверждения
        assertThat(chat(s, "почему?").get("reply").asText()).doesNotContain("ждёт вашего подтверждения");
        assertThat(chat(s, "да").get("reply").asText()).contains("Нет черновика");
        assertThat(writes(s)).isEmpty();

        // красная линия 6: аварийное закрытие попало в журнал ровно один раз
        List<AuditEvent> rejected = rejectedForCreatedDraft(s);
        assertThat(rejected).hasSize(1);
        assertThat(rejected.get(0).details()).containsEntry("actor", "agent");
        assertThat(String.valueOf(rejected.get(0).details().get("reason"))).contains("аварийное закрытие");
    }

    /** Доработка R3d.1: closeUnconfirmable записал событие и упал позже — аварийная запись не дублирует его. */
    @Test
    void emergencyCloseDoesNotDuplicateAlreadyLoggedRejection() throws Exception {
        String s = UUID.randomUUID().toString();
        doThrow(new IllegalStateException("сбой")).when(confirmation).requestConfirmation(any());
        doAnswer(inv -> {
            inv.callRealMethod();
            throw new IllegalStateException("сбой после записи в журнал (например, в docNumbers.release)");
        }).when(confirmation).closeUnconfirmable(any(), anyString());

        JsonNode r = chat(s, "повтори последний платёж астре");
        assertThat(r.get("kind").asText()).isEqualTo("ERROR");
        List<AuditEvent> rejected = rejectedForCreatedDraft(s);
        assertThat(rejected).hasSize(1);
        assertThat(String.valueOf(rejected.get(0).details().get("reason"))).doesNotContain("аварийное");
        assertThat(writes(s)).isEmpty();
    }

    /** CONFIRMATION_REJECTED по черновику, созданному в сессии (DRAFT_CREATED). */
    private List<AuditEvent> rejectedForCreatedDraft(String s) {
        String draftId = audit.forSession(s).stream().filter(e -> e.type() == AuditType.DRAFT_CREATED)
                .findFirst().orElseThrow().draftId();
        return audit.forSession(s).stream()
                .filter(e -> e.type() == AuditType.CONFIRMATION_REJECTED && draftId.equals(e.draftId())).toList();
    }

    /**
     * Доработка 2: сбой сборки ответа после запроса подтверждения — план отменён (не «ждёт подтверждения»),
     * в журнале своя причина, а не «подтверждение не запрашивалось».
     */
    @Test
    void failureAfterConfirmationRequestCancelsPlanWithOwnReason() throws Exception {
        String s = UUID.randomUUID().toString();
        doAnswer(inv -> {
            ExecutionContext ctx = inv.getArgument(0);
            if (ctx.outcome() == ExecutionOutcome.WAITING_CONFIRMATION) {
                throw new IllegalStateException("сбой сборки ответа");
            }
            return inv.callRealMethod();
        }).when(composer).compose(any(), anyLong());

        JsonNode r = chat(s, "повтори последний платёж астре");
        assertThat(r.get("kind").asText()).isEqualTo("ERROR");
        assertThat(r.get("draft").isNull()).isTrue();

        List<AuditType> types = audit.forSession(s).stream().map(AuditEvent::type).toList();
        assertThat(types).containsSubsequence(AuditType.CONFIRMATION_REQUESTED, AuditType.CONFIRMATION_REJECTED);
        AuditEvent closed = audit.forSession(s).stream()
                .filter(e -> e.type() == AuditType.CONFIRMATION_REJECTED).findFirst().orElseThrow();
        assertThat(closed.details()).containsEntry("actor", "agent");
        assertThat(String.valueOf(closed.details().get("reason"))).contains("внутренняя ошибка")
                .doesNotContain("не запрашивалось");

        JsonNode why = chat(s, "почему?");
        assertThat(why.get("reply").asText()).doesNotContain("ждёт вашего подтверждения");
        assertThat(why.get("draft").get("state").asText()).isEqualTo("REJECTED");
        assertThat(chat(s, "да").get("reply").asText()).contains("Нет черновика");
        assertThat(writes(s)).isEmpty();
    }

    /** Доработка 3: «нет» выполнено, упала сборка ответа — честно «черновик отменён», без «новый не подготовлен». */
    @Test
    void failureAfterTextRejectSaysDraftCancelled() throws Exception {
        String s = UUID.randomUUID().toString();
        chat(s, "повтори последний платёж астре");
        doAnswer(inv -> {
            ExecutionContext ctx = inv.getArgument(0);
            if (ctx.outcome() == ExecutionOutcome.CANCELLED) {
                throw new IllegalStateException("сбой сборки ответа");
            }
            return inv.callRealMethod();
        }).when(composer).compose(any(), anyLong());

        JsonNode r = chat(s, "нет");
        assertThat(r.get("kind").asText()).isEqualTo("ERROR");
        assertThat(r.get("reply").asText()).contains("Черновик отменён").contains("ничего не отправлено")
                .doesNotContain("новый черновик не подготовлен").doesNotContain("запрос не обработан");
        assertThat(audit.forSession(s)).anyMatch(e -> e.type() == AuditType.CONFIRMATION_REJECTED);
        assertThat(writes(s)).isEmpty();
    }

    /**
     * Доработка 4: после подписания сбой в следующем действии («почему?») — не «в банк ничего не отправлено»
     * и без подсказки повтора, а результат прежней операции.
     */
    @Test
    void failureAfterEarlierWriteDoesNotSuggestRepeat() throws Exception {
        String s = UUID.randomUUID().toString();
        JsonNode draft = chat(s, "повтори последний платёж астре").get("draft");
        assertThat(confirm(s, draft).get("kind").asText()).isEqualTo("RESULT");
        doThrow(new IllegalStateException("сбой объяснения")).when(composer).explain(any(), any());

        JsonNode r = chat(s, "почему?");
        assertThat(r.get("kind").asText()).isEqualTo("ERROR");
        assertThat(r.get("reply").asText()).contains("не удалось обработать запрос").contains("принят банком")
                .doesNotContain("ничего не отправлено").doesNotContain("Попробуйте ещё раз");
        assertThat(r.get("suggestions").size()).isZero();
        assertThat(writes(s)).extracting(AuditEvent::method).containsExactly("POST", "PATCH", "POST");
    }

    /** R3.3: то же в новой сессии — ответ без черновика, черновик закрыт. */
    @Test
    void failureBeforeConfirmationRequestInFreshSession() throws Exception {
        String s = UUID.randomUUID().toString();
        doThrow(new IllegalStateException("сбой")).when(confirmation).requestConfirmation(any());

        JsonNode r = chat(s, "повтори последний платёж астре");
        assertThat(r.get("kind").asText()).isEqualTo("ERROR");
        assertThat(r.get("draft").isNull()).isTrue();
        assertThat(r.get("reply").asText()).contains("В банк ничего не отправлено").doesNotContain("Прежний");
        assertThat(chat(s, "да").get("reply").asText()).contains("Нет черновика");
        assertThat(writes(s)).isEmpty();
    }
}
