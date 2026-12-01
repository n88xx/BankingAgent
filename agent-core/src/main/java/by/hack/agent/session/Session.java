package by.hack.agent.session;

import by.hack.agent.draft.DraftState;
import by.hack.agent.draft.PaymentDraft;
import by.hack.agent.execution.ExecutionContext;
import by.hack.agent.execution.ExecutionOutcome;
import by.hack.agent.trace.Trace;

/**
 * Сессия диалога. Хранит контекст последнего выполненного плана: из него берутся активный черновик
 * (для подтверждения) и последняя трасса (для «почему?»).
 * Все обращения — под {@link #lock()}: сообщения одной сессии обрабатываются строго по очереди.
 */
public class Session {

    private final String id;
    private final Object lock = new Object();
    private ExecutionContext context;

    public Session(String id) {
        this.id = id;
    }

    public String id() {
        return id;
    }

    public Object lock() {
        return lock;
    }

    public ExecutionContext context() {
        return context;
    }

    public void setContext(ExecutionContext context) {
        this.context = context;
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
