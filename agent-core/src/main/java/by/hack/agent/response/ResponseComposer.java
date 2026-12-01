package by.hack.agent.response;

import by.hack.agent.bank.dto.CounterpartyDto;
import by.hack.agent.bank.dto.DocumentDto;
import by.hack.agent.draft.DraftState;
import by.hack.agent.draft.PaymentDraft;
import by.hack.agent.execution.ExecutionContext;
import by.hack.agent.execution.StepStatus;
import by.hack.agent.execution.StepView;
import by.hack.agent.nlu.Intent;
import by.hack.agent.response.AgentResponse.DraftView;
import by.hack.agent.response.AgentResponse.FactView;
import by.hack.agent.response.AgentResponse.Kind;
import by.hack.agent.trace.Trace;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import static by.hack.agent.bank.PaydocAttr.*;

/**
 * Шаблонные ответы без LLM (день 1). Текст строится только из трассы и результатов шагов, поэтому
 * не содержит утверждений без источника. Формулировки: «черновик», «принят банком», «исполнен»;
 * никогда «деньги переведены» (красная линия 4). Ошибка = что случилось + что не сделано + что дальше.
 */
@Component
public class ResponseComposer {

    static final String EXAMPLE = "Повтори последний платёж астра";

    public AgentResponse compose(ExecutionContext ctx, long confirmationTimeoutSeconds) {
        return switch (ctx.outcome()) {
            case WAITING_CONFIRMATION -> build(ctx, Kind.DRAFT, draftReply(ctx, confirmationTimeoutSeconds));
            case COMPLETED -> build(ctx, Kind.RESULT, completedReply(ctx));
            case CANCELLED -> build(ctx, Kind.RESULT, cancelledReply(ctx));
            case EMPTY -> build(ctx, Kind.CLARIFICATION, ctx.message());
            case FAILED -> build(ctx, Kind.ERROR, failedReply(ctx));
            case NOT_STARTED -> build(ctx, Kind.ERROR, "План не был запущен. Повторите запрос.");
        };
    }

    /** Ответ на 404/409 при подтверждении: текст ошибки + текущее состояние плана и черновика. */
    public AgentResponse confirmationError(ExecutionContext ctx, String message) {
        if (ctx == null) {
            return AgentResponse.simple(Kind.ERROR, message, List.of(EXAMPLE));
        }
        return build(ctx, Kind.ERROR, message);
    }

    /** «Почему?» — объяснение из трассы последнего плана: шаги, факты с источниками, допущения, пробелы. */
    public AgentResponse explain(ExecutionContext ctx) {
        if (ctx == null) {
            return AgentResponse.simple(Kind.ANSWER,
                    "В этой сессии я ещё ничего не делал, объяснять пока нечего.", List.of(EXAMPLE));
        }
        Trace t = ctx.trace();
        StringBuilder sb = new StringBuilder("Вот что я сделал и на чём основывался.\nШаги:");
        List<StepView> steps = ctx.steps();
        for (int i = 0; i < steps.size(); i++) {
            sb.append("\n").append(i + 1).append(". ").append(steps.get(i).title()).append(" — ")
                    .append(statusText(steps.get(i).status()));
        }
        if (!t.facts().isEmpty()) {
            sb.append("\nФакты (из ответов банка):");
            t.facts().forEach(f -> sb.append("\n• ").append(f.text()).append(" [").append(f.source()).append("]"));
        }
        if (!t.assumptions().isEmpty()) {
            sb.append("\nДопущения (решил я, проверьте):");
            t.assumptions().forEach(a -> sb.append("\n• ").append(a));
        }
        if (!t.gaps().isEmpty()) {
            sb.append("\nЧего я не знаю:");
            t.gaps().forEach(g -> sb.append("\n• ").append(g));
        }
        return build(ctx, Kind.ANSWER, sb.toString());
    }

    public AgentResponse unsupported(Intent intent) {
        String reply = intent == Intent.UNKNOWN
                ? "Не понял запрос. Сейчас я умею повторять платежи контрагентам, например: «повтори последний платёж астра»."
                : "Этого я пока не умею. Сейчас я умею повторять платежи контрагентам, например: «повтори последний платёж астра».";
        return AgentResponse.simple(Kind.CLARIFICATION, reply, List.of(EXAMPLE));
    }

    /** Сообщение не понято (или «да, но…»), а черновик ждёт: ничего не подписываем, объясняем, как подтвердить. */
    public AgentResponse pendingDraftHint(ExecutionContext ctx, long timeoutSeconds) {
        String reply = "Черновик платежа ждёт подтверждения, в банк пока ничего не отправлено. "
                + "Чтобы отправить его без изменений, нажмите «Подписать и отправить» или напишите отдельным сообщением «да». "
                + "Чтобы отменить — «нет». Менять реквизиты в черновике я пока не умею: отмените его и сформулируйте запрос заново.";
        return build(ctx, Kind.CLARIFICATION, reply);
    }

    public AgentResponse nothingToConfirm(Intent intent) {
        String reply = intent == Intent.CONFIRM
                ? "Нет черновика, который ждёт подтверждения. В банк ничего не отправлено."
                : "Нет операции, которую можно отменить. В банк ничего не отправлено.";
        return AgentResponse.simple(Kind.ANSWER, reply, List.of(EXAMPLE));
    }

