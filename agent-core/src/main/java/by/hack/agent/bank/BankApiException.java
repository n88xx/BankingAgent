package by.hack.agent.bank;

/**
 * Ошибка API банка (CLAUDE.md 6.3): HTTP-код + человекочитаемое сообщение из ApiErrorDto.message.
 * Бросают и FakeBankClient, и HttpBankClient, поэтому код агента обрабатывает ошибки одинаково в обоих режимах.
 */
public class BankApiException extends RuntimeException {

    private final int status;

    public BankApiException(int status, String message) {
        super(message);
        this.status = status;
    }

    public int status() {
        return status;
    }
}
