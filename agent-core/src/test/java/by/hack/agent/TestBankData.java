package by.hack.agent;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Минимальный data/ для тестов (реальные данные от ML появятся позже): клиент 2000000020, контрагенты
 * АСТРА и Белтехсервис, три исполненных платежа (два АСТРА, последний 10.11.2026 на 5000.00).
 */
public final class TestBankData {

    public static final long CLIENT = 2000000020L;
    public static final String PAYER = "BY58NBRB36000000000000000000";
    /** Валидные IBAN (mod 97), совпадают со справочником контрагентов. */
    public static final String ASTRA_ACCOUNT = "BY45BPSB30120000000000000000";
    public static final String BELTECH_ACCOUNT = "BY18BPSB30120000000000000001";
    /**
     * Невалидный IBAN (mod 97) из реальных данных — счёт УП БЕЛТЕХСЕРВИС (PLAN.md §6). В тестах у контрагента
     * «ЧУП Гамматех», без истории платежей: на нём сценарий 9 «новый платёж получателю с опечаткой в IBAN».
     */
    public static final String BROKEN_IBAN = "BY86AKBB30120000012340000000";

    private TestBankData() {
    }

    public static Path createTempDir(String balance) {
        try {
            Path dir = Files.createTempDirectory("agent-data");
            write(dir, balance);
            return dir;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public static void write(Path dir, String balance) {
        file(dir, "clients.json", """
                [ { "id": 2000000020, "name": "ИП Тестов Т.Т.", "unp": "190000001", "accounts": ["%s"] } ]
                """.formatted(PAYER));
        file(dir, "balances.json", """
                [ { "accountNumber": "%s", "clientId": 2000000020,
                    "currency": { "code": "933", "alphaCode": "BYN" }, "balance": "%s" } ]
                """.formatted(PAYER, balance));
        file(dir, "statuses.json", """
                [ { "id": 17001, "name": "Черновик" }, { "id": 17010, "name": "Готов к подписанию" },
                  { "id": 17020, "name": "Принят банком" }, { "id": 17041, "name": "Исполнен" } ]
                """);
        file(dir, "counterparties/2000000020.json", """
                [ { "counterparty_id": "cp-1", "name": "ООО \\"АСТРА\\"", "unp": "191111111",
                    "account": "BY45BPSB30120000000000000000", "bank": "ОАО \\"БПС-Сбербанк\\"", "bic": "BPSBBY2X" },
                  { "counterparty_id": "cp-2", "name": "УП Белтехсервис", "unp": "192222222",
                    "account": "BY18BPSB30120000000000000001", "bank": "ОАО \\"БПС-Сбербанк\\"", "bic": "BPSBBY2X" },
                  { "counterparty_id": "cp-3", "name": "ЧУП Гамматех", "unp": "193333333",
                    "account": "%s", "bank": "ОАО \\"АСБ Беларусбанк\\"", "bic": "AKBBBY2X" } ]
                """.formatted(BROKEN_IBAN));
        file(dir, "documents/2000000020.json", "[" + String.join(",",
                doc(20095190, "105", "01.10.2026", "3000.00", "ООО \\\"АСТРА\\\"", "191111111", ASTRA_ACCOUNT),
                doc(20095191, "112", "10.11.2026", "5000.00", "ООО \\\"АСТРА\\\"", "191111111", ASTRA_ACCOUNT),
                doc(20095192, "118", "20.11.2026", "700.00", "УП Белтехсервис", "192222222", BELTECH_ACCOUNT))
                + "]");
    }

    public static String doc(long id, String number, String date, String amount, String contragent, String unp,
                             String account) {
        return doc(id, number, date, amount, contragent, unp, account, 17041, "Исполнен");
    }

    public static String doc(long id, String number, String date, String amount, String contragent, String unp,
                             String account, int statusId, String statusName) {
        return """
                { "id": %d, "docType": "PAYDOCBY", "isFavorite": false, "customerCreatorId": 30700047,
                  "status": { "id": %d, "name": "%s" },
                  "attributes": [
                    { "enumName": "COMMON_COLUMNS_DOC_NUMBER", "value": "%s" },
                    { "enumName": "COMMON_COLUMNS_DOC_DATE", "value": "%s" },
                    { "enumName": "COMMON_COLUMNS_AMOUNT", "value": "%s" },
                    { "enumName": "COMMON_COLUMNS_CUSTOMER_ACCOUNT", "value": "%s" },
                    { "enumName": "COMMON_COLUMNS_CUSTOMER_UNP", "value": "190000001" },
                    { "enumName": "COMMON_COLUMNS_CONTRAGENT", "value": "%s" },
                    { "enumName": "COMMON_COLUMNS_CONTRAGENT_IDENTIFICATION_NUMBER", "value": "%s" },
                    { "enumName": "COMMON_COLUMNS_CONTRAGENT_ACCOUNT", "value": "%s" },
                    { "enumName": "COMMON_COLUMNS_CONTRAGENT_BANK_BIC", "value": "BPSBBY2X" },
                    { "enumName": "CONTRAGENT_BANK_NAME", "value": "ОАО \\"БПС-Сбербанк\\"" },
                    { "enumName": "PAYMENT_PURPOSE", "value": "Оплата по договору" },
                    { "enumName": "COMMON_COLUMNS_DOC_REFERENCE", "value": "REF-%d" },
                    { "enumName": "COMMON_COLUMNS_DATE_EXECUTION", "value": "%s 12:00:00" } ] }
                """.formatted(id, statusId, statusName, number, date, amount, PAYER, contragent, unp, account, id, date);
    }

    /**
     * Документ doc(...) с заменённым (или добавленным) атрибутом. value подставляется в JSON как есть:
     * кавычки внутри нужно экранировать самому.
     */
    public static String withAttribute(String docJson, String enumName, String value) {
        String attr = "{ \"enumName\": \"" + enumName + "\", \"value\": \"" + value + "\" }";
        java.util.regex.Pattern existing = java.util.regex.Pattern.compile(
                "\\{ \"enumName\": \"" + java.util.regex.Pattern.quote(enumName) + "\", \"value\": \"(?:[^\"\\\\]|\\\\.)*\" }");
        java.util.regex.Matcher m = existing.matcher(docJson);
        if (m.find()) {
            return docJson.substring(0, m.start()) + attr + docJson.substring(m.end());
        }
        int end = docJson.lastIndexOf(']');
        return docJson.substring(0, end) + ", " + attr + " " + docJson.substring(end);
    }

    /** Документ doc(...) без статуса ("status": null). */
    public static String withoutStatus(String docJson) {
        return docJson.replaceFirst("\"status\": \\{[^}]*},", "\"status\": null,");
    }

    /** Заменить профиль клиента: свой УНП и список счетов. */
    public static void writeClient(Path dir, String unp, String... accounts) {
        String list = String.join(", ", java.util.Arrays.stream(accounts).map(a -> "\"" + a + "\"").toList());
        file(dir, "clients.json", """
                [ { "id": 2000000020, "name": "ИП Тестов Т.Т.", "unp": "%s", "accounts": [%s] } ]
                """.formatted(unp, list));
    }

    /** Остаток счёта для balances.json: {accountNumber, clientId, currency, balance}. */
    public static String balance(String account, String currencyCode, String alpha, String amount) {
        return """
                { "accountNumber": "%s", "clientId": 2000000020,
                  "currency": { "code": "%s", "alphaCode": "%s" }, "balance": "%s" }
                """.formatted(account, currencyCode, alpha, amount);
    }

    /** Заменить остатки своими (строки из balance(...)). */
    public static void writeBalances(Path dir, String... balances) {
        file(dir, "balances.json", "[" + String.join(",", balances) + "]");
    }

    /** Заменить документы клиента своими (строки из doc(...)). */
    public static void writeDocuments(Path dir, String... docs) {
        file(dir, "documents/2000000020.json", "[" + String.join(",", docs) + "]");
    }

    private static void file(Path dir, String relative, String json) {
        try {
            Path file = dir.resolve(relative);
            Files.createDirectories(file.getParent());
            Files.writeString(file, json, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
