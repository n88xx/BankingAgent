package by.hack.agent.nlu;

import com.fasterxml.jackson.annotation.JsonCreator;

import java.util.Locale;

/** Интенты контракта E (CLAUDE.md 9.1). Неизвестное значение от LLM → UNKNOWN, а не исключение. */
public enum Intent {
    REPEAT_PAYMENT, CREATE_PAYMENT, FIND_PAYMENT, FORECAST, BALANCE, STATUS_CHECK, EXPLAIN, CONFIRM, REJECT, UNKNOWN;

    @JsonCreator
    public static Intent from(String value) {
        if (value == null) {
            return UNKNOWN;
        }
        try {
            return valueOf(value.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return UNKNOWN;
        }
    }
}
