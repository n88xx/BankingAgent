package by.hack.mockbank.error;

/** Ошибка API банка: HTTP-код + текст для поля message (формат CLAUDE.md 6.3). */
public class BankException extends RuntimeException {

    private final int status;

    public BankException(int status, String message) {
        super(message);
        this.status = status;
    }

    public int status() {
        return status;
    }

    public static BankException badRequest(String message) {
        return new BankException(400, message);
    }

    public static BankException notFound(String message) {
        return new BankException(404, message);
    }

    public static BankException conflict(String message) {
        return new BankException(409, message);
    }
}
