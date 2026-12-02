package by.hack.agent.draft;

import by.hack.agent.bank.dto.AttributeDto;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * Черновик платёжного документа в агенте. В банк не отправляется до CONFIRMED (красная линия 2).
 *
 * Значения полей неизменяемы: хеш (контракт D) считается один раз при создании. Любое изменение
 * реквизитов = новый черновик = новый хеш = новое подтверждение. Меняться может только error у поля
 * (предвалидация), он в хеш не входит.
 * Переходы состояния только из AWAITING_CONFIRM; повторное подтверждение / отмена — IllegalStateException.
 */
public class PaymentDraft {

    private final String id;
    private final List<DraftField> fields;
    private final String hash;
    /** customerCreatorId исходного документа: нужен телу POST create и sign (может быть null). */
    private final Long customerCreatorId;
    private final List<String> blockingErrors = new ArrayList<>();
    private DraftState state = DraftState.AWAITING_CONFIRM;
    private Instant expiresAt;

    public PaymentDraft(String id, List<DraftField> fields) {
        this(id, fields, null);
    }

    public PaymentDraft(String id, List<DraftField> fields, Long customerCreatorId) {
        this.id = id;
        this.fields = new ArrayList<>(fields);
        this.hash = DraftHasher.hash(fields);
        this.customerCreatorId = customerCreatorId;
    }

    public String id() {
        return id;
    }

    public String hash() {
        return hash;
    }

    public Long customerCreatorId() {
        return customerCreatorId;
    }

    public synchronized DraftState state() {
        return state;
    }

    public synchronized Instant expiresAt() {
        return expiresAt;
    }

    public synchronized List<DraftField> fields() {
        return List.copyOf(fields);
    }

    public synchronized DraftField field(String key) {
        return fields.stream().filter(f -> f.key().equals(key)).findFirst().orElse(null);
    }

    public String value(String key) {
        DraftField f = field(key);
        return f == null ? null : f.value();
    }

    /** Реквизиты для PATCH: ровно то, что подтвердил пользователь (поля с непустым значением). */
    public List<AttributeDto> toAttributes() {
        return fields().stream()
                .filter(f -> f.value() != null)
                .map(f -> new AttributeDto(f.key(), f.value()))
                .toList();
    }

    /** Отметить ошибку предвалидации у поля (значение и хеш не меняются). */
    public synchronized void markError(String key, String error) {
        for (int i = 0; i < fields.size(); i++) {
            if (fields.get(i).key().equals(key)) {
                fields.set(i, fields.get(i).withError(error));
            }
        }
    }

    /** Блокирующая ошибка предвалидации: такой черновик подтвердить нельзя. */
    public synchronized void markBlockingError(String key, String error) {
        markError(key, error);
        blockingErrors.add(field(key) == null ? error : field(key).label() + ": " + error);
    }

    public synchronized List<String> blockingErrors() {
        return List.copyOf(blockingErrors);
    }

    public boolean hasMissing() {
        return fields().stream().anyMatch(f -> f.source() == FieldSource.MISSING);
    }

    public synchronized void setExpiresAt(Instant expiresAt) {
        this.expiresAt = expiresAt;
    }

    public synchronized boolean isExpired(Instant now) {
        return state == DraftState.AWAITING_CONFIRM && expiresAt != null && !now.isBefore(expiresAt);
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

    @Override
    public String toString() {
        return "PaymentDraft[" + id + ", " + state + ", hash=" + hash + "]";
    }
}
