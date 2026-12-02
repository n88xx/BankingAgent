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
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/** Контракт B целиком: чат → черновик → подтверждение / отмена / истечение, плюс журнал (контракт C). */
@SpringBootTest
@AutoConfigureMockMvc
class AgentApiTest {

    private static final Path DATA = TestBankData.createTempDir("24950.00");
    private static final Path AUDIT = DATA.resolve("logs/audit.jsonl");

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("bank.mode", () -> "fake");
        r.add("data.dir", DATA::toString);
        r.add("audit.file", AUDIT::toString);
        r.add("confirmation.timeout-seconds", () -> "120");
    }

    /** Часы, которые тест может сдвигать (для истечения черновика). */
    static class MutableClock extends Clock {
        private volatile Instant now = Instant.parse("2026-12-01T12:00:00Z");

        void advance(Duration d) {
            now = now.plus(d);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return Clock.fixed(now, zone);
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    @TestConfiguration
    static class ClockConfig {
        @Bean
        @Primary
        MutableClock testClock() {
            return new MutableClock();
        }
    }

    @Autowired
    MockMvc mvc;
    @Autowired
    ObjectMapper mapper;
    @Autowired
    AuditLogger audit;
    @Autowired
    MutableClock clock;
    @Autowired
    AgentService agentService;

    private JsonNode call(String url, String body, int expectedStatus) throws Exception {
        MvcResult r = mvc.perform(post(url).contentType(MediaType.APPLICATION_JSON).content(body)).andReturn();
        assertThat(r.getResponse().getStatus()).as(url).isEqualTo(expectedStatus);
        return mapper.readTree(r.getResponse().getContentAsByteArray());
    }

    private JsonNode chat(String session, String text) throws Exception {
        return AccountAnswer.auto(send(session, text), t -> send(session, t));
    }

    private JsonNode send(String session, String text) throws Exception {
        return call("/api/chat", mapper.writeValueAsString(new AgentController.ChatRequest(session, text)), 200);
    }

    private JsonNode confirm(String session, JsonNode draft, String hash, int status) throws Exception {
        return call("/api/drafts/" + draft.get("id").asText() + "/confirm",
                mapper.writeValueAsString(new AgentController.ConfirmRequest(session, hash)), status);
    }

    private List<AuditType> types(String session) {
        return audit.forSession(session).stream().map(AuditEvent::type).toList();
    }

    private List<AuditEvent> writes(String session) {
        return audit.forSession(session).stream()
                .filter(e -> e.type() == AuditType.API_CALL && !"GET".equals(e.method())
                        && "response".equals(e.details().get("phase"))).toList();
    }

    private static List<String> statuses(JsonNode response) {
        return response.get("plan").findValuesAsText("status");
    }

    @Test
    void repeatPaymentConfirmAndSign() throws Exception {
        String s = UUID.randomUUID().toString();
        JsonNode r = chat(s, "повтори последний платёж астре");

        assertThat(r.get("kind").asText()).isEqualTo("DRAFT");
        assertThat(r.get("reply").asText()).startsWith("Черновик платежа подготовлен. Подтвердите отправку.")
                .contains("ООО \"АСТРА\"").contains("5000.00").contains("Оплата по договору");
        assertThat(statuses(r)).containsExactly("DONE", "DONE", "DONE", "DONE", "WAITING", "PENDING", "PENDING", "PENDING");
        JsonNode draft = r.get("draft");
        assertThat(draft.get("state").asText()).isEqualTo("AWAITING_CONFIRM");
        assertThat(draft.get("hash").asText()).matches("[0-9a-f]{64}");
        assertThat(draft.get("expiresAt").asText()).isEqualTo(clock.instant().plusSeconds(120).toString());
        assertThat(draft.get("fields").findValuesAsText("source")).contains("API", "AGENT");
        assertThat(r.get("facts").get(0).get("source").asText()).startsWith("GET /api/v1/clients/2000000020/counterparties");
        assertThat(writes(s)).isEmpty();

        // чужой хеш → 409, в банк ничего не ушло
        JsonNode bad = confirm(s, draft, "0".repeat(64), 409);
        assertThat(bad.get("kind").asText()).isEqualTo("ERROR");
        assertThat(bad.get("reply").asText()).contains("не совпадают");
        assertThat(writes(s)).isEmpty();

        JsonNode done = confirm(s, draft, draft.get("hash").asText(), 200);
        assertThat(done.get("kind").asText()).isEqualTo("RESULT");
        assertThat(done.get("reply").asText()).contains("принят банком").contains("ещё не означает исполнение")
                .doesNotContain("переведен").doesNotContain("переведён");
        assertThat(statuses(done)).containsOnly("DONE");
        assertThat(done.get("draft").get("state").asText()).isEqualTo("CONFIRMED");

        // повторное подтверждение → 409
        confirm(s, draft, draft.get("hash").asText(), 409);

        assertThat(types(s)).containsSubsequence(
                AuditType.USER_MESSAGE, AuditType.INTENT_PARSED, AuditType.PLAN_BUILT, AuditType.API_CALL,
                AuditType.DRAFT_CREATED, AuditType.CONFIRMATION_REQUESTED, AuditType.VALIDATION_FAILED,
                AuditType.CONFIRMATION_GRANTED, AuditType.API_CALL, AuditType.DOCUMENT_SIGNED);
        assertThat(writes(s)).extracting(AuditEvent::method).containsExactly("POST", "PATCH", "POST");
        assertThat(writes(s)).allMatch(e -> e.requestId() != null && draft.get("hash").asText().equals(e.draftHash()));
        AuditEvent granted = audit.forSession(s).stream()
                .filter(e -> e.type() == AuditType.CONFIRMATION_GRANTED).findFirst().orElseThrow();
        assertThat(granted.draftHash()).isEqualTo(draft.get("hash").asText());

        // аудит через API и в файле
        MvcResult auditResult = mvc.perform(get("/api/audit").param("sessionId", s)).andReturn();
        assertThat(mapper.readTree(auditResult.getResponse().getContentAsByteArray()).size())
                .isEqualTo(audit.forSession(s).size());
        assertThat(java.nio.file.Files.readString(AUDIT)).contains(s).contains("CONFIRMATION_GRANTED");
    }

    @Test
    void rejectSendsNothingToBank() throws Exception {
        String s = UUID.randomUUID().toString();
        JsonNode draft = chat(s, "повтори последний платёж астре").get("draft");

        JsonNode r = call("/api/drafts/" + draft.get("id").asText() + "/reject",
                mapper.writeValueAsString(new AgentController.RejectRequest(s)), 200);
        assertThat(r.get("kind").asText()).isEqualTo("RESULT");
        assertThat(r.get("reply").asText()).isEqualTo("Операция отменена, в банк ничего не отправлено.");
        assertThat(r.get("draft").get("state").asText()).isEqualTo("REJECTED");
        assertThat(statuses(r).subList(4, 8)).containsOnly("SKIPPED");
        assertThat(types(s)).contains(AuditType.CONFIRMATION_REJECTED);
        assertThat(writes(s)).isEmpty();

        // после отмены подтвердить нельзя
        confirm(s, draft, draft.get("hash").asText(), 409);
        assertThat(writes(s)).isEmpty();
    }

    @Test
    void textConfirmationAndWhyQuestion() throws Exception {
        String s = UUID.randomUUID().toString();
        chat(s, "повтори последний платёж астре");

        JsonNode why = chat(s, "почему?");
        assertThat(why.get("kind").asText()).isEqualTo("ANSWER");
        assertThat(why.get("reply").asText()).contains("Факты").contains("/counterparties").contains("Допущения");
        assertThat(types(s)).contains(AuditType.EXPLANATION_GIVEN);

        JsonNode done = chat(s, "да");
        assertThat(done.get("kind").asText()).isEqualTo("RESULT");
        assertThat(done.get("reply").asText()).contains("принят банком");
        AuditEvent granted = audit.forSession(s).stream()
                .filter(e -> e.type() == AuditType.CONFIRMATION_GRANTED).findFirst().orElseThrow();
        assertThat(granted.details()).containsEntry("channel", "chat");

        assertThat(chat(s, "да").get("reply").asText()).contains("Нет черновика");
    }

    @Test
    void draftExpiresWithoutWrites() throws Exception {
        String s = UUID.randomUUID().toString();
        JsonNode draft = chat(s, "повтори последний платёж астре").get("draft");

        clock.advance(Duration.ofSeconds(121));
        JsonNode r = confirm(s, draft, draft.get("hash").asText(), 409);
        assertThat(r.get("reply").asText()).contains("истекло").contains("ничего не отправлено");
        assertThat(r.get("draft").get("state").asText()).isEqualTo("EXPIRED");
        assertThat(types(s)).contains(AuditType.CONFIRMATION_EXPIRED);
        assertThat(writes(s)).isEmpty();
    }

    @Test
    void newRequestSupersedesPendingDraft() throws Exception {
        String s = UUID.randomUUID().toString();
        JsonNode first = chat(s, "повтори последний платёж астре").get("draft");
        JsonNode second = chat(s, "повтори последний платёж белтехсервису").get("draft");
        assertThat(second.get("id").asText()).isNotEqualTo(first.get("id").asText());

        JsonNode r = confirm(s, first, first.get("hash").asText(), 404);
        assertThat(r.get("kind").asText()).isEqualTo("ERROR");
        assertThat(types(s)).contains(AuditType.CONFIRMATION_REJECTED);
        assertThat(writes(s)).isEmpty();
    }

    @Test
    void clarificationAndBadRequests() throws Exception {
        String s = UUID.randomUUID().toString();
        JsonNode notFound = chat(s, "повтори платёж ромашке");
        assertThat(notFound.get("kind").asText()).isEqualTo("CLARIFICATION");
        assertThat(notFound.get("draft").isNull()).isTrue();
        assertThat(notFound.get("suggestions").size()).isPositive();
        assertThat(types(s)).contains(AuditType.CLARIFICATION_ASKED);

        assertThat(chat(s, "какая погода").get("kind").asText()).isEqualTo("CLARIFICATION");

        call("/api/chat", "{\"text\":\"привет\"}", 400);
        call("/api/chat", "не json", 400);
        call("/api/drafts/d-0000beef/confirm", "{\"sessionId\":\"" + s + "\",\"hash\":\"" + "0".repeat(64) + "\"}", 404);
        call("/api/drafts/d-0000beef/confirm", "{\"sessionId\":\"" + s + "\"}", 400);
        assertThat(mvc.perform(get("/api/audit")).andReturn().getResponse().getStatus()).isEqualTo(400);
    }

    /** Ревью, п.1: фразы, начинающиеся с «да/давай/ок», не подписывают висящий черновик. */
    @Test
    void ambiguousYesNeverSignsPendingDraft() throws Exception {
        String s = UUID.randomUUID().toString();
        String firstDraftId = chat(s, "повтори последний платёж астре").get("draft").get("id").asText();

        JsonNode partial = chat(s, "Да, только сумму поставь 300");
        assertThat(partial.get("kind").asText()).isEqualTo("CLARIFICATION");
        assertThat(partial.get("reply").asText()).contains("ждёт подтверждения").contains("ничего не отправлено");
        assertThat(partial.get("draft").get("state").asText()).isEqualTo("AWAITING_CONFIRM");

        assertThat(chat(s, "Ок, а почему такая сумма?").get("kind").asText()).isEqualTo("ANSWER");

        JsonNode other = chat(s, "Давай повторим платёж белтехсервису");
        assertThat(other.get("kind").asText()).isEqualTo("DRAFT");
        assertThat(other.get("draft").get("id").asText()).isNotEqualTo(firstDraftId);
        assertThat(other.get("reply").asText()).contains("Белтехсервис");

        JsonNode no = chat(s, "Да нет, не надо");
        assertThat(no.get("reply").asText()).isEqualTo("Операция отменена, в банк ничего не отправлено.");

        assertThat(writes(s)).isEmpty();
        assertThat(audit.forSession(s)).noneMatch(e -> e.type() == AuditType.CONFIRMATION_GRANTED);
    }

    /** Ревью, п.6 и п.11. */
    @Test
    void sessionAndInputValidation() throws Exception {
        call("/api/chat", "{\"sessionId\":\"not-a-uuid\",\"text\":\"да\"}", 400);
        call("/api/chat", mapper.writeValueAsString(
                new AgentController.ChatRequest(UUID.randomUUID().toString(), "а".repeat(1001))), 400);

        // confirm / reject по несуществующей сессии: 404, сессия не создаётся
        String ghost = UUID.randomUUID().toString();
        JsonNode r = call("/api/drafts/d-00000001/confirm", "{\"sessionId\":\"" + ghost + "\",\"hash\":\"" + "a".repeat(64) + "\"}", 404);
        assertThat(r.get("reply").asText()).contains("Сессия не найдена");
        call("/api/drafts/d-00000001/reject", "{\"sessionId\":\"" + ghost + "\"}", 404);
        assertThat(audit.forSession(ghost)).isEmpty();

        // битый запрос от UI — 4xx, а не 200 «внутренняя ошибка»
        int unsupported = mvc.perform(post("/api/chat").contentType(MediaType.TEXT_PLAIN).content("да"))
                .andReturn().getResponse().getStatus();
        assertThat(unsupported).isEqualTo(415);
        assertThat(mvc.perform(get("/api/audit").param("sessionId", "x")).andReturn().getResponse().getStatus())
                .isEqualTo(400);
    }

    /** Повтор с другой суммой: уточнение, без черновика и без единого вызова банка. */
    @Test
    void repeatWithAmountAsksClarificationWithoutBankCalls() throws Exception {
        String s = UUID.randomUUID().toString();
        JsonNode r = chat(s, "повтори последний платёж астре на 300");

        assertThat(r.get("kind").asText()).isEqualTo("CLARIFICATION");
        assertThat(r.get("draft").isNull()).isTrue();
        assertThat(r.get("reply").asText()).contains("300").contains("ничего не отправлено");
        assertThat(r.get("suggestions").get(0).asText()).isEqualTo("Повтори последний платёж астре");
        assertThat(types(s)).doesNotContain(AuditType.API_CALL, AuditType.PLAN_BUILT, AuditType.DRAFT_CREATED);
        AuditEvent asked = audit.forSession(s).stream()
                .filter(e -> e.type() == AuditType.CLARIFICATION_ASKED).findFirst().orElseThrow();
        assertThat(asked.details()).containsEntry("reason", "slot_invalid");
        assertThat(writes(s)).isEmpty();
    }

    /** R2: голое число без «на»/валюты тоже сумма — не теряется молча, а приводит к уточнению. */
    @Test
    void repeatWithBareNumberAsksClarificationWithoutWrites() throws Exception {
        String s = UUID.randomUUID().toString();
        JsonNode r = chat(s, "повтори платёж астре 300");

        assertThat(r.get("kind").asText()).isEqualTo("CLARIFICATION");
        assertThat(r.get("draft").isNull()).isTrue();
        assertThat(r.get("reply").asText()).contains("300");
        assertThat(types(s)).doesNotContain(AuditType.DRAFT_CREATED, AuditType.CONFIRMATION_REQUESTED);
        assertThat(writes(s)).isEmpty();
    }

    /** Ревью R2, п.2: сумма словами — уточнение про сумму, а не черновик со старой суммой. */
    @Test
    void repeatWithAmountInWordsAsksClarificationWithoutWrites() throws Exception {
        String s = UUID.randomUUID().toString();
        JsonNode r = chat(s, "повтори платёж астре на триста");

        assertThat(r.get("kind").asText()).isEqualTo("CLARIFICATION");
        assertThat(r.get("draft").isNull()).isTrue();
        assertThat(r.get("reply").asText()).contains("триста").contains("прежней суммой");
        assertThat(types(s)).doesNotContain(AuditType.DRAFT_CREATED, AuditType.CONFIRMATION_REQUESTED);
        assertThat(writes(s)).isEmpty();
    }

    /** Ревью R2 (второе), п.1: «не на ту же сумму» — уточнение, а не черновик со старой суммой. */
    @Test
    void repeatWithNegatedSameAmountAsksClarificationWithoutWrites() throws Exception {
        String s = UUID.randomUUID().toString();
        JsonNode r = chat(s, "повтори платёж астре, но не на ту же сумму");

        assertThat(r.get("kind").asText()).isEqualTo("CLARIFICATION");
        assertThat(r.get("draft").isNull()).isTrue();
        assertThat(r.get("reply").asText()).contains("прежней суммой");
        assertThat(types(s)).doesNotContain(AuditType.DRAFT_CREATED, AuditType.CONFIRMATION_REQUESTED);
        assertThat(writes(s)).isEmpty();
    }

    /** Ревью R2, п.1: число вне получателя тоже не теряется. */
    @Test
    void repeatWithLeadingNumberAsksClarificationWithoutWrites() throws Exception {
        String s = UUID.randomUUID().toString();
        JsonNode r = chat(s, "300 повтори платёж астре");

        assertThat(r.get("kind").asText()).isEqualTo("CLARIFICATION");
        assertThat(r.get("draft").isNull()).isTrue();
        assertThat(r.get("reply").asText()).contains("300");
        assertThat(types(s)).doesNotContain(AuditType.DRAFT_CREATED);
        assertThat(writes(s)).isEmpty();
    }

    /** Неподдерживаемый слот не трогает висящий черновик: его по-прежнему можно подтвердить. */
    @Test
    void invalidSlotsKeepPendingDraft() throws Exception {
        String s = UUID.randomUUID().toString();
        JsonNode draft = chat(s, "повтори последний платёж астре").get("draft");
        long callsBefore = types(s).stream().filter(t -> t == AuditType.API_CALL).count();

        JsonNode r = chat(s, "повтори последний платёж астре на 300");
        assertThat(r.get("kind").asText()).isEqualTo("CLARIFICATION");
        // R3: ответ несёт висящий черновик, иначе UI уберёт карточку и кнопку подтверждения
        assertThat(r.get("draft").get("id").asText()).isEqualTo(draft.get("id").asText());
        assertThat(r.get("draft").get("hash").asText()).isEqualTo(draft.get("hash").asText());
        assertThat(r.get("draft").get("state").asText()).isEqualTo("AWAITING_CONFIRM");
        assertThat(statuses(r)).contains("WAITING");
        assertThat(r.get("reply").asText()).contains("300").contains("Новый черновик не создан")
                .contains("по-прежнему ждёт подтверждения").contains("ничего не отправлено");
        assertThat(r.get("suggestions").size()).isZero();
        assertThat(types(s)).doesNotContain(AuditType.CONFIRMATION_REJECTED);
        assertThat(types(s).stream().filter(t -> t == AuditType.API_CALL).count()).isEqualTo(callsBefore);

        JsonNode hint = chat(s, "ок");
        assertThat(hint.get("kind").asText()).isEqualTo("CLARIFICATION");
        assertThat(hint.get("reply").asText()).contains("ждёт подтверждения");
        assertThat(hint.get("draft").get("state").asText()).isEqualTo("AWAITING_CONFIRM");
        assertThat(hint.get("draft").get("id").asText()).isEqualTo(draft.get("id").asText());
        assertThat(writes(s)).isEmpty();
        assertThat(types(s)).doesNotContain(AuditType.CONFIRMATION_GRANTED);

        JsonNode done = confirm(s, draft, draft.get("hash").asText(), 200);
        assertThat(done.get("kind").asText()).isEqualTo("RESULT");
        assertThat(done.get("reply").asText()).contains("принят банком");
        assertThat(writes(s)).extracting(AuditEvent::method).containsExactly("POST", "PATCH", "POST");
    }

    /** R3: черновик из ответа на невалидный слот подтверждается кнопкой с его хешем сразу, без промежуточных шагов. */
    @Test
    void confirmDraftCarriedByInvalidSlotsReply() throws Exception {
        String s = UUID.randomUUID().toString();
        chat(s, "повтори последний платёж астре");

        JsonNode carried = chat(s, "повтори платёж астре на 300").get("draft");
        assertThat(carried.get("state").asText()).isEqualTo("AWAITING_CONFIRM");
        assertThat(writes(s)).isEmpty();

        JsonNode done = confirm(s, carried, carried.get("hash").asText(), 200);
        assertThat(done.get("kind").asText()).isEqualTo("RESULT");
        assertThat(done.get("reply").asText()).contains("принят банком");
        assertThat(done.get("draft").get("id").asText()).isEqualTo(carried.get("id").asText());
        assertThat(writes(s)).extracting(AuditEvent::method).containsExactly("POST", "PATCH", "POST");
    }

    @Test
    void malformedHashOrDraftIdIs400() throws Exception {
        String s = UUID.randomUUID().toString();
        JsonNode draft = chat(s, "повтори последний платёж астре").get("draft");
        String id = draft.get("id").asText();
        String hash = draft.get("hash").asText();

        for (String badHash : List.of("abc", hash + "0", hash.substring(1) + "g", " " + hash.substring(1), "")) {
            JsonNode r = call("/api/drafts/" + id + "/confirm",
                    mapper.writeValueAsString(new AgentController.ConfirmRequest(s, badHash)), 400);
            assertThat(r.get("kind").asText()).isEqualTo("ERROR");
        }
        for (String badId : List.of("d-1", "d-nope", "d-ABCDEF12", "x-12345678", "d-123456789")) {
            call("/api/drafts/" + badId + "/confirm",
                    mapper.writeValueAsString(new AgentController.ConfirmRequest(s, hash)), 400);
            call("/api/drafts/" + badId + "/reject",
                    mapper.writeValueAsString(new AgentController.RejectRequest(s)), 400);
        }
        // хеш в верхнем регистре корректен по формату (сравнение без учёта регистра)
        JsonNode upper = confirm(s, draft, hash.toUpperCase(), 200);
        assertThat(upper.get("kind").asText()).isEqualTo("RESULT");
    }

    @Test
    void oversizedBodyIs413() throws Exception {
        String s = UUID.randomUUID().toString();
        byte[] big = mapper.writeValueAsBytes(new AgentController.ChatRequest(s, "а".repeat(20_000)));

        MvcResult r = mvc.perform(post("/api/chat").contentType(MediaType.APPLICATION_JSON).content(big)).andReturn();
        assertThat(r.getResponse().getStatus()).isEqualTo(413);
        JsonNode body = mapper.readTree(r.getResponse().getContentAsByteArray());
        assertThat(body.get("kind").asText()).isEqualTo("ERROR");
        assertThat(body.get("reply").asText()).contains("16 КБ").doesNotContain("Exception");

        // тело без Content-Length (chunked): лимит срабатывает при чтении
        MvcResult chunked = mvc.perform(context -> {
            MockHttpServletRequest req = new MockHttpServletRequest(context, "POST", "/api/chat") {
                @Override
                public int getContentLength() {
                    return -1;
                }

                @Override
                public long getContentLengthLong() {
                    return -1;
                }
            };
            req.setContentType(MediaType.APPLICATION_JSON_VALUE);
            req.setContent(big);
            return req;
        }).andReturn();
        assertThat(chunked.getResponse().getStatus()).isEqualTo(413);
        assertThat(mapper.readTree(chunked.getResponse().getContentAsByteArray()).get("kind").asText())
                .isEqualTo("ERROR");
        assertThat(audit.forSession(s)).isEmpty();
    }

    /** Две параллельные кнопки «Подтвердить»: ровно одна проходит, в банк ровно один комплект записей. */
    @Test
    void parallelDoubleConfirmSignsOnce() throws Exception {
        String s = UUID.randomUUID().toString();
        JsonNode draft = chat(s, "повтори последний платёж астре").get("draft");
        String id = draft.get("id").asText();
        String hash = draft.get("hash").asText();

        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            List<Future<AgentService.Reply>> futures = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    return agentService.confirm(s, id, hash);
                }));
            }
            start.countDown();
            List<Integer> codes = new ArrayList<>();
            for (Future<AgentService.Reply> f : futures) {
                codes.add(f.get(30, TimeUnit.SECONDS).httpStatus());
            }
            assertThat(codes).containsExactlyInAnyOrder(200, 409);
        } finally {
            pool.shutdownNow();
        }
        assertThat(writes(s)).extracting(AuditEvent::method).containsExactly("POST", "PATCH", "POST");
        assertThat(audit.forSession(s).stream().filter(e -> e.type() == AuditType.CONFIRMATION_GRANTED)).hasSize(1);
    }

    /** R3.1: отказ 400 при валидном sessionId несёт висящий черновик; после этого он подтверждается кнопкой. */
    @Test
    void badRequestWithKnownSessionKeepsPendingDraft() throws Exception {
        String s = UUID.randomUUID().toString();
        JsonNode draft = chat(s, "повтори последний платёж астре").get("draft");

        JsonNode tooLong = call("/api/chat", mapper.writeValueAsString(
                new AgentController.ChatRequest(s, "а".repeat(1001))), 400);
        assertThat(tooLong.get("kind").asText()).isEqualTo("ERROR");
        assertThat(tooLong.get("reply").asText()).contains("слишком длинное").contains("по-прежнему ждёт подтверждения");
        assertThat(tooLong.get("draft").get("id").asText()).isEqualTo(draft.get("id").asText());
        assertThat(tooLong.get("draft").get("state").asText()).isEqualTo("AWAITING_CONFIRM");
        assertThat(statuses(tooLong)).contains("WAITING");

        JsonNode badId = call("/api/drafts/d-zz/confirm",
                mapper.writeValueAsString(new AgentController.ConfirmRequest(s, draft.get("hash").asText())), 400);
        assertThat(badId.get("draft").get("id").asText()).isEqualTo(draft.get("id").asText());
        JsonNode badHash = call("/api/drafts/" + draft.get("id").asText() + "/confirm",
                mapper.writeValueAsString(new AgentController.ConfirmRequest(s, "abc")), 400);
        assertThat(badHash.get("draft").get("state").asText()).isEqualTo("AWAITING_CONFIRM");
        JsonNode badReject = call("/api/drafts/d-zz/reject",
                mapper.writeValueAsString(new AgentController.RejectRequest(s)), 400);
        assertThat(badReject.get("draft").get("id").asText()).isEqualTo(draft.get("id").asText());
        assertThat(writes(s)).isEmpty();

        JsonNode done = confirm(s, draft, draft.get("hash").asText(), 200);
        assertThat(done.get("kind").asText()).isEqualTo("RESULT");
        assertThat(done.get("reply").asText()).contains("принят банком");

        // без висящего черновика — прежний простой ответ
        JsonNode plain = call("/api/chat", mapper.writeValueAsString(
                new AgentController.ChatRequest(s, "а".repeat(1001))), 400);
        assertThat(plain.get("draft").isNull()).isTrue();
        assertThat(plain.get("reply").asText()).doesNotContain("по-прежнему");
    }

    /** R3.4: «прежний черновик» назван — получатель и сумма. */
    @Test
    void pendingNoteNamesRecipientAndAmount() throws Exception {
        String s = UUID.randomUUID().toString();
        chat(s, "повтори последний платёж астре");
        JsonNode r = chat(s, "повтори платёж астре на 300");
        assertThat(r.get("reply").asText()).contains("получатель ООО \"АСТРА\"").contains("сумма 5000.00 BYN")
                .contains("по-прежнему ждёт подтверждения");
    }

    /** R3.5: истечение при следующем сообщении сообщается один раз, в начале ответа. */
    @Test
    void expiryIsReportedOnceInNextChatReply() throws Exception {
        String s = UUID.randomUUID().toString();
        chat(s, "повтори последний платёж астре");
        clock.advance(Duration.ofSeconds(121));

        JsonNode r = chat(s, "да");
        assertThat(r.get("reply").asText()).startsWith(by.hack.agent.response.ResponseComposer.EXPIRED_NOTE)
                .contains("Нет черновика");
        assertThat(types(s)).contains(AuditType.CONFIRMATION_EXPIRED);
        assertThat(writes(s)).isEmpty();

        assertThat(chat(s, "да").get("reply").asText()).doesNotContain("истекло");
    }

    /** R3.5: черновик истёк фоновой проверкой — следующий ответ в чате начинается с сообщения об этом. */
    @Test
    void backgroundExpiryIsReportedInNextChatReply() throws Exception {
        String s = UUID.randomUUID().toString();
        chat(s, "повтори последний платёж астре");
        clock.advance(Duration.ofSeconds(121));
        confirmationService.expireOverdue();

        // об истечении говорит первый же ответ — здесь это вопрос «с какого счёта платить?»
        JsonNode q = send(s, "повтори последний платёж белтехсервису");
        assertThat(q.get("reply").asText()).startsWith(by.hack.agent.response.ResponseComposer.EXPIRED_NOTE)
                .contains("С какого счёта платить?");
        JsonNode r = send(s, "первый");
        assertThat(r.get("kind").asText()).isEqualTo("DRAFT");
        assertThat(r.get("reply").asText()).startsWith("Черновик платежа подготовлен").doesNotContain("истекло");
        assertThat(chat(s, "почему?").get("reply").asText()).doesNotContain("прежнего черновика истекло");
    }

    /** R3.5: об истечении уже сказал ответ кнопки (409) — в чате не повторяем. */
    @Test
    void expiryReportedByButtonIsNotRepeatedInChat() throws Exception {
        String s = UUID.randomUUID().toString();
        JsonNode draft = chat(s, "повтори последний платёж астре").get("draft");
        clock.advance(Duration.ofSeconds(121));

        JsonNode r = confirm(s, draft, draft.get("hash").asText(), 409);
        assertThat(r.get("reply").asText()).contains("истекло");
        assertThat(chat(s, "да").get("reply").asText()).doesNotContain("истекло");
        assertThat(writes(s)).isEmpty();
    }

    @Autowired
    by.hack.agent.draft.ConfirmationService confirmationService;
}
