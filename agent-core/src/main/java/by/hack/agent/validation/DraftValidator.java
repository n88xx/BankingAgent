package by.hack.agent.validation;

import by.hack.agent.bank.dto.CounterpartyDto;
import by.hack.agent.draft.PaymentDraft;
import by.hack.agent.trace.Trace;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.Locale;
import java.util.regex.Pattern;

import static by.hack.agent.bank.PaydocAttr.*;

/**
 * Предвалидация черновика до показа пользователю (PLAN.md 1.1: «ошибка не покидает клиента»).
 *
 * Блокирующая ошибка → черновик нельзя подтвердить, в банк ничего не уходит:
 *   сумма не положительное число с точностью до копеек (не более 12 цифр в целой части); валюта не BYN (933);
 *   банк получателя не белорусский (страна не 112); IBAN получателя не проходит mod 97;
 *   счёт или BIC получателя не совпадают со справочником (контрагент мог сменить реквизиты, а старый
 *   документ отправил бы деньги на старый счёт); УНП получателя или плательщика не 9 цифр.
 * Предупреждение (не блокирует, см. PLAN.md раздел 6 — в данных банка есть такие расхождения):
 *   IBAN плательщика невалиден; УНП получателя в документе не совпадает со справочником.
 * Каждая находка — ошибка у поля в карточке и пробел в трассе.
 */
@Component
public class DraftValidator {

    /** Формат суммы: до 12 цифр в целой части, до 2 знаков после точки (тот же в DraftBuilder). */
    private static final Pattern AMOUNT_FORMAT = Pattern.compile("\\d{1,12}(\\.\\d{1,2})?");
    private static final Pattern UNP_FORMAT = Pattern.compile("\\d{9}");
    private static final Pattern BIC_FORMAT = Pattern.compile("[A-Z]{4}[A-Z]{2}[A-Z0-9]{2}([A-Z0-9]{3})?");
    private static final String BYN_CODE = "933";
    private static final String BELARUS_CODE = "112";

    public void validate(PaymentDraft draft, CounterpartyDto directory, Trace trace) {
        String amount = draft.value(AMOUNT);
        if (amount != null && !isPositiveAmount(amount)) {
            block(draft, trace, AMOUNT, "Сумма должна быть положительным числом с точностью до копеек "
                    + "(не более 12 цифр до точки), например 5000.00");
        }

        String currency = draft.value(CUSTOMER_CURRENCY_CODE);
        if (currency != null && !BYN_CODE.equals(currency.trim())) {
            block(draft, trace, CUSTOMER_CURRENCY_CODE, "Поддерживаются только платежи в BYN (код 933), "
                    + "в документе указана валюта с кодом " + currency.trim());
        }

        String country = draft.value(CONTRAGENT_BANK_COUNTRY_CODE);
        if (country != null && !BELARUS_CODE.equals(country.trim())) {
            block(draft, trace, CONTRAGENT_BANK_COUNTRY_CODE, "Поддерживаются только платежи в банки Беларуси "
                    + "(код страны 112), в документе указан код " + country.trim());
        }

        String account = draft.value(CONTRAGENT_ACCOUNT);
        if (account != null) {
            if (!IbanValidator.isValid(account)) {
                block(draft, trace, CONTRAGENT_ACCOUNT, "Неверный счёт получателя: контрольные разряды IBAN не сходятся");
            } else if (directory != null && directory.account() != null
                    && !IbanValidator.normalize(account).equals(IbanValidator.normalize(directory.account()))) {
                block(draft, trace, CONTRAGENT_ACCOUNT, "Счёт отличается от справочника контрагентов ("
                        + directory.account() + "): получатель мог сменить реквизиты, уточните счёт");
            }
        }

        String bic = draft.value(CONTRAGENT_BANK_BIC);
        if (bic != null) {
            String normalizedBic = bic.trim().toUpperCase(Locale.ROOT);
            if (!BIC_FORMAT.matcher(normalizedBic).matches()) {
                block(draft, trace, CONTRAGENT_BANK_BIC, "Неверный формат BIC");
            } else if (directory != null && directory.bic() != null
                    && !normalizedBic.equals(directory.bic().trim().toUpperCase(Locale.ROOT))) {
                block(draft, trace, CONTRAGENT_BANK_BIC, "BIC отличается от справочника контрагентов (" + directory.bic() + ")");
            }
        }

        String unp = draft.value(CONTRAGENT_UNP);
        if (unp != null) {
            if (!UNP_FORMAT.matcher(unp.trim()).matches()) {
                block(draft, trace, CONTRAGENT_UNP, "УНП получателя должен состоять из 9 цифр");
            } else if (directory != null && directory.unp() != null && !unp.trim().equals(directory.unp().trim())) {
                warn(draft, trace, CONTRAGENT_UNP, "УНП в прошлом документе не совпадает со справочником ("
                        + directory.unp() + ")");
            }
        }

        String payerUnp = draft.value(CUSTOMER_UNP);
        if (payerUnp != null && !UNP_FORMAT.matcher(payerUnp.trim()).matches()) {
            block(draft, trace, CUSTOMER_UNP, "УНП плательщика должен состоять из 9 цифр");
        }

        String payer = draft.value(CUSTOMER_ACCOUNT);
        if (payer != null && !IbanValidator.isValid(payer)) {
            warn(draft, trace, CUSTOMER_ACCOUNT, "Контрольные разряды IBAN плательщика не сходятся — расхождение в данных банка");
        }
    }

    static boolean isPositiveAmount(String raw) {
        String s = raw.trim();
        return AMOUNT_FORMAT.matcher(s).matches() && new BigDecimal(s).signum() > 0;
    }

    private static void block(PaymentDraft draft, Trace trace, String key, String message) {
        draft.markBlockingError(key, message);
        trace.gap("Черновик не прошёл проверку: " + message);
    }

    private static void warn(PaymentDraft draft, Trace trace, String key, String message) {
        draft.markError(key, "Предупреждение: " + message);
        trace.gap(message);
    }
}
