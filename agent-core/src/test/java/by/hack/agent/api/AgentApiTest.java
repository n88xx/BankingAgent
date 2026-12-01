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
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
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

    private JsonNode call(String url, String body, int expectedStatus) throws Exception {
        MvcResult r = mvc.perform(post(url).contentType(MediaType.APPLICATION_JSON).content(body)).andReturn();
        assertThat(r.getResponse().getStatus()).as(url).isEqualTo(expectedStatus);
        return mapper.readTree(r.getResponse().getContentAsByteArray());
    }

    private JsonNode chat(String session, String text) throws Exception {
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
        call("/api/drafts/d-nope/confirm", "{\"sessionId\":\"" + s + "\",\"hash\":\"abc\"}", 404);
        call("/api/drafts/d-nope/confirm", "{\"sessionId\":\"" + s + "\"}", 400);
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
        JsonNode r = call("/api/drafts/d-1/confirm", "{\"sessionId\":\"" + ghost + "\",\"hash\":\"abc\"}", 404);
        assertThat(r.get("reply").asText()).contains("Сессия не найдена");
        call("/api/drafts/d-1/reject", "{\"sessionId\":\"" + ghost + "\"}", 404);
        assertThat(audit.forSession(ghost)).isEmpty();

        // битый запрос от UI — 4xx, а не 200 «внутренняя ошибка»
        int unsupported = mvc.perform(post("/api/chat").contentType(MediaType.TEXT_PLAIN).content("да"))
                .andReturn().getResponse().getStatus();
        assertThat(unsupported).isEqualTo(415);
        assertThat(mvc.perform(get("/api/audit").param("sessionId", "x")).andReturn().getResponse().getStatus())
                .isEqualTo(400);
    }
}
