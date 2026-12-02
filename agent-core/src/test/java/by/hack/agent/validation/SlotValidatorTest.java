package by.hack.agent.validation;

import by.hack.agent.nlu.Intent;
import by.hack.agent.nlu.ParsedRequest;
import by.hack.agent.validation.SlotValidator.SlotProblem;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class SlotValidatorTest {

    private final SlotValidator validator = new SlotValidator();

    private static ParsedRequest repeat(String counterparty, String amount) {
        return new ParsedRequest(Intent.REPEAT_PAYMENT, counterparty, amount, null, null, null, null);
    }

    private static ParsedRequest find(String dateFrom, String dateTo) {
        return new ParsedRequest(Intent.FIND_PAYMENT, "астре", null, null, dateFrom, dateTo, null);
    }

    private static List<String> slots(List<SlotProblem> problems) {
        return problems.stream().map(SlotProblem::slot).toList();
    }

    @Test
    void cleanRepeatRequestHasNoProblems() {
        assertThat(validator.validate(repeat("астре", null))).isEmpty();
        assertThat(validator.validate(repeat(null, null))).isEmpty();
    }

    @Test
    void positiveAmountIsUnsupportedForRepeat() {
        List<SlotProblem> problems = validator.validate(repeat("астре", "300"));
        assertThat(slots(problems)).containsExactly("amount");
        assertThat(problems.get(0).problem()).contains("прежней суммой").contains("300");
    }

    @Test
    void positiveAmountIsFineForOtherIntents() {
        assertThat(validator.validate(new ParsedRequest(Intent.CREATE_PAYMENT, "астре", "300.50",
                null, null, null, null))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"-500", "0", "0.00", "1.001"})
    void malformedAmountIsFormatProblem(String amount) {
        List<SlotProblem> problems = validator.validate(repeat("астре", amount));
        assertThat(slots(problems)).containsExactly("amount");
        // проблема формата, а не «повтор не поддерживает сумму»
        assertThat(problems.get(0).problem()).doesNotContain("прежней суммой");
    }

    @ParameterizedTest
    @ValueSource(strings = {"abc", "1,5", ""})
    void nonNumericAmountIsFormatProblemOutsideRepeat(String amount) {
        List<SlotProblem> problems = validator.validate(new ParsedRequest(Intent.CREATE_PAYMENT, "астре", amount,
                null, null, null, null));
        assertThat(slots(problems)).containsExactly("amount");
        assertThat(problems.get(0).problem()).contains("не похожа на число");
    }

    /** R2: для повтора «на триста», «другую сумму», «1500, 500» — просьба сменить сумму, ответ общий. */
    @ParameterizedTest
    @ValueSource(strings = {"триста", "другую сумму", "1500, 500", "2 тысячи"})
    void nonNumericAmountIsUnsupportedForRepeat(String amount) {
        List<SlotProblem> problems = validator.validate(repeat("астре", amount));
        assertThat(slots(problems)).containsExactly("amount");
        assertThat(problems.get(0).problem()).contains("прежней суммой").contains("«" + amount + "»")
                .doesNotContain("не похожа на число");
    }

    @Test
    void blankAmountForRepeatAsksAboutOtherAmount() {
        List<SlotProblem> problems = validator.validate(repeat("астре", " "));
        assertThat(slots(problems)).containsExactly("amount");
        assertThat(problems.get(0).problem()).contains("прежней суммой").contains("другую сумму");
    }

    @Test
    void badDateIsProblem() {
        assertThat(slots(validator.validate(find("2026-13-01", null)))).containsExactly("dateFrom");
        assertThat(slots(validator.validate(find(null, "01.11.2026")))).containsExactly("dateTo");
    }

    @Test
    void dateFromAfterDateToIsProblem() {
        List<SlotProblem> problems = validator.validate(find("2026-11-30", "2026-11-01"));
        assertThat(slots(problems)).containsExactly("dateFrom");
        assertThat(problems.get(0).problem()).contains("позже");
        assertThat(validator.validate(find("2026-11-01", "2026-11-30"))).isEmpty();
    }

    @Test
    void tooLongCounterpartyIsProblem() {
        String longName = "а".repeat(SlotValidator.MAX_COUNTERPARTY_LENGTH + 1);
        assertThat(slots(validator.validate(repeat(longName, null)))).containsExactly("counterparty");
        assertThat(validator.validate(repeat("а".repeat(SlotValidator.MAX_COUNTERPARTY_LENGTH), null))).isEmpty();
    }

    @Test
    void repeatRejectsPeriodAndDocumentRef() {
        assertThat(slots(validator.validate(new ParsedRequest(Intent.REPEAT_PAYMENT, "астре", null, null,
                "2026-11-01", null, null)))).containsExactly("dateFrom");
        assertThat(slots(validator.validate(new ParsedRequest(Intent.REPEAT_PAYMENT, "астре", null, null,
                null, null, "2026111")))).containsExactly("documentRef");
    }

    /** R4: правила формата одинаковы для всех интентов со слотами, а не только для повтора. */
    @ParameterizedTest
    @EnumSource(value = Intent.class, names = {"CREATE_PAYMENT", "FIND_PAYMENT", "FORECAST", "BALANCE", "STATUS_CHECK"})
    void formatRulesApplyToEveryIntent(Intent intent) {
        List<SlotProblem> negative = validator.validate(new ParsedRequest(intent, "астре", "-500", null, null, null, null));
        assertThat(slots(negative)).containsExactly("amount");
        assertThat(negative.get(0).problem()).contains("больше нуля");

        assertThat(validator.validate(new ParsedRequest(intent, null, "10.005", null, null, null, null)).get(0).problem())
                .contains("двух знаков");
        assertThat(validator.validate(new ParsedRequest(intent, null, "триста", null, null, null, null)).get(0).problem())
                .contains("не похожа на число");
        assertThat(slots(validator.validate(new ParsedRequest(intent, null, null, null, "2026-02-30", null, null))))
                .containsExactly("dateFrom");
        assertThat(slots(validator.validate(new ParsedRequest(intent, null, null, null, "2026-11-30", "2026-11-01", null))))
                .containsExactly("dateFrom");
        assertThat(slots(validator.validate(new ParsedRequest(intent,
                "а".repeat(SlotValidator.MAX_COUNTERPARTY_LENGTH + 1), null, null, null, null, null))))
                .containsExactly("counterparty");
    }

    /** R4: ограничения повтора (прежняя сумма, назначение, выбор по дате/номеру) к другим интентам не применяются. */
    @ParameterizedTest
    @EnumSource(value = Intent.class, names = {"CREATE_PAYMENT", "FIND_PAYMENT", "FORECAST", "BALANCE", "STATUS_CHECK"})
    void repeatRestrictionsDoNotApplyToOtherIntents(Intent intent) {
        assertThat(validator.validate(new ParsedRequest(intent, "астре", "300", "за товар",
                "2026-11-01", "2026-11-30", "2026111"))).isEmpty();
    }

    /** R4: при ошибке формата ограничения повтора не добавляются поверх (одна понятная причина). */
    @Test
    void negativeAmountForCreateIsOnlyFormatProblem() {
        List<SlotProblem> problems = validator.validate(new ParsedRequest(Intent.CREATE_PAYMENT, "астре", "-500",
                null, null, null, null));
        assertThat(problems).hasSize(1);
        assertThat(problems.get(0).problem()).contains("больше нуля").contains("-500").doesNotContain("прежней суммой");
    }
}
