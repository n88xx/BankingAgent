package by.hack.mockbank.api;

/** Доступ тестов к package-private проверке IBAN. */
public final class BankControllerAccess {
    private BankControllerAccess() {
    }

    public static boolean ibanValid(String iban) {
        return BankController.ibanValid(iban);
    }
}