    public AgentResponse internalError() {
        return AgentResponse.simple(Kind.ERROR,
                "Внутренняя ошибка агента: запрос не обработан. В банк ничего не отправлено. Попробуйте ещё раз.",
                List.of(EXAMPLE));
    }

    public AgentResponse badRequest(String message) {
        return AgentResponse.simple(Kind.ERROR, message, List.of());
    }

    // ------------------------------------------------------------------ тексты

    private static String draftReply(ExecutionContext ctx, long timeoutSeconds) {
        CounterpartyDto cp = ctx.counterparty();
        DocumentDto last = ctx.lastDocument();
        PaymentDraft draft = ctx.draft();
        // первая фраза — формулировка из ТЗ п. 5.1.6
        StringBuilder sb = new StringBuilder("Черновик платежа подготовлен. Подтвердите отправку. ")
                .append("Основа — последний платёж ").append(cp.name()).append(" от ")
                .append(nvl(last.attribute(DOC_DATE))).append(" на ").append(nvl(last.attribute(AMOUNT)))
                .append(" BYN. Проверьте реквизиты: сумма ").append(nvl(draft.value(AMOUNT)))
                .append(" BYN, получатель ").append(nvl(draft.value(CONTRAGENT)))
                .append(", назначение «").append(nvl(draft.value(PAYMENT_PURPOSE)))
                .append("». Черновик действует ").append(timeoutSeconds).append(" с.");
        if (!ctx.trace().gaps().isEmpty()) {
            sb.append(" Обратите внимание: ").append(String.join("; ", ctx.trace().gaps())).append('.');
        }
        return sb.toString();
    }

    private static String completedReply(ExecutionContext ctx) {
        DocumentDto signed = ctx.signedDocument();
        String number = signed == null ? null : signed.attribute(DOC_NUMBER);
        return "Документ № " + nvl(number) + " принят банком. Это ещё не означает исполнение: "
                + "дальше его проверит банк, статус можно уточнить.";
    }

    private static String cancelledReply(ExecutionContext ctx) {
        PaymentDraft draft = ctx.draft();
        if (draft != null && draft.state() == DraftState.EXPIRED) {
            return "Время на подтверждение истекло, черновик аннулирован. В банк ничего не отправлено. "
                    + "Повторите запрос, чтобы подготовить новый черновик.";
        }
        return "Операция отменена, в банк ничего не отправлено.";
    }

    private static String failedReply(ExecutionContext ctx) {
        String step = ctx.steps().stream().filter(s -> s.status() == StepStatus.FAILED)
                .map(StepView::title).findFirst().orElse("?");
        String what = ctx.message() == null ? "" : " " + ctx.message().replaceAll("[.\\s]+$", "") + ".";
        if (ctx.writeOutcomeUnknown() != null) {
            // красная линия 3: не утверждаем ни «отправлено», ни «не отправлено»
            String doc = ctx.createdDocumentId() == null ? "" : " (документ id=" + ctx.createdDocumentId() + ")";
            return "Банк не подтвердил результат шага «" + ctx.writeOutcomeUnknown() + "»" + doc
                    + ": ответ не пришёл или пришёл с ошибкой сервера. Результат неизвестен — банк мог выполнить операцию. "
                    + "Не отправляйте платёж повторно, чтобы не создать дубль: сначала проверьте статус документа в банке.";
        }
        if (ctx.createdDocumentId() != null) {
            return "Не удалось выполнить шаг «" + step + "»." + what
                    + " Документ id=" + ctx.createdDocumentId() + " создан в банке, но не подписан и не отправлен. "
                    + "Можно повторить попытку позже или проверить документ в списке.";
        }
        return "Не удалось выполнить шаг «" + step + "»." + what
                + " В банк ничего не отправлено. Попробуйте повторить запрос чуть позже.";
    }

    private static String statusText(StepStatus s) {
        return switch (s) {
            case DONE -> "выполнен";
            case WAITING -> "ждёт вашего подтверждения";
            case FAILED -> "не выполнен";
            case SKIPPED -> "пропущен";
            case RUNNING -> "выполняется";
            case PENDING -> "ещё не начат";
        };
    }

    // ------------------------------------------------------------------ сборка

    private static AgentResponse build(ExecutionContext ctx, Kind kind, String reply) {
        Trace t = ctx.trace();
        List<String> suggestions = kind == Kind.RESULT ? new ArrayList<>() : new ArrayList<>(ctx.suggestions());
        // при неизвестном результате записи не подсказываем «повтори платёж»: это путь к дублю
        if (kind == Kind.ERROR && suggestions.isEmpty() && ctx.writeOutcomeUnknown() == null) {
            suggestions.add(EXAMPLE);
        }
        return new AgentResponse(
                reply,
                kind,
                List.copyOf(ctx.steps()),
                draftView(ctx.draft()),
                t.facts().stream().map(f -> new FactView(f.text(), f.source())).toList(),
                List.copyOf(t.assumptions()),
                List.copyOf(t.gaps()),
                List.copyOf(suggestions));
    }

    static DraftView draftView(PaymentDraft d) {
        if (d == null) {
            return null;
        }
        return new DraftView(d.id(), d.hash(), d.state().name(),
                d.expiresAt() == null ? null : d.expiresAt().toString(), d.fields());
    }

    private static String nvl(String s) {
        return Objects.requireNonNullElse(s, "—");
    }
}
