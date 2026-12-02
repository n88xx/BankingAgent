package by.hack.agent.nlu;

import by.hack.agent.bank.dto.CounterpartyDto;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class CounterpartyResolverTest {

    private static final CounterpartyDto ASTRA = cp("cp-1", "ООО \"АСТРА\"", "191111111");
    private static final CounterpartyDto BELTECH = cp("cp-2", "УП Белтехсервис", "192222222");
    private static final CounterpartyDto ASTRA_PLUS = cp("cp-3", "ООО «Астра-Плюс»", "193333333");

    private final FallbackParser parser = new FallbackParser();
    private final CounterpartyResolver resolver = new CounterpartyResolver();

    private static CounterpartyDto cp(String id, String name, String unp) {
        return new CounterpartyDto(id, name, unp, "BY20BPSB30120000000000000000", "ОАО \"БПС-Сбербанк\"", "BPSBBY2X");
    }

    /** Сценарий DAY1: «повтори последний платёж астре» → ООО АСТРА. */
    @Test
    void repeatLastPaymentToAstraFindsAstra() {
        String query = parser.parse("повтори последний платёж астре").counterparty();
        assertThat(resolver.resolve(query, List.of(ASTRA, BELTECH)))
                .isEqualTo(new CounterpartyMatch.Found(ASTRA));
    }

    /** Сценарий DAY1: «повтори платёж ромашке» → NotFound, с подсказками из справочника. */
    @Test
    void unknownCounterpartyIsNotFoundWithCandidates() {
        String query = parser.parse("повтори платёж ромашке").counterparty();
        CounterpartyMatch match = resolver.resolve(query, List.of(ASTRA, BELTECH));
        assertThat(match).isInstanceOf(CounterpartyMatch.NotFound.class);
        CounterpartyMatch.NotFound nf = (CounterpartyMatch.NotFound) match;
        assertThat(nf.query()).isEqualTo("ромашке");
        assertThat(nf.candidates()).containsExactlyInAnyOrder(ASTRA, BELTECH);
    }

    @ParameterizedTest
    @ValueSource(strings = {"астра", "Астре", "астру", "астрой", "АСТРЫ", "ООО Астра", "«Астра»"})
    void caseFormsOfAstra(String query) {
        assertThat(resolver.resolve(query, List.of(ASTRA, BELTECH))).isEqualTo(new CounterpartyMatch.Found(ASTRA));
    }

    @ParameterizedTest
    @ValueSource(strings = {"Белтехсервису", "белтехсервис", "белтехсервиса", "УП «Белтехсервис»", "белтех"})
    void caseFormsOfBeltech(String query) {
        assertThat(resolver.resolve(query, List.of(ASTRA, BELTECH))).isEqualTo(new CounterpartyMatch.Found(BELTECH));
    }

    @Test
    void yoIsNormalized() {
        CounterpartyDto star = cp("cp-4", "ЧУП «Звёздочка»", "194444444");
        assertThat(resolver.resolve("звездочке", List.of(star, ASTRA)))
                .isEqualTo(new CounterpartyMatch.Found(star));
    }

    @Test
    void exactMatchWinsOverLongerName() {
        assertThat(resolver.resolve("астре", List.of(ASTRA, ASTRA_PLUS, BELTECH)))
                .isEqualTo(new CounterpartyMatch.Found(ASTRA));
    }

    @Test
    void partialMatchOfSeveralIsAmbiguous() {
        CounterpartyDto astraService = cp("cp-5", "ООО Астра Сервис", "195555555");
        CounterpartyMatch match = resolver.resolve("астр", List.of(ASTRA_PLUS, astraService, BELTECH));
        assertThat(match).isInstanceOf(CounterpartyMatch.Ambiguous.class);
        assertThat(((CounterpartyMatch.Ambiguous) match).options()).containsExactly(ASTRA_PLUS, astraService);
    }

    /** Ревью, п.8: подстрока внутри слова и короткие имена не дают ложных совпадений. */
    @Test
    void noFalseMatchesInsideWordsOrOnShortNames() {
        CounterpartyDto piastr = cp("cp-6", "ООО Пиастр", "196666666");
        CounterpartyDto li = cp("cp-7", "ИП Ли", "197777777");
        assertThat(resolver.resolve("астре", List.of(piastr, BELTECH))).isInstanceOf(CounterpartyMatch.NotFound.class);
        assertThat(resolver.resolve("литр", List.of(li))).isInstanceOf(CounterpartyMatch.NotFound.class);
        assertThat(resolver.resolve("калина", List.of(li))).isInstanceOf(CounterpartyMatch.NotFound.class);
        assertThat(resolver.resolve("ли", List.of(li, BELTECH))).isInstanceOf(CounterpartyMatch.NotFound.class); // < 3 букв
        assertThat(resolver.resolve("ИП Ли", List.of(li, BELTECH))).isInstanceOf(CounterpartyMatch.NotFound.class);
        assertThat(resolver.resolve("пиастру", List.of(piastr, ASTRA))).isEqualTo(new CounterpartyMatch.Found(piastr));
    }

    /** R2: лишнее число в запросе — не молчаливое совпадение («астре 300» ≠ «ООО АСТРА»). */
    @ParameterizedTest
    @ValueSource(strings = {"астре 300", "300 астре", "астра 1500.50", "астре -500", "ООО Астра 2"})
    void extraNumberInQueryIsNotFound(String query) {
        assertThat(resolver.resolve(query, List.of(ASTRA, BELTECH))).isInstanceOf(CounterpartyMatch.NotFound.class);
    }

    @Test
    void extraLetterWordsStillMatch() {
        assertThat(resolver.resolve("астра сервис", List.of(ASTRA, BELTECH))).isEqualTo(new CounterpartyMatch.Found(ASTRA));
        assertThat(resolver.resolve("астре пожалуйста", List.of(ASTRA, BELTECH))).isEqualTo(new CounterpartyMatch.Found(ASTRA));
    }

    /** Ревью R2, п.2: лишние слова про сумму или её изменение — не молчаливое совпадение. */
    @ParameterizedTest
    @ValueSource(strings = {"астре на триста", "астре на другую сумму", "астре триста", "астра на сумму",
            "астре двести рублей", "астре на иную", "астре две тысячи", "астре больше", "астре на половину",
            "астре пятьсот byn", "астре на сто", "астре ноль", "астре нуля", "астре ½", "астре 1½"})
    void extraAmountWordsAreNotFound(String query) {
        assertThat(resolver.resolve(query, List.of(ASTRA, BELTECH))).isInstanceOf(CounterpartyMatch.NotFound.class);
    }

    /** Слова-числительные, которые есть в самом названии, совпадению не мешают. */
    @Test
    void amountWordsInsideNameStillMatch() {
        CounterpartyDto threeWhales = cp("cp-10", "ООО «Три кита»", "190000001");
        assertThat(resolver.resolve("три кита", List.of(threeWhales, ASTRA)))
                .isEqualTo(new CounterpartyMatch.Found(threeWhales));
    }

    @Test
    void unpWithSpacesIsExactMatch() {
        assertThat(resolver.resolve("191 111 111", List.of(ASTRA, BELTECH))).isEqualTo(new CounterpartyMatch.Found(ASTRA));
        assertThat(resolver.resolve("192" + (char) 0x202F + "222" + (char) 0x202F + "222", List.of(ASTRA, BELTECH)))
                .isEqualTo(new CounterpartyMatch.Found(BELTECH));
    }

    /** Число, которое есть в названии, совпадает только точно. */
    @Test
    void numbersInNameMatchExactly() {
        CounterpartyDto alfa2000 = cp("cp-8", "ООО «Альфа 2000»", "198888888");
        CounterpartyDto energo = cp("cp-9", "Минск-Энерго 2", "199999990");
        assertThat(resolver.resolve("альфа 2000", List.of(alfa2000, ASTRA))).isEqualTo(new CounterpartyMatch.Found(alfa2000));
        assertThat(resolver.resolve("альфе", List.of(alfa2000, ASTRA))).isEqualTo(new CounterpartyMatch.Found(alfa2000));
        assertThat(resolver.resolve("альфа 3000", List.of(alfa2000, ASTRA))).isInstanceOf(CounterpartyMatch.NotFound.class);
        assertThat(resolver.resolve("альфа 200", List.of(alfa2000, ASTRA))).isInstanceOf(CounterpartyMatch.NotFound.class);
        assertThat(resolver.resolve("минск энерго 2", List.of(energo, ASTRA))).isEqualTo(new CounterpartyMatch.Found(energo));
        assertThat(resolver.resolve("минск энерго 2 300", List.of(energo, ASTRA))).isInstanceOf(CounterpartyMatch.NotFound.class);
    }

    /** Сквозной R2: разбор + поиск. Сумма вырезана, получатель найден, а сумму дальше отклонит SlotValidator. */
    @Test
    void bareAmountIsCutBeforeResolving() {
        ParsedRequest r = parser.parse("повтори платёж астре 300");
        assertThat(r.amount()).isEqualTo("300");
        assertThat(resolver.resolve(r.counterparty(), List.of(ASTRA, BELTECH))).isEqualTo(new CounterpartyMatch.Found(ASTRA));
    }

    @Test
    void unpIsExactMatch() {
        assertThat(resolver.resolve("192222222", List.of(ASTRA, BELTECH))).isEqualTo(new CounterpartyMatch.Found(BELTECH));
        assertThat(resolver.resolve("199999999", List.of(ASTRA, BELTECH))).isInstanceOf(CounterpartyMatch.NotFound.class);
    }

    @Test
    void emptyOrTooShortQueryIsNotFound() {
        assertThat(resolver.resolve(null, List.of(ASTRA))).isInstanceOf(CounterpartyMatch.NotFound.class);
        assertThat(resolver.resolve("ООО", List.of(ASTRA))).isInstanceOf(CounterpartyMatch.NotFound.class);
        assertThat(resolver.resolve("ас", List.of(ASTRA))).isInstanceOf(CounterpartyMatch.NotFound.class);
        assertThat(resolver.resolve("астра", List.of()))
                .isEqualTo(new CounterpartyMatch.NotFound("астра", List.of()));
    }

    @Test
    void normalizeStripsFormsQuotesAndEndings() {
        assertThat(CounterpartyResolver.normalize("ООО \"АСТРА\"")).isEqualTo("астр");
        assertThat(CounterpartyResolver.normalize("УП «Белтехсервис»")).isEqualTo("белтехсервис");
        assertThat(CounterpartyResolver.normalize("астре")).isEqualTo("астр");
        assertThat(CounterpartyResolver.normalize("Минск-Энерго 2")).isEqualTo("минск энерг 2");
    }
}
