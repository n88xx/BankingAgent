package by.hack.agent.draft;

import by.hack.agent.audit.AuditContext;
import by.hack.agent.audit.AuditEvent;
import by.hack.agent.audit.AuditLogger;
import by.hack.agent.audit.AuditType;
import by.hack.agent.audit.AuditUnavailableException;
import by.hack.agent.bank.PaydocAttr;
import by.hack.agent.execution.ExecutionContext;
import by.hack.agent.execution.ExecutionOutcome;
import by.hack.agent.execution.Executor;
import by.hack.agent.execution.Plan;
import by.hack.agent.execution.Step;
import by.hack.agent.execution.StepResult;
import by.hack.agent.nlu.Intent;
import by.hack.agent.nlu.ParsedRequest;
import by.hack.agent.session.Session;
import by.hack.agent.session.SessionStore;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** ConfirmationService без Spring: Executor + план с шагом ожидания и «изменяющим» шагом, который считает вызовы. */
class ConfirmationServiceTest {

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

    private static final String SESSION = "s-confirm";
    private static final long CLIENT = 1L;

    @TempDir
    Path tmp;

    private final ObjectMapper mapper = Jackson2ObjectMapperBuilder.json().build();
    private final MutableClock clock = new MutableClock();
    private final Executor executor = new Executor();
    private final SessionStore sessions = new SessionStore(clock, 30);
    private final DocNumberAllocator docNumbers = new DocNumberAllocator();
    private final List<String> writes = new CopyOnWriteArrayList<>();

    private ConfirmationService service(AuditLogger audit) {
        return new ConfirmationService(executor, audit, sessions, docNumbers, clock, 120);
    }

    private AuditLogger workingAudit() {
        return new AuditLogger(mapper, tmp.resolve("logs/audit.jsonl"), clock);
    }

    private AuditLogger brokenAudit() throws Exception {
        Path dir = tmp.resolve("audit-is-a-directory");
        Files.createDirectories(dir);
        return new AuditLogger(mapper, dir, clock);
    }

    /** Сессия с планом, остановленным на ожидании подтверждения; номер документа выдан аллокатором. */
    private Session waitingSession(ConfirmationService service) {
        Session session = sessions.getOrCreate(SESSION);
        String number = docNumbers.next(CLIENT, List.of());
        Plan plan = new Plan(Intent.REPEAT_PAYMENT, List.of(
                new Step("draft", c -> {
                    c.setDraft(new PaymentDraft("d-0000000a", List.of(
                            new DraftField(PaydocAttr.DOC_NUMBER, "Номер документа", number, FieldSource.AGENT, null),
                            new DraftField(PaydocAttr.AMOUNT, "Сумма", "5000.00", FieldSource.API, null))));
                    return StepResult.ok();
                }),
                new Step("wait", c -> StepResult.waitConfirm()),
                new Step("write", c -> {
                    writes.add("write");
                    return StepResult.ok();
                })));
        ExecutionContext ctx = new ExecutionContext(CLIENT, ParsedRequest.of(Intent.REPEAT_PAYMENT), LocalDate.of(2026, 12, 1));
        session.setContext(ctx);
        assertThat(executor.run(plan, ctx)).isEqualTo(ExecutionOutcome.WAITING_CONFIRMATION);
        try (var scope = AuditContext.open(SESSION, "t-0")) {
            service.requestConfirmation(ctx);
        }
        return session;
    }

    private static List<AuditType> types(AuditLogger audit) {
        return audit.forSession(SESSION).stream().map(AuditEvent::type).toList();
    }

    @Test
    void confirmWithUnavailableAuditDoesNothing() throws Exception {
        AuditLogger audit = brokenAudit();
        ConfirmationService service = service(audit);
        Session session = waitingSession(service);
        PaymentDraft draft = session.draft();

        try (var scope = AuditContext.open(SESSION, "t-1")) {
            assertThatThrownBy(() -> service.confirm(session, draft.id(), draft.hash(), "button"))
                    .isInstanceOf(AuditUnavailableException.class);
        }
        assertThat(draft.state()).isEqualTo(DraftState.AWAITING_CONFIRM);
        assertThat(session.activeDraft()).isSameAs(draft);
        assertThat(writes).isEmpty();
        assertThat(types(audit)).doesNotContain(AuditType.CONFIRMATION_GRANTED);
    }

    @Test
    void confirmWithWorkingAuditRunsWriteStepOnce() {
        AuditLogger audit = workingAudit();
        ConfirmationService service = service(audit);
        Session session = waitingSession(service);
        PaymentDraft draft = session.draft();

        try (var scope = AuditContext.open(SESSION, "t-1")) {
            ExecutionContext ctx = service.confirm(session, draft.id(), draft.hash(), "button");
            assertThat(ctx.outcome()).isEqualTo(ExecutionOutcome.COMPLETED);
            assertThatThrownBy(() -> service.confirm(session, draft.id(), draft.hash(), "button"))
                    .isInstanceOf(ConfirmationException.class);
        }
        assertThat(draft.state()).isEqualTo(DraftState.CONFIRMED);
        assertThat(writes).containsExactly("write");
        assertThat(types(audit)).containsSubsequence(AuditType.CONFIRMATION_REQUESTED, AuditType.CONFIRMATION_GRANTED);
    }

    @Test
    void expireOverdueExpiresDraftWithoutWrites() {
        AuditLogger audit = workingAudit();
        ConfirmationService service = service(audit);
        Session session = waitingSession(service);
        PaymentDraft draft = session.draft();
        String number = draft.value(PaydocAttr.DOC_NUMBER);

        clock.advance(Duration.ofSeconds(119));
        service.expireOverdue();
        assertThat(draft.state()).isEqualTo(DraftState.AWAITING_CONFIRM);

        clock.advance(Duration.ofSeconds(2));
        service.expireOverdue();
        assertThat(draft.state()).isEqualTo(DraftState.EXPIRED);
        assertThat(session.context().outcome()).isEqualTo(ExecutionOutcome.CANCELLED);
        assertThat(session.activeDraft()).isNull();
        assertThat(types(audit)).contains(AuditType.CONFIRMATION_EXPIRED);
        assertThat(writes).isEmpty();
        assertThat(docNumbers.next(CLIENT, List.of())).isEqualTo(number);

        // подтвердить истёкший черновик нельзя
        try (var scope = AuditContext.open(SESSION, "t-2")) {
            assertThatThrownBy(() -> service.confirm(session, draft.id(), draft.hash(), "button"))
                    .isInstanceOf(ConfirmationException.class)
                    .extracting(e -> ((ConfirmationException) e).httpStatus()).isEqualTo(409);
        }
        assertThat(writes).isEmpty();
    }

    @Test
    void rejectReleasesDocNumber() {
        AuditLogger audit = workingAudit();
        ConfirmationService service = service(audit);
        Session session = waitingSession(service);
        PaymentDraft draft = session.draft();
        String number = draft.value(PaydocAttr.DOC_NUMBER);

        try (var scope = AuditContext.open(SESSION, "t-1")) {
            service.reject(session, draft.id(), "пользователь отменил");
        }
        assertThat(draft.state()).isEqualTo(DraftState.REJECTED);
        assertThat(session.context().outcome()).isEqualTo(ExecutionOutcome.CANCELLED);
        assertThat(types(audit)).contains(AuditType.CONFIRMATION_REJECTED);
        assertThat(writes).isEmpty();
        assertThat(docNumbers.next(CLIENT, List.of())).isEqualTo(number);
    }
}
