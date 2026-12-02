package by.hack.agent.session;

import by.hack.agent.nlu.ParsedRequest;

import java.util.List;

/**
 * Уточнение, на которое агент ждёт ответа (DAY2 J1.8): интент и уже известные слоты, чего не хватает и почему.
 * Следующее сообщение без нового интента сливается с request; новый интент, «нет» / «отмена» его сбрасывают.
 *
 * @param request      запрос с уже известными слотами (неверные слоты обнулены — их ждём заново)
 * @param missing      слоты контракта E, которых не хватает или которые неверны («payerAccount» — выбор счёта)
 * @param reason       почему спросили (тот же текст, что в Trace.clarificationReason)
 * @param payerOptions варианты счёта плательщика, если спросили «с какого счёта платить?»
 */
public record PendingClarification(ParsedRequest request, List<String> missing, String reason, List<String> payerOptions) {

    public PendingClarification {
        missing = List.copyOf(missing);
        payerOptions = List.copyOf(payerOptions);
    }
}
