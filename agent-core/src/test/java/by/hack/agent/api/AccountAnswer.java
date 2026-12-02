package by.hack.agent.api;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * Решение 02.12: перед черновиком агент всегда спрашивает «с какого счёта платить?». Тестам, которые проверяют
 * не сам вопрос, а то, что идёт после, этот хелпер отвечает на него настоящим сообщением в чат («первый») —
 * вопрос, аудит и слияние уточнения проходят по боевому пути.
 */
final class AccountAnswer {

    static final String QUESTION = "С какого счёта платить?";

    @FunctionalInterface
    interface Send {
        JsonNode send(String text) throws Exception;
    }

    private AccountAnswer() {
    }

    static boolean isAccountQuestion(JsonNode r) {
        return r != null && r.has("reply") && r.get("reply").asText().contains(QUESTION);
    }

    /** Если агент спросил счёт — ответить «первый» и вернуть ответ на это сообщение. */
    static JsonNode auto(JsonNode first, Send send) throws Exception {
        return isAccountQuestion(first) ? send.send("первый") : first;
    }
}
