package by.hack.agent.draft;

/** Состояние черновика (контракт B, draft.state). Запись в банк возможна только при CONFIRMED. */
public enum DraftState {
    AWAITING_CONFIRM, CONFIRMED, REJECTED, EXPIRED
}
