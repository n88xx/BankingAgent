package by.hack.agent.nlu;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;

import static org.assertj.core.api.Assertions.assertThat;

class FallbackParserTest {

    private final FallbackParser parser = new FallbackParser();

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
    @ValueSource(strings = {"да", "Да, отправляй", "подтверждаю", "ок", "OK", "давай"})
    void confirm(String text) {
        assertThat(parser.parse(text).intent()).isEqualTo(Intent.CONFIRM);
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
