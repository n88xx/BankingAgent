package by.hack.agent.draft;

/** Поле черновика (контракт B, draft.fields[]). key — enumName реквизита, error — ошибка предвалидации или null. */
public record DraftField(String key, String label, String value, FieldSource source, String error) {

    public DraftField withError(String error) {
        return new DraftField(key, label, value, source, error);
    }
}
