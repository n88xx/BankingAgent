package by.hack.agent.nlu;

import by.hack.agent.bank.dto.CounterpartyDto;

import java.util.List;

/** Результат CounterpartyResolver: найден ровно один / не найден (с подсказками) / несколько кандидатов. */
public sealed interface CounterpartyMatch {

    record Found(CounterpartyDto counterparty) implements CounterpartyMatch {}

    /** candidates — до 5 контрагентов из справочника для подсказок пользователю (пусто, если справочник пуст). */
    record NotFound(String query, List<CounterpartyDto> candidates) implements CounterpartyMatch {}

    record Ambiguous(String query, List<CounterpartyDto> options) implements CounterpartyMatch {}
}
