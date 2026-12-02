package by.hack.agent.session;

import by.hack.agent.draft.DraftState;
import by.hack.agent.draft.PaymentDraft;
import by.hack.agent.execution.ExecutionContext;
import by.hack.agent.execution.ExecutionOutcome;
import by.hack.agent.trace.Trace;

import java.time.Instant;

/**
 * Сессия диалога. Хранит контекст последнего выполненного плана: из него берутся активный черновик
 * (для подтверждения) и последняя трасса (для «почему?»).
 * Все обращения — под {@link #lock()}: сообщения одной сессии обрабатываются строго по очереди.
 */
public class Session {

    private final String id;
    private final Object lock = new Object();
    private ExecutionContext context;
    private ExecutionContext explainContext;
    private PendingClarification pendingClarification;
    private Long lastDocumentId;
    private volatile Instant lastActivity;
    /** Черновик истёк (в т.ч. фоновой проверкой), а пользователю об этом ещё не сказали. */
    private boolean expiryUnreported;

    /**
     * created — момент создания: lastActivity задан сразу, иначе evictIdle между computeIfAbsent и touch
     * удалил бы только что созданную сессию (lastActivity = EPOCH).
     */
    public Session(String id, Instant created) {
        this.id = id;
        this.lastActivity = created;
    }

    void touch(Instant now) {
        lastActivity = now;
    }

    public Instant lastActivity() {
        return lastActivity;
    }

    public String id() {
        return id;
    }

    /** Отметить, что черновик истёк и об этом надо сказать в следующем ответе. */
    public void markExpiryUnreported() {
        expiryUnreported = true;
    }

    /** true, если истечение ещё не сообщено; флаг сбрасывается — сообщаем один раз. */
    public boolean takeExpiryUnreported() {
        boolean was = expiryUnreported;
        expiryUnreported = false;
        return was;
    }

    public Object lock() {
        return lock;
    }

    public ExecutionContext context() {
        return context;
    }

    /** Новый план: его контекст — и источник черновика, и то, что объясняет «почему?». */
    public void setContext(ExecutionContext context) {
        this.context = context;
        this.explainContext = context;
    }

    /**
     * Контекст для «почему?»: последний ответ пользователю. Отличается от context(), когда агент ответил без плана
     * (уточнение до вызовов банка), а висящий черновик в context() трогать нельзя.
     */
    public ExecutionContext explainContext() {
        return explainContext != null ? explainContext : context;
    }

    public void setExplainContext(ExecutionContext explainContext) {
        this.explainContext = explainContext;
    }

    /** id последнего документа, созданного в банке в этой сессии (для «что с моим платежом?»), или null. */
    public Long lastDocumentId() {
        return lastDocumentId;
    }

    public void setLastDocumentId(Long lastDocumentId) {
        this.lastDocumentId = lastDocumentId;
    }

    public PendingClarification pendingClarification() {
        return pendingClarification;
    }

    public void setPendingClarification(PendingClarification pendingClarification) {
        this.pendingClarification = pendingClarification;
    }

    /** Черновик последнего плана (в любом состоянии) или null. */
    public PaymentDraft draft() {
        return context == null ? null : context.draft();
    }

    /** Черновик, ожидающий подтверждения (и план стоит на шаге ожидания), или null. */
    public PaymentDraft activeDraft() {
        PaymentDraft d = draft();
        return d != null && d.state() == DraftState.AWAITING_CONFIRM
                && context.outcome() == ExecutionOutcome.WAITING_CONFIRMATION ? d : null;
    }

    public Trace lastTrace() {
        return context == null ? null : context.trace();
    }
}
