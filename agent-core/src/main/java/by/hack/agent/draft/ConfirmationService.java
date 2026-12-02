package by.hack.agent.draft;

import by.hack.agent.audit.AuditContext;
import by.hack.agent.audit.AuditLogger;
import by.hack.agent.audit.AuditType;
import by.hack.agent.bank.dto.DocumentDto;
import by.hack.agent.execution.ExecutionContext;
import by.hack.agent.execution.ExecutionOutcome;
import by.hack.agent.execution.Executor;
import by.hack.agent.session.Session;
import by.hack.agent.session.SessionStore;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Подтверждение черновика (красная линия 2, первая проверка). Только здесь черновик переходит в CONFIRMED
 * и только здесь план продолжается к изменяющим шагам. Каждое решение — событие в журнале с хешем.
 *
 * Вызывающий держит session.lock() и открытый AuditContext.
 */
@Service
public class ConfirmationService {

    private final Executor executor;
    private final AuditLogger audit;
    private final SessionStore sessions;
    private final DocNumberAllocator docNumbers;
    private final Clock clock;
    private final Duration timeout;

    public ConfirmationService(Executor executor, AuditLogger audit, SessionStore sessions,
                               DocNumberAllocator docNumbers, Clock clock,
                               @Value("${confirmation.timeout-seconds:120}") long timeoutSeconds) {
        this.executor = executor;
        this.audit = audit;
        this.sessions = sessions;
        this.docNumbers = docNumbers;
        this.clock = clock;
        this.timeout = Duration.ofSeconds(timeoutSeconds);
    }

    public long timeoutSeconds() {
        return timeout.toSeconds();
    }

    /** План остановился на ожидании: ставим срок и пишем CONFIRMATION_REQUESTED. */
    public void requestConfirmation(ExecutionContext ctx) {
        PaymentDraft draft = ctx.draft();
        draft.setExpiresAt(clock.instant().plus(timeout));
        audit.event(AuditType.CONFIRMATION_REQUESTED, draft,
                Map.of("expiresAt", draft.expiresAt().toString(), "timeoutSeconds", timeout.toSeconds()));
    }

    /**
     * Подтвердить и выполнить изменяющие шаги. 404 — черновика с таким id нет; 409 — истёк, уже подтверждён /
     * отменён или хеш не совпал (реквизиты, которые видел пользователь, не те, что в черновике).
     */
    public ExecutionContext confirm(Session session, String draftId, String hash, String channel) {
        PaymentDraft draft = requireDraft(session, draftId);
        requireAwaiting(session, draft);
        if (hash == null || !hash.equalsIgnoreCase(draft.hash())) {
            audit.event(AuditType.VALIDATION_FAILED, draft,
                    Map.of("reason", "hash_mismatch", "receivedHash", String.valueOf(hash)));
            throw new ConfirmationException(409,
                    "Реквизиты черновика не совпадают с теми, что вы подтверждаете. Проверьте черновик ещё раз.");
        }
        // сначала след в журнале (fail closed), потом CONFIRMED: без записи о согласии в банк не идём
        audit.eventStrict(AuditType.CONFIRMATION_GRANTED, draft, Map.of("channel", channel));
        draft.confirm();

        ExecutionContext ctx = session.context();
        ExecutionOutcome outcome = executor.resume(ctx);
        if (outcome == ExecutionOutcome.COMPLETED && ctx.signedDocument() != null) {
            DocumentDto signed = ctx.signedDocument();
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("documentId", signed.id());
            details.put("status", signed.status() == null ? null : signed.status().name());
            audit.event(AuditType.DOCUMENT_SIGNED, draft, details);
        }
        return ctx;
    }

    /** Отмена: черновик REJECTED, изменяющие шаги SKIPPED, банк не вызывается. */
    public ExecutionContext reject(Session session, String draftId, String reason) {
        PaymentDraft draft = requireDraft(session, draftId);
        requireAwaiting(session, draft);
        draft.reject();
        executor.cancel(session.context(), "Отменено: " + reason);
        audit.event(AuditType.CONFIRMATION_REJECTED, draft, Map.of("reason", reason));
        releaseNumber(session.context());
        return session.context();
    }

