package by.hack.agent.nlu;

/**
 * Результат разбора запроса, контракт E (CLAUDE.md 9.1). Одна и та же форма у LLM и у FallbackParser.
 *
 * Все слоты — строки как в тексте пользователя (counterparty без нормализации, amount с минусом,
 * даты YYYY-MM-DD) или null, если в тексте их нет. Проверяет и приводит типы код (SlotValidator), не парсер.
 */
public record ParsedRequest(
        Intent intent,
        String counterparty,
        String amount,
        String purpose,
        String dateFrom,
        String dateTo,
        String documentRef) {

    public ParsedRequest {
        if (intent == null) {
            intent = Intent.UNKNOWN;
        }
    }

    public static ParsedRequest of(Intent intent) {
        return new ParsedRequest(intent, null, null, null, null, null, null);
    }
}
