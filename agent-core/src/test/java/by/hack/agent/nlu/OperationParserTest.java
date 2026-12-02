package by.hack.agent.nlu;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;

import static org.assertj.core.api.Assertions.assertThat;

/** FallbackParser: интенты кроме повтора (задача 2) — фразы сценариев PLAN.md §5 и DAY2 ML.9. Сегодня 02.12.2026. */
class OperationParserTest {

    private final FallbackParser parser =
            new FallbackParser(Clock.fixed(Instant.parse("2026-12-02T09:00:00Z"), ZoneOffset.UTC));

    private static String nul(String s) {
        return s == null || s.isEmpty() ? null : s;
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', nullValues = "-", value = {
            "переведи денег | - | - | -",
            "Переведи -500 АСТРА | АСТРА | -500 | -",
            "переведи -500 Белтехсервису | Белтехсервису | -500 | -",
            "переведи минус 500 астре | астре | -500 | -",
            "переведи −500 астре | астре | -500 | -",
            "переведи 5000 астре, оплата по договору | астре | 5000 | оплата по договору",
            "оплати Белтехсервису 1 500,50 руб за ремонт | Белтехсервису | 1500.50 | за ремонт",
            "заплати поставщику Астра 2 тыс | Астра | 2000 | -",
            "перечисли астре 300 рублей, назначение: аванс по договору № 7 | астре | 300 | аванс по договору № 7",
            "переведи на сумму 700 белтехсервису | белтехсервису | 700 | -",
            "отправь 191111111 300 | 191111111 | 300 | -",
            "оплати астре | астре | - | -",
            "сделай платёж астре на 0 | астре | 0 | -",
            "переведи астре 1500 500 | астре | 1500, 500 | -",
            "сделай черновик платежа астра | астра | - | -",
            "Сделай черновик платежа АСТРА | АСТРА | - | -",
            "подготовь платёж астре | астре | - | -",
            "создай платёжку для АСТРА | АСТРА | - | -",
            "черновик платежа АСТРА на 5000, оплата по договору | АСТРА | 5000 | оплата по договору",
            "оформи платёжное поручение Белтехсервису на 300 | Белтехсервису | 300 | -",
            "подготовь новый платёж астре 100 за аренду | астре | 100 | за аренду",
            "сформируй черновик нового платежа астре | астре | - | -",
            "сделай черновик | - | - | -",
    })
    void createPayment(String text, String counterparty, String amount, String purpose) {
        ParsedRequest r = parser.parse(text);
        assertThat(r.intent()).isEqualTo(Intent.CREATE_PAYMENT);
        assertThat(r.counterparty()).isEqualTo(nul(counterparty));
        assertThat(r.amount()).isEqualTo(nul(amount));
        assertThat(r.purpose()).isEqualTo(nul(purpose));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', nullValues = "-", value = {
            "найди последний платёж астра | астра | - | - | -",
            "Найди последний платёж АСТРА | АСТРА | - | - | -",
            "найди платёж ромашке | ромашке | - | - | -",
            "покажи платежи за октябрь | - | 2026-10-01 | 2026-10-31 | -",
            "когда платили астре? | астре | - | - | -",
            "найди платежи астре за прошлый месяц | астре | 2026-11-01 | 2026-11-30 | -",
            "найди платежи с начала года | - | 2026-01-01 | 2026-12-02 | -",
            "найди платежи астре за 3 месяца | астре | 2026-09-02 | 2026-12-02 | -",
            "найди платежи астре за последние три месяца | астре | 2026-09-02 | 2026-12-02 | -",
            "найди платёж от 10 ноября | - | 2026-11-10 | 2026-11-10 | -",
            "найди платежи с 1 по 15 ноября | - | 2026-11-01 | 2026-11-15 | -",
            "найди платёж № 118 | - | - | - | 118",
            "найди платежи за всё время астре | астре | - | - | -",
            "найди последний платёж | - | - | - | -",
            "покажи платежи белтехсервису за декабрь | белтехсервису | 2026-12-01 | 2026-12-31 | -",
            "покажи последний платёж | - | - | - | -",
    })
    void findPayment(String text, String counterparty, String from, String to, String ref) {
        ParsedRequest r = parser.parse(text);
        assertThat(r.intent()).isEqualTo(Intent.FIND_PAYMENT);
        assertThat(r.counterparty()).isEqualTo(counterparty);
        assertThat(r.dateFrom()).isEqualTo(from);
        assertThat(r.dateTo()).isEqualTo(to);
        assertThat(r.documentRef()).isEqualTo(ref);
        assertThat(r.amount()).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"какой у меня остаток?", "баланс", "сколько денег на счёте", "Сколько у меня денег",
            "покажи остаток по счетам"})
    void balance(String text) {
        assertThat(parser.parse(text)).isEqualTo(ParsedRequest.of(Intent.BALANCE));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', nullValues = "-", value = {
            "хватит денег до конца месяца? | 2026-12-31",
            "Хватит ли денег до 15 декабря | 2026-12-15",
            "прогноз остатка | -",
            "не уйду ли я в минус до конца месяца | 2026-12-31",
            "хватит денег на январь? | -",
    })
    void forecast(String text, String to) {
        ParsedRequest r = parser.parse(text);
        assertThat(r.intent()).isEqualTo(Intent.FORECAST);
        assertThat(r.dateTo()).isEqualTo(to == null ? (text.contains("январ") ? "2027-01-31" : null) : to);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', nullValues = "-", value = {
            "что с моим платежом? | - | -",
            "Что с платежом? | - | -",
            "статус платежа № 118 | - | 118",
            "прошёл ли платёж астре | астре | -",
            "что с платежом 2026111 | - | 2026111",
            "исполнен ли платёж белтехсервису? | белтехсервису | -",
    })
    void statusCheck(String text, String counterparty, String ref) {
        ParsedRequest r = parser.parse(text);
        assertThat(r.intent()).isEqualTo(Intent.STATUS_CHECK);
        assertThat(r.counterparty()).isEqualTo(counterparty);
        assertThat(r.documentRef()).isEqualTo(ref);
    }

    @Test
    void repeatAndCreateAreNotConfused() {
        assertThat(parser.parse("повтори последний платёж астре").intent()).isEqualTo(Intent.REPEAT_PAYMENT);
        assertThat(parser.parse("повтори перевод астре").intent()).isEqualTo(Intent.REPEAT_PAYMENT);
        assertThat(parser.parse("переведи астре 300").intent()).isEqualTo(Intent.CREATE_PAYMENT);
        assertThat(parser.parse("повтори платёж астре 300").amount()).isEqualTo("300");
        // «переводили», «заплатил» — это история, а не новый платёж
        assertThat(parser.parse("когда переводили астре").intent()).isEqualTo(Intent.FIND_PAYMENT);
        assertThat(parser.parse("сколько я заплатил астре").intent()).isEqualTo(Intent.FIND_PAYMENT);
        // «почему» и уточнения про подтверждение не стали операциями
        assertThat(parser.parse("почему спросил?").intent()).isEqualTo(Intent.EXPLAIN);
        assertThat(parser.parse("почему не получилось?").intent()).isEqualTo(Intent.EXPLAIN);
        assertThat(parser.parse("Да, только сумму поставь 300").intent()).isEqualTo(Intent.UNKNOWN);
        assertThat(parser.parse("да").intent()).isEqualTo(Intent.CONFIRM);
        assertThat(parser.parse("нет").intent()).isEqualTo(Intent.REJECT);
        assertThat(parser.parse("не отправляй").intent()).isEqualTo(Intent.REJECT);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', nullValues = "-", value = {
            "5000 астре, оплата по договору | астре | 5000 | оплата по договору | - | -",
            "астре | астре | - | - | - | -",
            "5000 | - | 5000 | - | - | -",
            "-500 | - | -500 | - | - | -",
            "Белтехсервису 300 за ремонт | Белтехсервису | 300 | за ремонт | - | -",
            "за прошлый месяц | - | - | - | 2026-11-01 | 2026-11-30",
            "назначение: оплата аренды | - | - | оплата аренды | - | -",
    })
    void continuationSlots(String text, String counterparty, String amount, String purpose, String from, String to) {
        ParsedRequest r = parser.parseContinuation(text);
        assertThat(r.intent()).isEqualTo(Intent.UNKNOWN);
        assertThat(r.counterparty()).isEqualTo(counterparty);
        assertThat(r.amount()).isEqualTo(amount);
        assertThat(r.purpose()).isEqualTo(purpose);
        assertThat(r.dateFrom()).isEqualTo(from);
        assertThat(r.dateTo()).isEqualTo(to);
    }

    /**
     * Набор ML (ml/eval/nlu_cases.jsonl) через FallbackParser — цифра «без LLM» для слайда. Не падает:
     * точность печатается, расхождения — для ML и для доработки регулярок.
     */
    @Test
    void evalSetAccuracyWithoutLlm() throws Exception {
        Path cases = Path.of("../ml/eval/nlu_cases.jsonl");
        if (!Files.exists(cases)) {
            System.out.println("[nlu-eval] ml/eval/nlu_cases.jsonl не найден, пропускаю");
            return;
        }
        ObjectMapper mapper = new ObjectMapper();
        List<String> lines = Files.readAllLines(cases, StandardCharsets.UTF_8).stream().filter(l -> !l.isBlank()).toList();
        int intentOk = 0;
        int exactOk = 0;
        for (String line : lines) {
            JsonNode c = mapper.readTree(line);
            ParsedRequest r = parser.parse(c.get("text").asText());
            JsonNode e = c.get("expected");
            boolean intent = r.intent().name().equals(e.path("intent").asText());
            boolean exact = intent
                    && same(e, "counterparty", r.counterparty()) && same(e, "amount", r.amount())
                    && same(e, "purpose", r.purpose()) && same(e, "dateFrom", r.dateFrom())
                    && same(e, "dateTo", r.dateTo()) && same(e, "documentRef", r.documentRef());
            intentOk += intent ? 1 : 0;
            exactOk += exact ? 1 : 0;
            if (!exact) {
                System.out.println("[nlu-eval] расхождение: «" + c.get("text").asText() + "» → " + r);
            }
        }
        System.out.printf("[nlu-eval] FallbackParser без LLM: фраз %d, интент %d/%d (%.0f%%), все слоты %d/%d (%.0f%%)%n",
                lines.size(), intentOk, lines.size(), 100.0 * intentOk / Math.max(1, lines.size()),
                exactOk, lines.size(), 100.0 * exactOk / Math.max(1, lines.size()));
        assertThat(lines).isNotNull();
    }

    private static boolean same(JsonNode expected, String field, String actual) {
        JsonNode v = expected.get(field);
        String exp = v == null || v.isNull() ? null : v.asText();
        return Objects.equals(exp, actual);
    }
}