    /**
     * Черновик не прошёл проверку, подтверждение не запрашивалось: закрываем его (REJECTED, actor=agent),
     * чтобы UI не показал активные кнопки, и возвращаем номер документа — он так и не ушёл в банк.
     */
    public void closeUnconfirmable(ExecutionContext ctx) {
        closeUnconfirmable(ctx, "черновик не прошёл проверку, подтверждение не запрашивалось");
    }

    /**
     * Закрыть черновик агентом со своей причиной (например, внутренняя ошибка после построения черновика).
     * Если план стоит на ожидании подтверждения — отменяем и его, чтобы трасса не говорила «ждёт подтверждения».
     */
    public void closeUnconfirmable(ExecutionContext ctx, String reason) {
        PaymentDraft draft = ctx.draft();
        draft.reject();
        if (ctx.outcome() == ExecutionOutcome.WAITING_CONFIRMATION) {
            executor.cancel(ctx, "Отменено: " + reason);
        }
        audit.event(AuditType.CONFIRMATION_REJECTED, draft, Map.of("actor", "agent", "reason", reason));
        releaseNumber(ctx);
    }

    private void releaseNumber(ExecutionContext ctx) {
        if (ctx != null && ctx.draft() != null) {
            docNumbers.release(ctx.clientId(), ctx.draft().value(by.hack.agent.bank.PaydocAttr.DOC_NUMBER));
        }
    }

    /** Если срок подтверждения вышел — EXPIRED + событие в журнале. true, если черновик истёк сейчас. */
    public boolean expireIfDue(Session session) {
        PaymentDraft draft = session.activeDraft();
        if (draft == null || !draft.isExpired(clock.instant())) {
            return false;
        }
        draft.expire();
        session.markExpiryUnreported();
        executor.cancel(session.context(), "Истекло время подтверждения");
        audit.event(AuditType.CONFIRMATION_EXPIRED, draft,
                Map.of("expiresAt", String.valueOf(draft.expiresAt())));
        releaseNumber(session.context());
        return true;
    }

    /** Фоновая проверка: черновик истекает и попадает в журнал, даже если пользователь больше ничего не пишет. */
    @Scheduled(fixedDelayString = "${confirmation.expiry-check-ms:5000}")
    public void expireOverdue() {
        for (Session session : sessions.all()) {
            synchronized (session.lock()) {
                try (var scope = AuditContext.open(session.id(), UUID.randomUUID().toString())) {
                    expireIfDue(session);
                }
            }
        }
    }

    private static PaymentDraft requireDraft(Session session, String draftId) {
        PaymentDraft draft = session.draft();
        if (draft == null || !draft.id().equals(draftId)) {
            throw new ConfirmationException(404, "Черновик " + draftId + " не найден в этой сессии.");
        }
        return draft;
    }

    private void requireAwaiting(Session session, PaymentDraft draft) {
        if (expireIfDue(session)) {
            throw new ConfirmationException(409, "Время на подтверждение истекло, черновик аннулирован. "
                    + "В банк ничего не отправлено. Повторите запрос, чтобы подготовить новый черновик.");
        }
        switch (draft.state()) {
            case AWAITING_CONFIRM -> {
                if (session.activeDraft() != draft) {
                    throw new ConfirmationException(409, "Этот черновик нельзя подтвердить: он неполный или устарел.");
                }
            }
            case CONFIRMED -> throw new ConfirmationException(409, "Этот черновик уже подтверждён.");
            case REJECTED -> throw new ConfirmationException(409, "Этот черновик уже отменён. В банк ничего не отправлено.");
            case EXPIRED -> throw new ConfirmationException(409, "Время на подтверждение истекло, черновик аннулирован. "
                    + "В банк ничего не отправлено. Повторите запрос, чтобы подготовить новый черновик.");
        }
    }
}
