package by.hack.agent.draft;

/**
 * Подтверждение / отмена невозможны. httpStatus: 404 — нет такого черновика в сессии;
 * 409 — хеш не совпал или черновик уже не в AWAITING_CONFIRM (контракт B). message — текст для пользователя.
 */
public class ConfirmationException extends RuntimeException {

    private final int httpStatus;

    public ConfirmationException(int httpStatus, String message) {
        super(message);
        this.httpStatus = httpStatus;
    }

    public int httpStatus() {
        return httpStatus;
    }
}
