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
