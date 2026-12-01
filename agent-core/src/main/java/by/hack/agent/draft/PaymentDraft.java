package by.hack.agent.draft;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Черновик платёжного документа в агенте (в банк не отправляется до CONFIRMED, красная линия 2).
 * Переходы состояния только из AWAITING_CONFIRM; повторное подтверждение / отмена — IllegalStateException.
 * Хеш (контракт D) и срок действия добавляются в J1.4.
 */
public class PaymentDraft {

    private final String id;
    private final List<DraftField> fields;
    private DraftState state = DraftState.AWAITING_CONFIRM;

    public PaymentDraft(String id, List<DraftField> fields) {
        this.id = id;
        this.fields = new ArrayList<>(fields);
    }

    public String id() {
        return id;
    }

    public synchronized DraftState state() {
        return state;
    }

    public List<DraftField> fields() {
        return Collections.unmodifiableList(fields);
    }

    public DraftField field(String key) {
        return fields.stream().filter(f -> f.key().equals(key)).findFirst().orElse(null);
    }

    public String value(String key) {
        DraftField f = field(key);
        return f == null ? null : f.value();
    }

    /** Отметить ошибку предвалидации у поля (значение не меняется, хеш тоже). */
    public void markError(String key, String error) {
        for (int i = 0; i < fields.size(); i++) {
            if (fields.get(i).key().equals(key)) {
                fields.set(i, fields.get(i).withError(error));
            }
        }
    }

    public boolean hasMissing() {
        return fields.stream().anyMatch(f -> f.source() == FieldSource.MISSING);
    }

    public synchronized void confirm() {
        transition(DraftState.CONFIRMED);
    }

    public synchronized void reject() {
        transition(DraftState.REJECTED);
    }

    public synchronized void expire() {
        transition(DraftState.EXPIRED);
    }

    private void transition(DraftState target) {
        if (state != DraftState.AWAITING_CONFIRM) {
            throw new IllegalStateException("Черновик " + id + " уже в состоянии " + state);
        }
        state = target;
    }
}
