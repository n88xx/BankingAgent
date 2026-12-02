package by.hack.agent.draft;

import by.hack.agent.bank.dto.DocumentDto;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

import static by.hack.agent.bank.PaydocAttr.*;

/**
 * Сборка черновика из прошлого документа (DAY1 J1.4, нужен уже шагу 3 плана J1.3).
 *
 * - Реквизиты получателя, сумма, назначение, счёт/УНП плательщика копируются из документа (source=API);
 *   сумма приводится к формату «x.xx» ("5000" → "5000.00"), хеш считается уже от него.
 * - Дату (сегодня) и номер (максимальный + 1) ставит агент (source=AGENT).
 * - Коды вида платежа / очерёдности / расходов / валюты / страны: если в документе их нет, агент подставляет
 *   стандартные значения (source=AGENT) — это допущение, его пишет шаг в трассу.
 * - DATE_RECEIVED, DATE_EXECUTION, DOC_REFERENCE не копируются: они принадлежат старому документу.
 * - Обязательное поле без значения → source=MISSING.
 */
@Component
public class DraftBuilder {

    private static final DateTimeFormatter DOC_DATE_FORMAT = DateTimeFormatter.ofPattern("dd.MM.yyyy");
    /** Тот же формат, что проверяет DraftValidator: до 12 цифр до точки, до 2 после. */
    private static final Pattern AMOUNT_FORMAT = Pattern.compile("\\d{1,12}(\\.\\d{1,2})?");

    /** Порядок = порядок строк в карточке черновика. */
    private static final Map<String, String> COPIED = new LinkedHashMap<>();
    /** Стандартные коды, если в исходном документе их нет. */
    private static final Map<String, String> DEFAULTS = Map.of(
            CUSTOMER_CURRENCY_CODE, "933",
            CONTRAGENT_BANK_COUNTRY_CODE, "112",
            PAYMENT_TYPE, "1",
            PAYMENT_URGENCY, "21",
            CHARGES_TYPE, "1");

    static {
        COPIED.put(CONTRAGENT, "Получатель");
        COPIED.put(CONTRAGENT_UNP, "УНП получателя");
        COPIED.put(CONTRAGENT_ACCOUNT, "Счёт получателя");
        COPIED.put(CONTRAGENT_BANK_BIC, "BIC банка получателя");
        COPIED.put(CONTRAGENT_BANK_NAME, "Банк получателя");
        COPIED.put(CONTRAGENT_BANK_COUNTRY_CODE, "Страна банка");
        COPIED.put(AMOUNT, "Сумма");
        COPIED.put(CUSTOMER_CURRENCY_CODE, "Валюта");
        COPIED.put(PAYMENT_PURPOSE, "Назначение платежа");
        COPIED.put(CUSTOMER_ACCOUNT, "Счёт плательщика");
        COPIED.put(CUSTOMER_UNP, "УНП плательщика");
        COPIED.put(PAYMENT_TYPE, "Вид платежа");
        COPIED.put(PAYMENT_URGENCY, "Очерёдность");
        COPIED.put(CHARGES_TYPE, "Расходы");
    }

    public PaymentDraft fromDocument(DocumentDto source, LocalDate today, String docNumber) {
        return fromDocument(source, today, docNumber, null);
    }

    /**
     * payerAccount — счёт плательщика из профиля клиента (R1), если он отличается от счёта в документе; null —
     * взять из документа. Значение из API (GET /clients/{id}), поэтому source=API.
     */
    public PaymentDraft fromDocument(DocumentDto source, LocalDate today, String docNumber, String payerAccount) {
        List<DraftField> fields = new ArrayList<>();
        fields.add(new DraftField(DOC_NUMBER, "Номер документа", docNumber, FieldSource.AGENT, null));
        fields.add(new DraftField(DOC_DATE, "Дата документа", today.format(DOC_DATE_FORMAT), FieldSource.AGENT, null));
        COPIED.forEach((key, label) -> {
            String value = CUSTOMER_ACCOUNT.equals(key) && payerAccount != null ? payerAccount : source.attribute(key);
            if (AMOUNT.equals(key)) {
                value = normalizeAmount(value);
            }
            if (value != null && !value.isBlank()) {
                fields.add(new DraftField(key, label, value, FieldSource.API, null));
            } else if (DEFAULTS.containsKey(key)) {
                fields.add(new DraftField(key, label, DEFAULTS.get(key), FieldSource.AGENT, null));
            } else {
                fields.add(new DraftField(key, label, null, FieldSource.MISSING, "Нужно заполнить"));
            }
        });
        return new PaymentDraft("d-" + UUID.randomUUID().toString().substring(0, 8), fields, source.customerCreatorId());
    }

