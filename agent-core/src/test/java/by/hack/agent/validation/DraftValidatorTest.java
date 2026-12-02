package by.hack.agent.validation;

import by.hack.agent.bank.dto.CounterpartyDto;
import by.hack.agent.draft.DraftField;
import by.hack.agent.draft.FieldSource;
import by.hack.agent.draft.PaymentDraft;
import by.hack.agent.trace.Trace;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static by.hack.agent.bank.PaydocAttr.*;
import static org.assertj.core.api.Assertions.assertThat;

class DraftValidatorTest {

    private static final String ASTRA_ACC = "BY45BPSB30120000000000000000";
    private static final CounterpartyDto ASTRA =
            new CounterpartyDto("cp-1", "ООО АСТРА", "191111111", ASTRA_ACC, "Банк", "BPSBBY2X");

    private final DraftValidator validator = new DraftValidator();

    private static PaymentDraft draft(String amount, String account, String bic, String unp, String payer) {
        return new PaymentDraft("d-1", List.of(
                new DraftField(AMOUNT, "Сумма", amount, FieldSource.API, null),
                new DraftField(CONTRAGENT_ACCOUNT, "Счёт получателя", account, FieldSource.API, null),
                new DraftField(CONTRAGENT_BANK_BIC, "BIC", bic, FieldSource.API, null),
                new DraftField(CONTRAGENT_UNP, "УНП получателя", unp, FieldSource.API, null),
                new DraftField(CUSTOMER_ACCOUNT, "Счёт плательщика", payer, FieldSource.API, null)));
    }

    private PaymentDraft validated(PaymentDraft d) {
        validator.validate(d, ASTRA, new Trace());
        return d;
    }

    @Test
    void validDraftHasNoErrors() {
        PaymentDraft d = validated(draft("5000.00", ASTRA_ACC, "BPSBBY2X", "191111111", "BY58NBRB36000000000000000000"));
        assertThat(d.blockingErrors()).isEmpty();
        assertThat(d.fields()).allMatch(f -> f.error() == null);
    }

    @ParameterizedTest
    @ValueSource(strings = {"-500", "0", "0.00", "5 000,00", "5000,00", "5000.001", "abc", "1e3"})
    void invalidAmountsBlock(String amount) {
        PaymentDraft d = validated(draft(amount, ASTRA_ACC, "BPSBBY2X", "191111111", "BY58NBRB36000000000000000000"));
        assertThat(d.blockingErrors()).singleElement().asString().startsWith("Сумма");
    }

    @ParameterizedTest
    @ValueSource(strings = {"5000.00", "1", "0.01", "123.4"})
    void validAmounts(String amount) {
        assertThat(DraftValidator.isPositiveAmount(amount)).isTrue();
    }

    @Test
    void recipientIbanAndDirectoryMismatchBlock() {
        assertThat(validated(draft("1.00", "BY20BPSB30120000000000000000", "BPSBBY2X", "191111111",
                "BY58NBRB36000000000000000000")).field(CONTRAGENT_ACCOUNT).error()).contains("контрольные разряды");
        assertThat(validated(draft("1.00", "BY18BPSB30120000000000000001", "BPSBBY2X", "191111111",
                "BY58NBRB36000000000000000000")).field(CONTRAGENT_ACCOUNT).error()).contains("отличается от справочника");
        assertThat(validated(draft("1.00", ASTRA_ACC, "AKBBBY2X", "191111111",
                "BY58NBRB36000000000000000000")).blockingErrors()).anyMatch(e -> e.contains("BIC"));
    }

    @Test
    void payerIbanAndUnpMismatchAreWarningsOnly() {
        PaymentDraft d = validated(draft("1.00", ASTRA_ACC, "BPSBBY2X", "200000100", "BY02BPSB30121962750139330010"));
        assertThat(d.blockingErrors()).isEmpty();
        assertThat(d.field(CUSTOMER_ACCOUNT).error()).startsWith("Предупреждение");
        assertThat(d.field(CONTRAGENT_UNP).error()).startsWith("Предупреждение");
    }

