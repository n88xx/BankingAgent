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
import by.hack.agent.validation.SlotValidator;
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
    /** Что агент умеет — для ответа на непонятный или неподдерживаемый запрос. */
    static final String CAPABILITIES = "Я умею: найти платёж («найди последний платёж астра»), повторить его "
            + "(«повтори последний платёж астра»), подготовить черновик нового платежа («сделай черновик платежа астре "
            + "на 500, оплата по договору»), показать остаток, спрогнозировать, хватит ли денег до конца месяца, "
            + "и сказать, что с отправленным документом.";
    /** Подсказки к ответу «не понял»: по одной на основные операции. */
    static final List<String> CAPABILITY_EXAMPLES = List.of(EXAMPLE, "Сделай черновик платежа астре",
            "Какой у меня остаток?", "Хватит денег до конца месяца?");

    /** Начало ответа, если черновик истёк, а пользователю об этом ещё не сказали (R3.5). */
    public static final String EXPIRED_NOTE = "Время на подтверждение прежнего черновика истекло, он аннулирован, "
            + "в банк ничего не отправлено.";

    /**
     * Хвост ответа, когда в сессии остался черновик, ожидающий подтверждения (R3). Называет получателя и сумму,
     * чтобы пользователь, думающий о другом платеже, не нажал кнопку по ошибке.
     */
    static String pendingNote(ExecutionContext pending) {
        PaymentDraft d = pending.draft();
        return "Прежний черновик платежа (получатель " + nvl(d.value(CONTRAGENT)) + ", сумма " + nvl(d.value(AMOUNT))
                + " BYN) по-прежнему ждёт подтверждения, в банк ничего не отправлено. "
                + "Чтобы отправить его без изменений, нажмите «Подписать и отправить» или напишите отдельным сообщением «да»; "
                + "чтобы отменить — «нет».";
    }

    public AgentResponse compose(ExecutionContext ctx, long confirmationTimeoutSeconds) {
        return switch (ctx.outcome()) {
            case WAITING_CONFIRMATION -> build(ctx, Kind.DRAFT, draftReply(ctx, confirmationTimeoutSeconds));
            case COMPLETED -> ctx.signedDocument() == null && ctx.answer() != null
                    ? build(ctx, Kind.ANSWER, ctx.answer())
                    : build(ctx, Kind.RESULT, completedReply(ctx));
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
        return explain(ctx, null);
    }

    /**
     * «Почему?» по контексту последнего ответа. pending — контекст висящего черновика (или null): если объясняем
     * другой ответ (уточнение до вызовов банка), ответ всё равно несёт черновик, чтобы UI не убрал карточку.
     */
    public AgentResponse explain(ExecutionContext ctx, ExecutionContext pending) {
        if (ctx == null) {
            return AgentResponse.simple(Kind.ANSWER,
                    "В этой сессии я ещё ничего не делал, объяснять пока нечего.", List.of(EXAMPLE));
        }
        Trace t = ctx.trace();
        StringBuilder sb = new StringBuilder("Вот что я сделал и на чём основывался.");
        if (t.clarificationReason() != null) {
            sb.append("\nПочему я переспросил: ").append(t.clarificationReason());
        }
        if (t.failureReason() != null) {
            sb.append("\nПочему не получилось: ").append(t.failureReason());
        }
        List<StepView> steps = ctx.steps();
        if (steps.isEmpty()) {
            sb.append("\nВ банк я не обращался: сначала нужен ваш ответ.");
        } else {
            sb.append("\nШаги:");
        }
        for (int i = 0; i < steps.size(); i++) {
            sb.append("\n").append(i + 1).append(". ").append(steps.get(i).title()).append(" — ")
                    .append(statusText(steps.get(i).status()));
            String detail = stepDetail(t, steps.get(i));
            if (detail != null) {
                sb.append(" (").append(detail).append(")");
            }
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
            sb.append("\nЧего я не знаю и как это влияет на вывод:");
            t.gaps().forEach(g -> sb.append("\n• ").append(g));
        }
        if (pending != null && pending != ctx) {
            AgentResponse base = build(pending, Kind.ANSWER, sb.toString());
            return new AgentResponse(sb.toString(), Kind.ANSWER, base.plan(), base.draft(),
                    t.facts().stream().map(f -> new FactView(f.text(), f.source())).toList(),
                    List.copyOf(t.assumptions()), List.copyOf(t.gaps()), List.of());
        }
        return build(ctx, Kind.ANSWER, sb.toString());
    }

    /** Пояснение к шагу из трассы (почему не выполнен / пропущен), если оно есть. */
    private static String stepDetail(Trace t, StepView step) {
        if (step.status() != StepStatus.FAILED && step.status() != StepStatus.SKIPPED) {
            return null;
        }
        for (int i = t.steps().size() - 1; i >= 0; i--) {
            Trace.TraceStep s = t.steps().get(i);
            if (s.title().equals(step.title()) && s.detail() != null) {
                return s.detail().replaceAll("[.\\s]+$", "");
            }
        }
        return null;
    }

    /**
     * Не хватает обязательных слотов (DAY2 J1.8): спрашиваем всё недостающее сразу, известное повторяем —
     * пользователь видит, что контекст сохранён. В банк не обращались.
     */
    public AgentResponse missingSlots(by.hack.agent.nlu.ParsedRequest request, List<SlotValidator.SlotProblem> missing,
                                      ExecutionContext pending) {
        StringBuilder sb = new StringBuilder("Чтобы подготовить платёж, уточните: ");
        sb.append(String.join(", ", missing.stream().map(SlotValidator.SlotProblem::problem).toList())).append('.');
        List<String> known = new ArrayList<>();
        if (request.counterparty() != null) {
            known.add("получатель «" + request.counterparty() + "»");
        }
        if (request.amount() != null) {
            known.add("сумма " + request.amount() + " BYN");
        }
        if (request.purpose() != null) {
            known.add("назначение «" + request.purpose() + "»");
        }
        if (!known.isEmpty()) {
            sb.append(" Уже знаю: ").append(String.join(", ", known)).append('.');
        }
        sb.append(" Например: «5000 астре, оплата по договору». Черновик пока не создан, в банк ничего не отправлено.");
        if (pending != null) {
            sb.append(' ').append(pendingNote(pending));
            return buildWithoutSuggestions(pending, Kind.CLARIFICATION, sb.toString());
        }
        return AgentResponse.simple(Kind.CLARIFICATION, sb.toString(), List.of("5000 астре, оплата по договору"));
    }

    /** «нет» в ответ на уточнение без черновика: запрос отменён, ничего не делаем. */
    public AgentResponse clarificationCancelled() {
        return AgentResponse.simple(Kind.ANSWER, "Хорошо, запрос отменён. В банк ничего не отправлено.", List.of(EXAMPLE));
    }

    public AgentResponse unsupported(Intent intent) {
        return unsupported(intent, null);
    }

    /**
     * Неподдерживаемый запрос. pending — контекст плана с черновиком, который ждёт подтверждения (или null):
     * тогда ответ несёт этот черновик и план, чтобы UI не убрал карточку и кнопки, а текст говорит, что он жив.
     */
    public AgentResponse unsupported(Intent intent, ExecutionContext pending) {
        if (pending != null) {
            String head = intent == Intent.UNKNOWN ? "Не понял запрос, он не выполнен. " : "Этого я пока не умею, запрос не выполнен. ";
            return buildWithoutSuggestions(pending, Kind.CLARIFICATION, head + pendingNote(pending));
        }
        String reply = intent == Intent.UNKNOWN
                ? "Не понял запрос. " + CAPABILITIES
                : "Этого я пока не умею. " + CAPABILITIES;
        return AgentResponse.simple(Kind.CLARIFICATION, reply, CAPABILITY_EXAMPLES);
    }

    public AgentResponse invalidSlots(Intent intent, List<SlotValidator.SlotProblem> problems, String counterparty) {
        return invalidSlots(intent, problems, counterparty, null);
    }

    /**
     * Слоты запроса некорректны или сценарий их не поддерживает (SlotValidator): план не запускается,
     * черновик не строится, в банк ничего не уходит. Ошибка = что не так + что не сделано + что можно сделать.
     * pending — контекст висящего черновика (или null): он не тронут, ответ несёт его и прямо говорит,
     * что не создан именно новый черновик, а прежний по-прежнему ждёт подтверждения.
     */
    public AgentResponse invalidSlots(Intent intent, List<SlotValidator.SlotProblem> problems, String counterparty,
                                      ExecutionContext pending) {
        return invalidSlots(intent, problems, counterparty, pending, true);
    }

    /**
     * То же, с учётом того, умеет ли агент выполнять операцию (есть ли у интента план). supported=false —
     * не обещаем, что после исправления запрос будет выполнен: перечисляем проблемы и честно говорим, что такую
     * операцию агент пока не выполняет. «Черновик не создан» — только для интентов, у которых черновик бывает.
     */
    public AgentResponse invalidSlots(Intent intent, List<SlotValidator.SlotProblem> problems, String counterparty,
                                      ExecutionContext pending, boolean supported) {
        StringBuilder sb = new StringBuilder();
        problems.forEach(p -> sb.append(p.problem()).append(' '));
        if (!supported) {
            if (pending != null) {
                sb.append("Но и с исправленными данными эту операцию я пока не умею выполнять, запрос не выполнен. ")
                        .append(pendingNote(pending));
                return buildWithoutSuggestions(pending, Kind.CLARIFICATION, sb.toString());
            }
            sb.append("Но и с исправленными данными эту операцию я пока не умею выполнять")
                    .append(producesDraft(intent) ? ": черновик не создан, в банк ничего не отправлено. "
                            : ", в банк ничего не отправлено. ")
                    .append(CAPABILITIES);
            return AgentResponse.simple(Kind.CLARIFICATION, sb.toString(), List.of(EXAMPLE));
        }
        if (pending != null) {
            // подсказку «повтори последний платёж …» не даём: такой запрос заменит висящий черновик новым
            sb.append("Новый черновик не создан. ").append(pendingNote(pending));
            return buildWithoutSuggestions(pending, Kind.CLARIFICATION, sb.toString());
        }
        if (!producesDraft(intent)) {
            sb.append("В банк я не обращался. Исправьте и напишите значение ещё раз — остальное я запомнил.");
            return AgentResponse.simple(Kind.CLARIFICATION, sb.toString(), List.of());
        }
        sb.append("Черновик не создан, в банк ничего не отправлено.");
        List<String> suggestions = new ArrayList<>();
        if (intent == Intent.CREATE_PAYMENT) {
            sb.append(" Исправьте и напишите значение ещё раз — остальное я запомнил.");
            return AgentResponse.simple(Kind.CLARIFICATION, sb.toString(), List.of());
        }
        if (intent == Intent.REPEAT_PAYMENT && counterparty != null && !counterparty.isBlank()) {
            sb.append(" Могу повторить последний платёж с прежней суммой и назначением.");
            suggestions.add("Повтори последний платёж " + counterparty.strip());
        } else {
            suggestions.add(EXAMPLE);
        }
        return AgentResponse.simple(Kind.CLARIFICATION, sb.toString(), suggestions);
    }

    /** Интенты, по которым агент строит черновик платёжного документа. */
    private static boolean producesDraft(Intent intent) {
        return intent == Intent.REPEAT_PAYMENT || intent == Intent.CREATE_PAYMENT;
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
        return internalError(null);
    }

    /** Внутренняя ошибка; pending — контекст черновика, который по-прежнему ждёт подтверждения (или null). */
    public AgentResponse internalError(ExecutionContext pending) {
        if (pending != null) {
            return buildWithoutSuggestions(pending, Kind.ERROR,
                    "Внутренняя ошибка агента: последний запрос не обработан. " + pendingNote(pending));
        }
        return AgentResponse.simple(Kind.ERROR,
                "Внутренняя ошибка агента: запрос не обработан. В банк ничего не отправлено. Попробуйте ещё раз.",
                List.of(EXAMPLE));
    }

    /** Внутренняя ошибка, когда прежний черновик уже отменён новым запросом, а новый подготовить не удалось. */
    public AgentResponse internalErrorPreviousDraftCancelled() {
        return AgentResponse.simple(Kind.ERROR,
                "Внутренняя ошибка агента: запрос не обработан, новый черновик не подготовлен. "
                        + "Прежний черновик отменён. В банк ничего не отправлено. Попробуйте ещё раз.",
                List.of(EXAMPLE));
    }

    /** Внутренняя ошибка после выполненной отмены («нет»): отмена сделана, упала только сборка ответа. */
    public AgentResponse internalErrorAfterCancel() {
        return AgentResponse.simple(Kind.ERROR,
                "Черновик отменён, в банк ничего не отправлено. При подготовке ответа произошла внутренняя ошибка агента. "
                        + "Если нужен новый платёж — сформулируйте запрос заново.",
                List.of(EXAMPLE));
    }

    /**
     * Внутренняя ошибка, когда прежняя операция в сессии уже могла дойти до банка (подтверждена, документ создан
     * или результат записи неизвестен). Это действие в банк не писало, но «ничего не отправлено» и подсказка
     * повтора здесь — путь к дублю (красная линия 3): называем результат прежней операции или говорим, что он неизвестен.
     */
    public AgentResponse internalErrorAfterEarlierWrite(ExecutionContext earlier) {
        StringBuilder sb = new StringBuilder("Внутренняя ошибка агента: не удалось обработать запрос. ");
        DocumentDto signed = earlier.signedDocument();
        if (earlier.outcome() == by.hack.agent.execution.ExecutionOutcome.COMPLETED && signed != null) {
            sb.append("Результат прежней операции: документ № ").append(nvl(signed.attribute(DOC_NUMBER)))
                    .append(" принят банком (это ещё не исполнение). Повторно его не отправляйте.");
        } else if (earlier.writeOutcomeUnknown() == null && earlier.createdDocumentId() != null && signed == null) {
            // отказ банка известен (4xx): документ создан, но не подписан — результат не «неизвестен»
            sb.append("Результат прежней операции: документ id=").append(earlier.createdDocumentId())
                    .append(" создан в банке, но не подписан и не отправлен. ")
                    .append("Повторно платёж не отправляйте, чтобы не создать дубль: проверьте документ в списке.");
        } else if (earlier.writeOutcomeUnknown() == null && earlier.createdDocumentId() == null && signed == null
                && earlier.outcome() == by.hack.agent.execution.ExecutionOutcome.FAILED) {
            // шаг создания не выполнен: причина может быть и не в банке (банк мог вообще не вызываться — например,
            // журнал недоступен до вызова), поэтому причину не утверждаем. «Не создан» верно во всех путях:
            // при 5xx / таймауте сюда не попадаем, там writeOutcomeUnknown
            String why = earlier.message() == null ? "" : " (" + earlier.message().replaceAll("[.\\s]+$", "") + ")";
            sb.append("Результат прежней операции: шаг создания документа не выполнен").append(why)
                    .append(", документ в банке не создан и не отправлен.");
        } else {
            // «неизвестен» — когда результат записи не подтверждён (writeOutcomeUnknown) или операция прервана
            String doc = earlier.createdDocumentId() == null ? "" : " (документ id=" + earlier.createdDocumentId() + ")";
            sb.append("Результат прежней операции").append(doc).append(" неизвестен — банк мог её выполнить. ")
                    .append("Не отправляйте платёж повторно, чтобы не создать дубль: сначала проверьте статус документа в банке.");
        }
        return AgentResponse.simple(Kind.ERROR, sb.toString(), List.of());
    }

    /**
     * Внутренняя ошибка после того, как могла начаться запись в банк (черновик подтверждён, документ создан
     * или результат записи неизвестен). Красная линия 3: не утверждаем ни «отправлено», ни «не отправлено»,
     * и не подсказываем повтор — это путь к дублю.
     */
    public AgentResponse internalErrorAfterWrite(ExecutionContext ctx) {
        String doc = ctx.createdDocumentId() == null ? "" : " (документ id=" + ctx.createdDocumentId() + ")";
        return buildWithoutSuggestions(ctx, Kind.ERROR,
                "Внутренняя ошибка агента после обращения к банку" + doc + ": результат неизвестен — банк мог принять документ. "
                        + "Не отправляйте платёж повторно, чтобы не создать дубль: сначала проверьте статус документа в банке.");
    }

    /**
     * Внутренняя ошибка, когда сессия неизвестна (обработчик исключений контроллера): могла случиться и после
     * записи в банк (например, при отправке ответа), поэтому не утверждаем, что ничего не отправлено.
     */
    public AgentResponse internalErrorUnknownState() {
        return AgentResponse.simple(Kind.ERROR,
                "Внутренняя ошибка агента: ответ не сформирован. Если вы подтверждали платёж, его результат неизвестен — "
                        + "не отправляйте его повторно, сначала проверьте статус документа в банке.",
                List.of());
    }

    public AgentResponse badRequest(String message) {
        return AgentResponse.simple(Kind.ERROR, message, List.of());
    }

    /** Отказ в разборе запроса (400) при висящем черновике: ответ несёт его, чтобы UI не убрал карточку. */
    public AgentResponse badRequest(String message, ExecutionContext pending) {
        if (pending == null) {
            return badRequest(message);
        }
        return buildWithoutSuggestions(pending, Kind.ERROR, message + " " + pendingNote(pending));
    }

    /** Добавить в начало ответа сообщение о том, что прежний черновик истёк (R3.5). */
    /**
     * Новый запрос отменил висящий черновик: говорим об этом в конце ответа (начало черновика задаёт ТЗ 5.1.6), иначе после уточнения
     * («с какого счёта платить?») пользователь считал бы, что прежний черновик всё ещё ждёт подтверждения.
     */
    public AgentResponse withSupersededNotice(AgentResponse r, PaymentDraft previous) {
        String note = "Прежний черновик платежа (получатель " + nvl(previous.value(CONTRAGENT)) + ", сумма "
                + nvl(previous.value(AMOUNT)) + " BYN) отменён: вы начали новый запрос, в банк он не отправлен.";
        return new AgentResponse(r.reply() + " " + note, r.kind(), r.plan(), r.draft(), r.facts(),
                r.assumptions(), r.gaps(), r.suggestions());
    }

    public AgentResponse withExpiryNotice(AgentResponse r) {
        return new AgentResponse(EXPIRED_NOTE + " " + r.reply(), r.kind(), r.plan(), r.draft(), r.facts(),
                r.assumptions(), r.gaps(), r.suggestions());
    }

    // ------------------------------------------------------------------ тексты

    private static String draftReply(ExecutionContext ctx, long timeoutSeconds) {
        CounterpartyDto cp = ctx.counterparty();
        DocumentDto last = ctx.lastDocument();
        PaymentDraft draft = ctx.draft();
        // первая фраза — формулировка из ТЗ п. 5.1.6
        StringBuilder sb = new StringBuilder("Черновик платежа подготовлен. Подтвердите отправку. ");
        if (last != null) {
            sb.append("Основа — последний платёж ").append(cp.name()).append(" от ")
                    .append(nvl(last.attribute(DOC_DATE))).append(" на ").append(nvl(last.attribute(AMOUNT))).append(" BYN. ");
        } else {
            sb.append("Новый платёж: реквизиты получателя из справочника контрагентов, счёт плательщика из вашего профиля. ");
        }
        sb.append("Проверьте реквизиты: сумма ").append(nvl(draft.value(AMOUNT)))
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
        if (what.contains("ничего не отправлено")) {
            // шаг сам сказал, что не сделано и что можно сделать (альтернатива, DAY2 J1.10)
            return "Не удалось выполнить шаг «" + step + "»." + what;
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

    /**
     * Ответ с состоянием контекста (план, черновик, факты/допущения/пробелы — честно про этот черновик), но без подсказок:
     * при висящем черновике шаблон «повтори платёж …» заменил бы его новым, после возможной записи — создал бы дубль.
     */
    private static AgentResponse buildWithoutSuggestions(ExecutionContext ctx, Kind kind, String reply) {
        AgentResponse r = build(ctx, kind, reply);
        return new AgentResponse(r.reply(), r.kind(), r.plan(), r.draft(), r.facts(), r.assumptions(), r.gaps(), List.of());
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
