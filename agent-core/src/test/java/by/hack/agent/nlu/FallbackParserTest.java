package by.hack.agent.nlu;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;

class FallbackParserTest {

    /** «Сегодня» для дат без года: 02.12.2026 по Минску. */
    private final FallbackParser parser =
            new FallbackParser(Clock.fixed(Instant.parse("2026-12-02T09:00:00Z"), ZoneOffset.UTC));

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            повтори последний платёж астре          | астре
            повтори последний платеж астра          | астра
            Повтори платёж ООО «АСТРА».             | ООО «АСТРА»
            повтори оплату поставщику Белтехсервису | Белтехсервису
            повтори последний платёж для Астры!     | Астры
            повторить платеж в адрес УП Белтехсервис | УП Белтехсервис
            """)
    void repeatPaymentKeepsCounterpartyAsTyped(String text, String counterparty) {
        ParsedRequest r = parser.parse(text);
        assertThat(r.intent()).isEqualTo(Intent.REPEAT_PAYMENT);
        assertThat(r.counterparty()).isEqualTo(counterparty);
        assertThat(r.amount()).isNull();
    }

    @Test
    void repeatWithoutCounterpartyHasNullSlot() {
        ParsedRequest r = parser.parse("повтори последний платёж");
        assertThat(r.intent()).isEqualTo(Intent.REPEAT_PAYMENT);
        assertThat(r.counterparty()).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"да", "Да!", " да. ", "подтверждаю", "Подтверждаю отправку", "отправляй"})
    void confirm(String text) {
        assertThat(parser.parse(text).intent()).isEqualTo(Intent.CONFIRM);
        assertThat(FallbackParser.isExplicitConfirmation(text)).isTrue();
    }

    /** «ок» часто значит «понял», а не «отправляй»: явным подтверждением не считается. */
    @ParameterizedTest
    @ValueSource(strings = {"ок", "Ок", "OK", "ok", "ок."})
    void okIsNotConfirmation(String text) {
        assertThat(parser.parse(text).intent()).isNotEqualTo(Intent.CONFIRM);
        assertThat(FallbackParser.isExplicitConfirmation(text)).isFalse();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            повтори платёж астре на 300                   | астре | 300
            повтори последний платёж астре на 300         | астре | 300
            повтори платёж на 300 астре                   | астре | 300
            повтори платёж астре на сумму 1 500,50        | астре | 1500.50
            повтори платёж астре 300 рублей               | астре | 300
            повтори платёж астре 300 BYN                  | астре | 300
            повтори платёж астре на 250.75 руб.           | астре | 250.75
            повтори платёж астре на -500                  | астре | -500
            """)
    void repeatPaymentExtractsAmount(String text, String counterparty, String amount) {
        ParsedRequest r = parser.parse(text);
        assertThat(r.intent()).isEqualTo(Intent.REPEAT_PAYMENT);
        assertThat(r.counterparty()).isEqualTo(counterparty);
        assertThat(r.amount()).isEqualTo(amount);
    }

    /** R2: голое число без «на»/валюты — тоже сумма, из получателя оно вырезается. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            повтори платёж астре 300                      | астре          | 300
            повтори последний платёж астре 300.           | астре          | 300
            повтори платёж астре 1 500,50                 | астре          | 1500.50
            повтори платёж астре 250.75!                  | астре          | 250.75
            повтори платёж астре -500                     | астре          | -500
            повтори платёж 300 астре                      | астре          | 300
            повтори оплату поставщику 300 Белтехсервису   | Белтехсервису  | 300
            повтори платёж Альфа 2000                     | Альфа          | 2000
            """)
    void repeatPaymentExtractsBareAmount(String text, String counterparty, String amount) {
        ParsedRequest r = parser.parse(text);
        assertThat(r.intent()).isEqualTo(Intent.REPEAT_PAYMENT);
        assertThat(r.counterparty()).isEqualTo(counterparty);
        assertThat(r.amount()).isEqualTo(amount);
    }

    @Test
    void bareAmountWithNbspThousandsSeparator() {
        ParsedRequest r = parser.parse("повтори платёж астре 1" + (char) 0x00A0 + "500");
        assertThat(r.counterparty()).isEqualTo("астре");
        assertThat(r.amount()).isEqualTo("1500");
    }

    @Test
    void bareAmountWithoutCounterparty() {
        ParsedRequest r = parser.parse("повтори платёж 300");
        assertThat(r.intent()).isEqualTo(Intent.REPEAT_PAYMENT);
        assertThat(r.counterparty()).isNull();
        assertThat(r.amount()).isEqualTo("300");
    }

    /** Цифры внутри слова, через дефис и в кавычках — часть названия, а не сумма. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            повтори платёж Астра-500          | Астра-500
            повтори платёж астре2             | астре2
            повтори платёж «Альфа 2000»       | «Альфа 2000»
            повтори платёж "Альфа 2000"       | "Альфа 2000"
            повтори платёж Минск-Энерго2      | Минск-Энерго2
            """)
    void digitsInsideNameAreNotAmount(String text, String counterparty) {
        ParsedRequest r = parser.parse(text);
        assertThat(r.intent()).isEqualTo(Intent.REPEAT_PAYMENT);
        assertThat(r.counterparty()).isEqualTo(counterparty);
        assertThat(r.amount()).isNull();
    }

    /** Ревью R2, п.1: число вне получателя и перед хвостовым словом тоже сумма. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            300 повтори платёж астре                      | астре            | 300
            повтори 300 платёж астре                      | астре            | 300
            повтори платёж астре 300 пожалуйста           | астре пожалуйста | 300
            повтори платёж астре 300, пожалуйста          | астре, пожалуйста | 300
            """)
    void numberOutsideCounterpartyIsAmount(String text, String counterparty, String amount) {
        ParsedRequest r = parser.parse(text);
        assertThat(r.intent()).isEqualTo(Intent.REPEAT_PAYMENT);
        assertThat(r.counterparty()).isEqualTo(counterparty);
        assertThat(r.amount()).isEqualTo(amount);
    }

    /** Ревью R2, п.2: сумма словами и просьба сменить сумму попадают в amount текстом, получатель чистый. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            повтори платёж астре на триста                | триста
            повтори платёж астре на другую сумму          | другую сумму
            повтори платёж астре с другой суммой          | другой суммой
            повтори платёж астре на иную сумму            | иную сумму
            повтори платёж астре на две тысячи рублей     | две тысячи рублей
            повтори платёж астре на сумму пятьсот         | пятьсот
            повтори платёж астре триста                   | триста
            повтори платёж астре полторы тысячи руб       | полторы тысячи руб
            повтори платёж астре в два раза больше        | в два раза больше
            повтори платёж астре, но меньше               | меньше
            повтори платёж астре на половину              | половину
            повтори платёж астре на 2 тысячи              | 2 тысячи
            повтори платёж астре, сумму поменяй           | сумму
            """)
    void amountInWordsOrChangeRequestIsAmount(String text, String amount) {
        ParsedRequest r = parser.parse(text);
        assertThat(r.intent()).isEqualTo(Intent.REPEAT_PAYMENT);
        assertThat(r.amount()).isEqualTo(amount);
        assertThat(r.counterparty()).startsWith("астре").doesNotContain(amount);
    }

    /** «На ту же сумму» подтверждает прежнюю сумму: слота нет, получатель чистый. */
    @ParameterizedTest
    @ValueSource(strings = {"повтори платёж астре на ту же сумму", "повтори платёж астре с прежней суммой",
            "повтори платёж астре, сумма та же"})
    void sameAmountIsNotAmount(String text) {
        ParsedRequest r = parser.parse(text);
        assertThat(r.amount()).isNull();
        assertThat(r.counterparty()).isEqualTo("астре");
    }

    /** Ревью R2 (второе), п.1: отрицание «той же суммы» — просьба сменить сумму, а не подтверждение прежней. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            повтори платёж астре, но не на ту же сумму     | не на ту же сумму
            повтори платёж астре не с прежней суммой       | не с прежней суммой
            повтори платёж астре ни на ту же сумму         | ни на ту же сумму
            повтори платёж астре, сумма не та же           | сумма не та же
            повтори платёж астре, сумма не прежняя         | сумма не прежняя
            """)
    void negatedSameAmountIsAmount(String text, String amount) {
        ParsedRequest r = parser.parse(text);
        assertThat(r.intent()).isEqualTo(Intent.REPEAT_PAYMENT);
        assertThat(r.amount()).isEqualTo(amount);
        assertThat(r.counterparty()).startsWith("астре");
    }

    /** Ревью R2 (второе), п.3: «сумму не меняй» подтверждает прежнюю сумму. */
    @ParameterizedTest
    @ValueSource(strings = {"повтори платёж астре, сумму не меняй", "повтори платёж астре, не меняй сумму",
            "повтори платёж астре без изменения суммы", "повтори платёж астре, сумму не трогай"})
    void keepAmountRequestIsNotAmount(String text) {
        ParsedRequest r = parser.parse(text);
        assertThat(r.amount()).isNull();
        assertThat(r.counterparty()).isEqualTo("астре");
    }

    /** Ревью R2 (второе), п.2 и п.3: «ноль», дроби Unicode, множитель без «на». */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            повтори платёж астре ноль           | ноль
            повтори платёж астре на ноль        | ноль
            повтори платёж астре ½              | ½
            повтори платёж астре на 1½          | 1½
            повтори платёж астре 2 тысячи       | 2 тысячи
            повтори платёж астре 1,5 млн        | 1.5 млн
            """)
    void zeroFractionsAndMultipliersAreAmount(String text, String amount) {
        ParsedRequest r = parser.parse(text);
        assertThat(r.intent()).isEqualTo(Intent.REPEAT_PAYMENT);
        assertThat(r.amount()).isEqualTo(amount);
        assertThat(r.counterparty()).startsWith("астре").doesNotContain(amount);
    }

    /** Сокращение «тыс.» с точкой: сумма «2 тыс», получатель чистый. */
    @ParameterizedTest
    @ValueSource(strings = {"повтори платёж астре 2 тыс. руб", "повтори платёж астре на 2 тыс.",
            "повтори платёж астре 2 тыс. BYN", "повтори платёж астре на 2 тыс. рублей"})
    void abbreviatedThousandsWithDot(String text) {
        ParsedRequest r = parser.parse(text);
        assertThat(r.amount()).isEqualTo("2 тыс");
        assertThat(r.counterparty()).isEqualTo("астре");
    }

    /** «1⁄2» с U+2044 FRACTION SLASH — одно число, а не «1, 2». */
    @Test
    void fractionSlashIsOneNumber() {
        String half = "1" + (char) 0x2044 + "2";
        ParsedRequest r = parser.parse("повтори платёж астре " + half);
        assertThat(r.amount()).isEqualTo(half);
        assertThat(r.counterparty()).isEqualTo("астре");
        assertThat(parser.parse("повтори платёж астре на " + half).amount()).isEqualTo(half);
    }

    /** Ревью R2 (второе), п.4: 29 февраля — ближайший прошедший високосный год; двузначный год — прошедший век. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            повтори платёж астре 29 февраля     | 2024-02-29
            повтори платёж астре от 10.11.99    | 1999-11-10
            повтори платёж астре от 10.11.26    | 2026-11-10
            повтори платёж астре от 10.12.26    | 2026-12-10
            повтори платёж астре от 02.12.27    | 2027-12-02
            повтори платёж астре от 01.01.28    | 1928-01-01
            """)
    void leapDayAndTwoDigitYear(String text, String date) {
        ParsedRequest r = parser.parse(text);
        assertThat(r.amount()).isNull();
        assertThat(r.counterparty()).isEqualTo("астре");
        assertThat(r.dateFrom()).isEqualTo(date);
    }

    /** Ревью R2 (второе), п.5: «N1 Group» — название; «N 15», «N.15» — номер документа. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            повтори платёж N1 Group        | N1 Group     |
            повтори платёж N2 Logistic     | N2 Logistic  |
            повтори платёж N 15            |              | 15
            повтори платёж N.15 астре      | астре        | 15
            """)
    void latinNumberSignNeedsSpaceOrDot(String text, String counterparty, String ref) {
        ParsedRequest r = parser.parse(text);
        assertThat(r.counterparty()).isEqualTo(counterparty);
        assertThat(r.documentRef()).isEqualTo(ref);
        assertThat(r.amount()).isNull();
    }

    /** Ревью R2, п.3: номер документа — documentRef, а не сумма. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            повтори платёж 2026111            | 2026111 |
            повтори платёж 20261110 астре     | 20261110 | астре
            повтори платёж № 15 астре         | 15      | астре
            повтори платёж номер 2026111      | 2026111 |
            """)
    void documentNumberIsDocumentRef(String text, String ref, String counterparty) {
        ParsedRequest r = parser.parse(text);
        assertThat(r.intent()).isEqualTo(Intent.REPEAT_PAYMENT);
        assertThat(r.documentRef()).isEqualTo(ref);
        assertThat(r.amount()).isNull();
        assertThat(r.counterparty()).isEqualTo(counterparty);
    }

    @Test
    void unpWithSpacesIsNotAnAmount() {
        ParsedRequest r = parser.parse("повтори платёж 191 111 111");
        assertThat(r.amount()).isNull();
        assertThat(r.counterparty()).isEqualTo("191 111 111");
    }

    /** Число перед месяцем — день даты (сегодня 02.12.2026 по Минску), а не сумма. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            повтори платёж 10 ноября астре            | 2026-11-10
            повтори платёж астре от 10 ноября         | 2026-11-10
            повтори платёж астре за 1 мая 2025 года   | 2025-05-01
            повтори платёж астре от 10.11.2026        | 2026-11-10
            повтори платёж астре 10 декабря           | 2025-12-10
            повтори платёж астре 2 декабря            | 2026-12-02
            повтори платёж астре 3 марта              | 2026-03-03
            """)
    void numberBeforeMonthIsDate(String text, String date) {
        ParsedRequest r = parser.parse(text);
        assertThat(r.intent()).isEqualTo(Intent.REPEAT_PAYMENT);
        assertThat(r.amount()).isNull();
        assertThat(r.counterparty()).isEqualTo("астре");
        assertThat(r.dateFrom()).isEqualTo(date);
        assertThat(r.dateTo()).isEqualTo(date);
    }

    @Test
    void impossibleDateStaysAsText() {
        ParsedRequest r = parser.parse("повтори платёж астре 31 ноября");
        assertThat(r.amount()).isNull();
        assertThat(r.dateFrom()).isEqualTo("31 ноября");
    }

    /**
     * Несколько чисел подряд: правильная группировка тысяч («300 500») — одно число, иначе все числа
     * через запятую (не число, SlotValidator ответит уточнением и покажет оба).
     */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            повтори платёж астре 300 500        | 300500
            повтори платёж астре 1500 500       | 1500, 500
            повтори платёж астре 300 50         | 300, 50
            повтори платёж 300 астре 500        | 300, 500
            """)
    void severalNumbers(String text, String amount) {
        ParsedRequest r = parser.parse(text);
        assertThat(r.amount()).isEqualTo(amount);
        assertThat(r.counterparty()).isEqualTo("астре");
    }

    @ParameterizedTest
    @ValueSource(chars = {(char) 0x202F, (char) 0x2009, (char) 0x00A0})
    void narrowAndThinSpacesAreThousandsSeparators(char sep) {
        ParsedRequest r = parser.parse("повтори платёж астре 1" + sep + "500");
        assertThat(r.counterparty()).isEqualTo("астре");
        assertThat(r.amount()).isEqualTo("1500");
        assertThat(parser.parse("повтори платёж астре на 2" + sep + "000,50 руб").amount()).isEqualTo("2000.50");
    }

    @Test
    void unpIsNotAnAmount() {
        ParsedRequest r = parser.parse("повтори платёж 191111111");
        assertThat(r.intent()).isEqualTo(Intent.REPEAT_PAYMENT);
        assertThat(r.counterparty()).isEqualTo("191111111");
        assertThat(r.amount()).isNull();
    }

    /** Ревью, п.1: по любой из этих фраз раньше подписывался висящий черновик. */
    @ParameterizedTest
    @ValueSource(strings = {"Давай повторим платёж Ромашке", "Да нет, не надо", "Да, только сумму поставь 300",
            "Ок, а почему такая сумма?", "Да, отправляй", "давай", "да но потом", "повтори и сразу подтверди"})
    void phrasesStartingWithYesAreNotConfirmation(String text) {
        assertThat(parser.parse(text).intent()).isNotEqualTo(Intent.CONFIRM);
        assertThat(FallbackParser.isExplicitConfirmation(text)).isFalse();
    }

    @Test
    void reviewPhrasesGetTheirRealIntent() {
        assertThat(parser.parse("Да нет, не надо").intent()).isEqualTo(Intent.REJECT);
        ParsedRequest repeat = parser.parse("Давай повторим платёж Ромашке");
        assertThat(repeat.intent()).isEqualTo(Intent.REPEAT_PAYMENT);
        assertThat(repeat.counterparty()).isEqualTo("Ромашке");
        assertThat(parser.parse("Ок, а почему такая сумма?").intent()).isEqualTo(Intent.EXPLAIN);
        assertThat(parser.parse("почему не повторил платёж?").intent()).isEqualTo(Intent.EXPLAIN);
        assertThat(parser.parse("Да, только сумму поставь 300").intent()).isEqualTo(Intent.UNKNOWN);
    }

    @ParameterizedTest
    @ValueSource(strings = {"нет", "Отмена", "не надо", "не надо ничего отправлять", "стоп"})
    void reject(String text) {
        assertThat(parser.parse(text).intent()).isEqualTo(Intent.REJECT);
    }

    @ParameterizedTest
    @ValueSource(strings = {"почему?", "Почему эта сумма", "объясни", "откуда такие реквизиты?"})
    void explain(String text) {
        assertThat(parser.parse(text).intent()).isEqualTo(Intent.EXPLAIN);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "   ", "сколько денег на счёте", "дайте выписку", "окно", "надо подумать"})
    void unknown(String text) {
        assertThat(parser.parse(text)).isEqualTo(ParsedRequest.of(Intent.UNKNOWN));
    }

    @Test
    void nullTextIsUnknown() {
        assertThat(parser.parse(null).intent()).isEqualTo(Intent.UNKNOWN);
    }

    /** Ответ LLM (контракт E) читается в тот же record; неизвестный интент не роняет разбор. */
    @Test
    void llmJsonMapsToSameRecord() throws Exception {
        ObjectMapper mapper = Jackson2ObjectMapperBuilder.json().build();
        ParsedRequest fromLlm = mapper.readValue("""
                {"intent":"REPEAT_PAYMENT","counterparty":"астре","amount":null,"purpose":null,
                 "dateFrom":null,"dateTo":null,"documentRef":null}""", ParsedRequest.class);
        assertThat(fromLlm).isEqualTo(parser.parse("повтори последний платёж астре"));

        assertThat(mapper.readValue("{\"intent\":\"TELEPORT\"}", ParsedRequest.class).intent())
                .isEqualTo(Intent.UNKNOWN);
    }
}