    @Test
    void lowercaseBicIsAccepted() {
        PaymentDraft d = validated(draft("1.00", ASTRA_ACC, " bpsbby2x ", "191111111", "BY58NBRB36000000000000000000"));
        assertThat(d.blockingErrors()).isEmpty();
        assertThat(d.field(CONTRAGENT_BANK_BIC).error()).isNull();
    }

    @Test
    void amountIntegerPartIsLimitedTo12Digits() {
        assertThat(DraftValidator.isPositiveAmount("999999999999.99")).isTrue();
        PaymentDraft d = validated(draft("1000000000000.00", ASTRA_ACC, "BPSBBY2X", "191111111",
                "BY58NBRB36000000000000000000"));
        assertThat(d.blockingErrors()).singleElement().asString().startsWith("Сумма");
    }

    private PaymentDraft withExtra(String key, String value) {
        PaymentDraft base = draft("1.00", ASTRA_ACC, "BPSBBY2X", "191111111", "BY58NBRB36000000000000000000");
        List<DraftField> fields = new java.util.ArrayList<>(base.fields());
        fields.add(new DraftField(key, key, value, FieldSource.API, null));
        return validated(new PaymentDraft("d-2", fields));
    }

    @Test
    void currencyOtherThanBynBlocks() {
        assertThat(withExtra(CUSTOMER_CURRENCY_CODE, "933").blockingErrors()).isEmpty();
        PaymentDraft d = withExtra(CUSTOMER_CURRENCY_CODE, "840");
        assertThat(d.blockingErrors()).singleElement().asString().contains("BYN");
        assertThat(d.field(CUSTOMER_CURRENCY_CODE).error()).contains("933");
    }

    @Test
    void nonBelarusianBankBlocks() {
        assertThat(withExtra(CONTRAGENT_BANK_COUNTRY_CODE, "112").blockingErrors()).isEmpty();
        assertThat(withExtra(CONTRAGENT_BANK_COUNTRY_CODE, "643").blockingErrors())
                .singleElement().asString().contains("Беларуси");
    }

    @Test
    void invalidPayerUnpBlocks() {
        assertThat(withExtra(CUSTOMER_UNP, "190000001").blockingErrors()).isEmpty();
        assertThat(withExtra(CUSTOMER_UNP, "19000000").blockingErrors())
                .singleElement().asString().contains("УНП плательщика");
        assertThat(withExtra(CUSTOMER_UNP, "19000000A").blockingErrors()).isNotEmpty();
    }

    @Test
    void ibanWithUnicodeSpacesAndForeignIban() {
        assertThat(IbanValidator.isValid("DE89370400440532013000")).isTrue();
        // NBSP (U+00A0), узкий NBSP (U+202F) и тонкий пробел (U+2009) как разделители групп
        String nbsp = String.valueOf((char) 0x00A0);
        String narrow = String.valueOf((char) 0x202F);
        String thin = String.valueOf((char) 0x2009);
        assertThat(IbanValidator.isValid(String.join(nbsp, "BY13", "NBRB", "3600") + narrow + "9000" + narrow
                + "0000" + thin + "2Z00" + nbsp + "AB00")).isTrue();
        assertThat(IbanValidator.normalize("BY13" + nbsp + "nbrb" + narrow)).isEqualTo("BY13NBRB");
    }

    @Test
    void ibanValidatorMatchesKnownValues() {
        assertThat(IbanValidator.isValid("BY13NBRB3600900000002Z00AB00")).isTrue(); // эталон ISO 13616
        assertThat(IbanValidator.isValid("by13 nbrb 3600 9000 0000 2z00 ab00")).isTrue();
        assertThat(IbanValidator.isValid("BY69BPSB30121159460179330000")).isTrue();
        // невалидные из данных банка (PLAN.md разд. 6)
        assertThat(IbanValidator.isValid("BY02BPSB30121962750139330010")).isFalse();
        assertThat(IbanValidator.isValid("BY86AKBB30120000012340000000")).isFalse();
        assertThat(IbanValidator.isValid("BY13NBRB3600900000002Z00AB0")).isFalse(); // 27 символов
        assertThat(IbanValidator.isValid(null)).isFalse();
    }
}
