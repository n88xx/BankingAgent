package by.hack.agent.bank;

import by.hack.agent.draft.DraftState;
import by.hack.agent.draft.PaymentDraft;

/** Красная линия 2: изменяющий вызов банка возможен только для черновика в состоянии CONFIRMED. */
public final class WriteGuard {

    private WriteGuard() {
    }

    public static void requireConfirmed(PaymentDraft draft) {
        if (draft == null || draft.state() != DraftState.CONFIRMED) {
            throw new IllegalStateException("Изменяющий вызов банка без подтверждённого черновика запрещён ("
                    + (draft == null ? "черновика нет" : draft.id() + " в состоянии " + draft.state()) + ")");
        }
    }
}