    /**
     * Черновик нового платежа (CREATE_PAYMENT): реквизиты получателя из справочника контрагентов и счёт / УНП
     * плательщика из профиля клиента — source=API; сумма и назначение из запроса — source=AGENT (их назвал
     * пользователь, агент их только перенёс); коды по умолчанию — AGENT. Нет значения — MISSING.
     */
    public PaymentDraft forNewPayment(by.hack.agent.bank.dto.CounterpartyDto cp, String amount, String purpose,
                                      String payerAccount, String payerUnp, LocalDate today, String docNumber,
                                      Long customerCreatorId) {
        List<DraftField> fields = new ArrayList<>();
        fields.add(new DraftField(DOC_NUMBER, "Номер документа", docNumber, FieldSource.AGENT, null));
        fields.add(new DraftField(DOC_DATE, "Дата документа", today.format(DOC_DATE_FORMAT), FieldSource.AGENT, null));
        Map<String, String> api = new LinkedHashMap<>();
        api.put(CONTRAGENT, cp.name());
        api.put(CONTRAGENT_UNP, cp.unp());
        api.put(CONTRAGENT_ACCOUNT, cp.account());
        api.put(CONTRAGENT_BANK_BIC, cp.bic());
        api.put(CONTRAGENT_BANK_NAME, cp.bank());
        api.put(CUSTOMER_ACCOUNT, payerAccount);
        api.put(CUSTOMER_UNP, payerUnp);
        Map<String, String> agent = Map.of(AMOUNT, amount == null ? "" : normalizeAmount(amount.strip()),
                PAYMENT_PURPOSE, purpose == null ? "" : purpose.strip());
        COPIED.forEach((key, label) -> {
            String value = api.containsKey(key) ? api.get(key) : agent.get(key);
            FieldSource source = api.containsKey(key) ? FieldSource.API : FieldSource.AGENT;
            if (value != null && !value.isBlank()) {
                fields.add(new DraftField(key, label, value, source, null));
            } else if (DEFAULTS.containsKey(key)) {
                fields.add(new DraftField(key, label, DEFAULTS.get(key), FieldSource.AGENT, null));
            } else {
                fields.add(new DraftField(key, label, null, FieldSource.MISSING, "Нужно заполнить"));
            }
        });
        return new PaymentDraft("d-" + UUID.randomUUID().toString().substring(0, 8), fields, customerCreatorId);
    }

    /**
     * Сумма к формату контракта «x.xx» ("5000" → "5000.00") до создания черновика: хеш считается от того же
     * значения, что уйдёт в банк. Невалидная сумма (минус, запятая, слишком длинная) остаётся как есть —
     * её заблокирует DraftValidator.
     */
    public static String normalizeAmount(String raw) {
        if (raw == null) {
            return null;
        }
        String s = raw.trim();
        return AMOUNT_FORMAT.matcher(s).matches() ? new BigDecimal(s).setScale(2).toPlainString() : raw;
    }

    /** Номер нового документа: максимальный числовой COMMON_COLUMNS_DOC_NUMBER + 1 (нет номеров → «1»). */
    public static String nextDocNumber(Collection<DocumentDto> documents) {
        return documents.stream()
                .map(d -> d.attribute(DOC_NUMBER))
                .filter(n -> n != null && n.trim().matches("\\d+"))
                .map(n -> new BigInteger(n.trim()))
                .max(BigInteger::compareTo)
                .map(n -> n.add(BigInteger.ONE).toString())
                .orElse("1");
    }
}
