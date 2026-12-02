package by.hack.agent.api;

import by.hack.agent.audit.AuditContext;
import by.hack.agent.audit.AuditLogger;
import by.hack.agent.audit.AuditType;
import by.hack.agent.audit.AuditUnavailableException;
import by.hack.agent.draft.ConfirmationException;
import by.hack.agent.draft.ConfirmationService;
import by.hack.agent.draft.DraftField;
import by.hack.agent.draft.DraftState;
import by.hack.agent.draft.FieldSource;
import by.hack.agent.draft.PaymentDraft;
import by.hack.agent.execution.ExecutionContext;
import by.hack.agent.execution.ExecutionOutcome;
import by.hack.agent.execution.Executor;
import by.hack.agent.execution.Plan;
import by.hack.agent.execution.Step;
import by.hack.agent.nlu.FallbackParser;
import by.hack.agent.nlu.Intent;
import by.hack.agent.nlu.OllamaIntentExtractor;
import by.hack.agent.nlu.ParsedRequest;
import by.hack.agent.planning.Planner;
import by.hack.agent.response.AgentResponse;
import by.hack.agent.response.ResponseComposer;
import by.hack.agent.session.PendingClarification;
import by.hack.agent.session.Session;
import by.hack.agent.session.SessionStore;
import by.hack.agent.validation.SlotValidator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Обработка сообщений и решений пользователя: разбор → план → исполнение → ответ, с журналом.
 * Цепочкой управляет код; LLM (с ML.7) только заменит разбор текста. Один traceId на одно действие пользователя.
 */
@Service
public class AgentService {

    private static final Logger log = LoggerFactory.getLogger(AgentService.class);
    private static final ZoneId MINSK = ZoneId.of("Europe/Minsk");

    /** Результат для контроллера: HTTP-код (200 / 404 / 409) + тело. */
    public record Reply(int httpStatus, AgentResponse body) {}

    private final SessionStore sessions;
    private final FallbackParser parser;
    private final OllamaIntentExtractor extractor;
    private final Planner planner;
    private final Executor executor;
    private final ConfirmationService confirmation;
    private final ResponseComposer composer;
    private final AuditLogger audit;
    private final SlotValidator slotValidator;
    private final Clock clock;
    private final long clientId;

    public AgentService(SessionStore sessions, FallbackParser parser, OllamaIntentExtractor extractor, Planner planner,
                        Executor executor,
                        ConfirmationService confirmation, ResponseComposer composer, AuditLogger audit,
                        SlotValidator slotValidator, Clock clock,
                        @Value("${agent.client-id:2000000020}") long clientId) {
        this.sessions = sessions;
        this.parser = parser;
        this.extractor = extractor;
        this.slotValidator = slotValidator;
        this.planner = planner;
        this.executor = executor;
        this.confirmation = confirmation;
        this.composer = composer;
        this.audit = audit;
        this.clock = clock;
        this.clientId = clientId;
    }

    public Reply chat(String sessionId, String text) {
        Session session = sessions.getOrCreate(sessionId);
        return guarded(session, true, () -> {
            confirmation.expireIfDue(session);
            audit.event(AuditType.USER_MESSAGE, null, Map.of("chars", text == null ? 0 : text.length()));
            OllamaIntentExtractor.Result parsed = extractor.parse(text);
            ParsedRequest request = parsed.request();
            Map<String, Object> parsedDetails = intentDetails(request, parsed.parser());
            putIfSet(parsedDetails, "fallbackReason", parsed.fallbackReason());
            audit.event(AuditType.INTENT_PARSED, null, parsedDetails);

            PendingClarification pending = session.pendingClarification();
            if (pending != null) {
                Optional<Reply> continued = continueClarification(session, pending, request, text);
                if (continued.isPresent()) {
                    return continued.get();
                }
            }
            return switch (request.intent()) {
                case CONFIRM -> confirmByText(session, text);
                case REJECT -> rejectByText(session);
                case EXPLAIN -> explain(session);
                case UNKNOWN -> session.activeDraft() != null
                        ? ok(composer.pendingDraftHint(session.context(), confirmation.timeoutSeconds()))
                        : runPlan(session, request);
                default -> runPlan(session, request);
            };
        });
    }

    public Reply confirm(String sessionId, String draftId, String hash) {
        Session session = sessions.find(sessionId).orElse(null);
        if (session == null) {
            return sessionNotFound();
        }
        // об истечении кнопочный ответ говорит сам (409 «время истекло» + draft в состоянии EXPIRED)
        return guarded(session, false, () -> {
            ExecutionContext ctx = confirmation.confirm(session, draftId, hash, "button");
            rememberDocument(session, ctx);
            session.setExplainContext(ctx);
            return ok(composer.compose(ctx, confirmation.timeoutSeconds()));
        });
    }

    /**
     * Запрос UI отклонён при разборе (400), но sessionId валиден: если в сессии висит черновик, ответ несёт его,
     * иначе UI по последнему ответу уберёт карточку и кнопку подтверждения. Сессию не создаём.
     */
    public Reply badRequest(String sessionId, String message) {
        Session session = sessions.find(sessionId).orElse(null);
        if (session == null) {
            return new Reply(400, composer.badRequest(message));
        }
        return guarded(session, true, () -> {
            confirmation.expireIfDue(session);
            return new Reply(400, composer.badRequest(message, pendingContext(session)));
        });
    }

    public Reply reject(String sessionId, String draftId) {
        Session session = sessions.find(sessionId).orElse(null);
        if (session == null) {
            return sessionNotFound();
        }
        return guarded(session, false, () -> {
            ExecutionContext ctx = confirmation.reject(session, draftId, "пользователь отменил");
            session.setExplainContext(ctx);
            return ok(composer.compose(ctx, confirmation.timeoutSeconds()));
        });
    }

    // ------------------------------------------------------------------------

    /**
     * Ответ на уточнение (DAY2 J1.8). «почему?» и «да» ожидание не трогают (empty → обычная обработка);
     * «нет» сбрасывает ожидание; явная команда — новый запрос, ожидание сброшено. Сообщение без интента (или
     * CREATE_PAYMENT в ответ на уточнение нового платежа) сливается с ожидающим запросом: новые слоты заменяют старые.
     */
    private Optional<Reply> continueClarification(Session session, PendingClarification pending,
                                                  ParsedRequest request, String text) {
        Intent intent = request.intent();
        if (intent == Intent.CONFIRM && pending.payerOptions().size() == 1 && session.activeDraft() == null
                && FallbackParser.isExplicitConfirmation(text)) {
            // «да» на вопрос «платить с единственного счёта X?»: выбор счёта, а не подпись — черновик ещё подтверждать
            session.setPendingClarification(null);
            return Optional.of(runPlan(session, pending.request(), pending.payerOptions().get(0)));
        }
        if (intent == Intent.EXPLAIN || intent == Intent.CONFIRM) {
            return Optional.empty();
        }
        session.setPendingClarification(null);
        if (intent == Intent.REJECT) {
            if (session.activeDraft() != null) {
                return Optional.empty(); // «нет» отменяет и висящий черновик — обычный путь
            }
            return Optional.of(ok(composer.clarificationCancelled()));
        }
        // явная команда — новый полный запрос («Найди платежи … за всё время» не должна унаследовать прежний период).
        // Исключение — новый платёж: его слоты дополняют друг друга, а ответ на уточнение («5000 астре, оплата по
        // договору») модель может разобрать как CREATE_PAYMENT
        if (intent != Intent.UNKNOWN && !(intent == Intent.CREATE_PAYMENT && pending.request().intent() == intent)) {
            return Optional.empty();
        }
        if (!pending.payerOptions().isEmpty()) {
            String account = pickAccount(pending.payerOptions(), text);
            if (account != null) {
                // ответ — выбор счёта: цифры из номера счёта не сумма, слоты из этого сообщения не берём
                return Optional.of(runPlan(session, pending.request(), account));
            }
        }
        // ответ на уточнение без интента: слоты от модели, если она их нашла, иначе — регулярками
        ParsedRequest slots = intent != Intent.UNKNOWN || hasSlots(request) ? request : parser.parseContinuation(text);
        return Optional.of(runPlan(session, merge(pending, slots), null));
    }

    /** Слоты ответа поверх ожидающего запроса. Свободный текст при известном получателе и без назначения — назначение. */
    private static ParsedRequest merge(PendingClarification pending, ParsedRequest slots) {
        ParsedRequest base = pending.request();
        String counterparty = slots.counterparty();
        String purpose = slots.purpose();
        if (purpose == null && counterparty != null && base.counterparty() != null
                && pending.missing().contains("purpose") && !pending.missing().contains("counterparty")) {
            // «переведи 5000 астре» → «назначение?» → «товары»: это назначение, а не новый получатель
            purpose = counterparty;
            counterparty = null;
        }
        return new ParsedRequest(base.intent(),
                counterparty != null ? counterparty : base.counterparty(),
                slots.amount() != null ? slots.amount() : base.amount(),
                purpose != null ? purpose : base.purpose(),
                slots.dateFrom() != null ? slots.dateFrom() : base.dateFrom(),
                slots.dateTo() != null ? slots.dateTo() : base.dateTo(),
                slots.documentRef() != null ? slots.documentRef() : base.documentRef());
    }

    /**
     * Счёт из вариантов по ответу: полный IBAN, последние 4 цифры или порядковый номер («первый», «2»).
     * Несколько совпадений или ни одного — null (переспросим).
     */
    static String pickAccount(List<String> options, String text) {
        String compact = text.replaceAll("\\s+", "").toUpperCase(java.util.Locale.ROOT);
        List<String> full = options.stream()
                .filter(o -> compact.contains(o.replaceAll("\\s+", "").toUpperCase(java.util.Locale.ROOT))).toList();
        if (full.size() == 1) {
            return full.get(0);
        }
        java.util.regex.Matcher digits = java.util.regex.Pattern.compile("\\d{4,}").matcher(text);
        while (digits.find()) {
            String d = digits.group();
            List<String> bySuffix = options.stream().filter(o -> o.endsWith(d)).toList();
            if (bySuffix.size() == 1) {
                return bySuffix.get(0);
            }
        }
        String t = text.toLowerCase(java.util.Locale.ROOT).strip();
        String[][] ordinals = {{"перв", "1"}, {"втор", "2"}, {"трет", "3"}};
        for (int i = 0; i < ordinals.length && i < options.size(); i++) {
            if (t.matches("(?s).*(?<!\\p{L})" + ordinals[i][0] + ".*") || t.matches("^(?:со\\s+)?(?:сч[её]та\\s+)?№?\\s*"
                    + ordinals[i][1] + "\\W*$")) {
                return options.get(i);
            }
        }
        return null;
    }

    private Reply runPlan(Session session, ParsedRequest request) {
        return runPlan(session, request, null);
    }

    private Reply runPlan(Session session, ParsedRequest request, String preferredPayerAccount) {
        // слоты проверяет код, а не модель, и при любом интенте со слотами — даже если плана для него пока нет:
        // «переведи -500 астре» должно дать «сумма должна быть больше нуля», а не «этого я пока не умею».
        // Некорректный или неподдерживаемый слот — уточнение до любых вызовов банка, висящий черновик не трогаем.
        // UNKNOWN слоты не проверяем: запрос не понят, уточнять отдельные значения бессмысленно.
        // Наличие плана определяем заранее: если операцию агент не выполняет, ответ об ошибке слотов не должен
        // обещать, что после исправления запрос будет выполнен (иначе лишний круг до «пока не умею»).
        Optional<Plan> plan = planner.planFor(request.intent());
        if (request.intent() != Intent.UNKNOWN) {
            List<SlotValidator.SlotProblem> problems = slotValidator.validate(request);
            if (!problems.isEmpty()) {
                List<String> slots = problems.stream().map(SlotValidator.SlotProblem::slot).distinct().toList();
                String reason = "Значения в запросе неверны: " + problems.stream().map(SlotValidator.SlotProblem::problem)
                        .collect(java.util.stream.Collectors.joining(" ")) + " С неверным значением черновик не строю "
                        + "и в банк не обращаюсь: ошибка не должна покинуть клиента.";
                Map<String, Object> details = new LinkedHashMap<>();
                details.put("reason", "slot_invalid");
                details.put("intent", request.intent().name());
                details.put("slots", slots);
                details.put("missing", slots);
                details.put("explanation", reason);
                details.put("supported", plan.isPresent());
                audit.event(AuditType.CLARIFICATION_ASKED, null, details);
                // повтор исправленную сумму всё равно не примет: ожидание не сохраняем, иначе любой ответ
                // («ок») молча собрал бы черновик со старой суммой
                boolean canContinue = plan.isPresent() && request.intent() != Intent.REPEAT_PAYMENT;
                rememberClarification(session, request, canContinue ? withoutSlots(request, slots) : null, slots,
                        reason, List.of(), problems.stream().map(p -> "Неверное значение: " + p.problem()).toList());
                return ok(composer.invalidSlots(request.intent(), problems, request.counterparty(),
                        pendingContext(session), plan.isPresent()));
            }
        }
        if (plan.isEmpty()) {
            audit.event(AuditType.CLARIFICATION_ASKED, null, Map.of("reason", "unsupported_intent",
                    "intent", request.intent().name()));
            return ok(composer.unsupported(request.intent(), pendingContext(session)));
        }
        List<SlotValidator.SlotProblem> missing = slotValidator.missing(request);
        if (!missing.isEmpty()) {
            List<String> slots = missing.stream().map(SlotValidator.SlotProblem::slot).toList();
            String reason = "Не хватало: " + missing.stream().map(SlotValidator.SlotProblem::problem)
                    .collect(java.util.stream.Collectors.joining(", ")) + ". "
                    + capitalize(slots.stream().map(SlotValidator::whyNeeded)
                    .collect(java.util.stream.Collectors.joining("; "))) + ". Угадывать эти значения я не вправе: "
                    + "это решение владельца денег, поэтому спросил.";
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("reason", "slot_missing");
            details.put("intent", request.intent().name());
            details.put("missing", slots);
            details.put("explanation", reason);
            audit.event(AuditType.CLARIFICATION_ASKED, null, details);
            rememberClarification(session, request, request, slots, reason, List.of(),
                    missing.stream().map(p -> "В запросе нет: " + p.problem()).toList());
            return ok(composer.missingSlots(request, missing, pendingContext(session)));
        }
        PaymentDraft superseded = supersedeActiveDraft(session);

        ExecutionContext ctx = new ExecutionContext(clientId, request, LocalDate.now(clock.withZone(MINSK)));
        ctx.setPreferredPayerAccount(preferredPayerAccount);
        ctx.setSessionDocumentId(session.lastDocumentId());
        session.setContext(ctx);
        audit.event(AuditType.PLAN_BUILT, null, Map.of("intent", request.intent().name(),
                "steps", plan.get().steps().stream().map(Step::title).toList()));

        ExecutionOutcome outcome = executor.run(plan.get(), ctx);

        PaymentDraft draft = ctx.draft();
        if (draft != null) {
            auditDraft(draft);
            if (outcome == ExecutionOutcome.WAITING_CONFIRMATION) {
                confirmation.requestConfirmation(ctx);
            } else if (draft.state() == DraftState.AWAITING_CONFIRM) {
                // черновик не прошёл проверку: подтвердить его нельзя, закрываем, чтобы UI не показал активные кнопки
                confirmation.closeUnconfirmable(ctx);
            }
        }
        if (outcome == ExecutionOutcome.EMPTY) {
            boolean payer = !ctx.payerOptions().isEmpty();
            if (ctx.trace().clarificationReason() == null) {
                ctx.trace().clarification(ctx.message());
            }
            boolean noCounterparty = request.counterparty() == null || request.counterparty().isBlank();
            String reasonCode = payer ? "payer_account"
                    : ctx.draft() != null ? "slot_invalid"
                    : noCounterparty && request.intent() == Intent.REPEAT_PAYMENT ? "slot_missing"
                    : !noCounterparty && ctx.counterparty() == null ? "not_found"
                    : "empty_result";
            List<String> slots = switch (reasonCode) {
                case "payer_account" -> List.of("payerAccount");
                case "slot_missing", "not_found" -> List.of("counterparty");
                default -> List.of();
            };
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("reason", reasonCode);
            details.put("intent", request.intent().name());
            details.put("missing", slots);
            details.put("explanation", ctx.trace().clarificationReason());
            audit.event(AuditType.CLARIFICATION_ASKED, null, details);
            if (ctx.draft() == null) {
                // контекст сохраняем: «найди платёж ромашке» → нет такого → «астре» продолжит тот же запрос
                session.setPendingClarification(new PendingClarification(request, slots,
                        ctx.trace().clarificationReason(), ctx.payerOptions()));
            }
        }
        AgentResponse response = composer.compose(ctx, confirmation.timeoutSeconds());
        return ok(superseded == null ? response : composer.withSupersededNotice(response, superseded));
    }

    /**
     * Запомнить уточнение до запуска плана: ожидание в сессии (если операцию можно продолжить) и контекст для
     * «почему спросил?». Висящий черновик (session.context) не трогаем.
     */
    private void rememberClarification(Session session, ParsedRequest asked, ParsedRequest toContinue, List<String> slots,
                                       String reason, List<String> payerOptions, List<String> gaps) {
        if (toContinue != null) {
            session.setPendingClarification(new PendingClarification(toContinue, slots, reason, payerOptions));
        }
        ExecutionContext explainCtx = new ExecutionContext(clientId, asked, LocalDate.now(clock.withZone(MINSK)));
        explainCtx.trace().clarification(reason);
        gaps.forEach(explainCtx.trace()::gap);
        session.setExplainContext(explainCtx);
    }

    /** Запрос без указанных слотов: неверные значения ждём заново, остальные сохраняются. */
    private static ParsedRequest withoutSlots(ParsedRequest r, List<String> slots) {
        return new ParsedRequest(r.intent(),
                slots.contains("counterparty") ? null : r.counterparty(),
                slots.contains("amount") ? null : r.amount(),
                slots.contains("purpose") ? null : r.purpose(),
                slots.contains("dateFrom") || slots.contains("dateTo") ? null : r.dateFrom(),
                slots.contains("dateFrom") || slots.contains("dateTo") ? null : r.dateTo(),
                slots.contains("documentRef") ? null : r.documentRef());
    }

    private static String capitalize(String s) {
        return s.isEmpty() ? s : Character.toUpperCase(s.charAt(0)) + s.substring(1);
    }

    /** Новый запрос при неподтверждённом черновике: старый отменяется, подтвердить его уже нельзя. */
    private PaymentDraft supersedeActiveDraft(Session session) {
        PaymentDraft active = session.activeDraft();
        if (active != null) {
            confirmation.reject(session, active.id(), "заменён новым запросом");
            return active;
        }
        return null;
    }

    private void auditDraft(PaymentDraft draft) {
        audit.event(AuditType.DRAFT_CREATED, draft, Map.of("fields", draft.fields().size()));
        List<DraftField> problems = draft.fields().stream()
                .filter(f -> f.error() != null || f.source() == FieldSource.MISSING).toList();
        if (!problems.isEmpty()) {
            Map<String, Object> details = new LinkedHashMap<>();
            problems.forEach(f -> details.put(f.key(), f.error() == null ? "MISSING" : f.error()));
            audit.event(AuditType.VALIDATION_FAILED, draft, details);
        }
    }

    /**
     * «да» в чате — подтверждение текущего черновика (того, что показан пользователю, с его хешем).
     * Решает код по исходному тексту, а не интент: сообщение целиком должно быть явным согласием
     * (FallbackParser.isExplicitConfirmation). Иначе ничего не подписываем и просим подтвердить явно.
     */
    private Reply confirmByText(Session session, String text) {
        PaymentDraft active = session.activeDraft();
        if (active == null) {
            return ok(composer.nothingToConfirm(Intent.CONFIRM));
        }
        if (!FallbackParser.isExplicitConfirmation(text)) {
            audit.event(AuditType.CLARIFICATION_ASKED, active, Map.of("reason", "confirmation_not_explicit"));
            return ok(composer.pendingDraftHint(session.context(), confirmation.timeoutSeconds()));
        }
        ExecutionContext ctx = confirmation.confirm(session, active.id(), active.hash(), "chat");
        rememberDocument(session, ctx);
        session.setExplainContext(ctx);
        return ok(composer.compose(ctx, confirmation.timeoutSeconds()));
    }

    private Reply rejectByText(Session session) {
        PaymentDraft active = session.activeDraft();
        if (active == null) {
            return ok(composer.nothingToConfirm(Intent.REJECT));
        }
        ExecutionContext ctx = confirmation.reject(session, active.id(), "пользователь отменил");
        session.setExplainContext(ctx);
        return ok(composer.compose(ctx, confirmation.timeoutSeconds()));
    }

    private Reply explain(Session session) {
        AgentResponse response = composer.explain(session.explainContext(), pendingContext(session));
        audit.event(AuditType.EXPLANATION_GIVEN, session.draft(),
                Map.of("facts", response.facts().size(), "steps", response.plan().size()));
        return ok(response);
    }

    /**
     * Один traceId на действие, сессия под локом; ошибки → AgentResponse без стектрейса.
     * reportExpiry — добавить в начало ответа сообщение об истёкшем черновике, если о нём ещё не сказали
     * (для кнопок false: их ответ 409 сам говорит об истечении, флаг просто снимается).
     */
    private Reply guarded(Session session, boolean reportExpiry, Supplier<Reply> action) {
        synchronized (session.lock()) {
            try (var scope = AuditContext.open(session.id(), UUID.randomUUID().toString())) {
                Reply reply = run(session, action);
                boolean expired = session.takeExpiryUnreported();
                return expired && reportExpiry ? new Reply(reply.httpStatus(), composer.withExpiryNotice(reply.body())) : reply;
            }
        }
    }

    private Reply run(Session session, Supplier<Reply> action) {
        // состояние на входе: чтобы после исключения отличить висящий черновик от нового и запись этого действия от прежней
        ExecutionContext ctxAtEntry = session.context();
        PaymentDraft pendingAtEntry = session.activeDraft();
        boolean writeMarkersAtEntry = writeMayHaveHappened(ctxAtEntry);
        try {
            return action.get();
        } catch (ConfirmationException e) {
            return new Reply(e.httpStatus(), composer.confirmationError(session.context(), e.getMessage()));
        } catch (AuditUnavailableException e) {
            log.error("Аудит недоступен в сессии {}", session.id(), e);
            if (writeInThisAction(session, ctxAtEntry, writeMarkersAtEntry)) {
                // строгая запись аудита перед PATCH/sign могла упасть уже после POST create
                return ok(composer.internalErrorAfterWrite(session.context()));
            }
            return ok(composer.confirmationError(session.context(), e.getMessage()
                    + " В банк ничего не отправлено. Сообщите администратору и повторите позже."));
        } catch (RuntimeException e) {
            log.error("Ошибка обработки в сессии {}", session.id(), e);
            if (writeInThisAction(session, ctxAtEntry, writeMarkersAtEntry)) {
                // красная линия 3: после возможной записи в банк не говорим «ничего не отправлено»
                return ok(composer.internalErrorAfterWrite(session.context()));
            }
            ExecutionContext pending = pendingAfterFailure(session, pendingAtEntry);
            if (pending != null) {
                return ok(composer.internalError(pending));
            }
            boolean newPlanStarted = session.context() != ctxAtEntry;
            boolean pendingCancelled = pendingAtEntry != null && pendingAtEntry.state() == DraftState.REJECTED;
            if (newPlanStarted && pendingCancelled) {
                // висящий черновик успели заменить новым запросом, а новый не построен — говорим об этом прямо
                return ok(composer.internalErrorPreviousDraftCancelled());
            }
            if (writeMarkersAtEntry) {
                // прежняя операция могла дойти до банка: не пишем «ничего не отправлено» и не подсказываем повтор
                return ok(composer.internalErrorAfterEarlierWrite(ctxAtEntry));
            }
            if (pendingCancelled) {
                // отмена («нет») выполнена, упала только сборка ответа
                return ok(composer.internalErrorAfterCancel());
            }
            return ok(composer.internalError(null));
        }
    }

    /**
     * Контекст висящего черновика после исключения — только если это тот же черновик, что ждал на входе,
     * и подтверждение по нему запрошено (expiresAt задан). Черновик, построенный этим же действием до сбоя,
     * не выдаём за «прежний»: закрываем его (без срока он бы никогда не истёк) и отвечаем без него.
     */
    private ExecutionContext pendingAfterFailure(Session session, PaymentDraft pendingAtEntry) {
        PaymentDraft active = session.activeDraft();
        if (active != null && active == pendingAtEntry && active.expiresAt() != null) {
            return session.context();
        }
        ExecutionContext ctx = session.context();
        PaymentDraft fresh = ctx == null ? null : ctx.draft();
        if (fresh != null && fresh != pendingAtEntry && fresh.state() == DraftState.AWAITING_CONFIRM) {
            try {
                confirmation.closeUnconfirmable(ctx, "внутренняя ошибка агента при подготовке черновика");
            } catch (RuntimeException e) {
                log.error("Не удалось закрыть черновик после сбоя в сессии {}", session.id(), e);
                // closeUnconfirmable мог успеть перевести черновик в REJECTED (или отменить план) до сбоя
                try {
                    if (fresh.state() == DraftState.AWAITING_CONFIRM) {
                        fresh.reject();
                    }
                    if (ctx.outcome() == ExecutionOutcome.WAITING_CONFIRMATION) {
                        executor.cancel(ctx, "Отменено: внутренняя ошибка агента");
                    }
                } catch (RuntimeException again) {
                    log.error("Запасное закрытие черновика не удалось в сессии {}", session.id(), again);
                }
                auditEmergencyClose(session, fresh);
            }
        }
        return null;
    }

    /**
     * Красная линия 6: закрытие черновика агентом должно быть в журнале, даже если closeUnconfirmable упал
     * после draft.reject(), но до audit.event. Признак «уже записано» — событие CONFIRMATION_REJECTED с id этого
     * черновика в журнале сессии (closeUnconfirmable мог успеть его записать и упасть позже, в docNumbers.release):
     * тогда не дублируем. Запись нестрогая и в своём try/catch — ответ пользователю не должен из-за неё упасть.
     */
    private void auditEmergencyClose(Session session, PaymentDraft draft) {
        try {
            boolean alreadyLogged = audit.forSession(session.id()).stream()
                    .anyMatch(e -> e.type() == AuditType.CONFIRMATION_REJECTED && draft.id().equals(e.draftId()));
            if (!alreadyLogged) {
                audit.event(AuditType.CONFIRMATION_REJECTED, draft, Map.of("actor", "agent",
                        "reason", "внутренняя ошибка агента при подготовке черновика; аварийное закрытие"));
            }
        } catch (RuntimeException e) {
            log.error("Не удалось записать аварийное закрытие черновика {} в сессии {}", draft.id(), session.id(), e);
        }
    }

    /** Признаки того, что по контексту могла начаться запись в банк. */
    private static boolean writeMayHaveHappened(ExecutionContext ctx) {
        return ctx != null && ((ctx.draft() != null && ctx.draft().state() == DraftState.CONFIRMED)
                || ctx.createdDocumentId() != null || ctx.writeOutcomeUnknown() != null);
    }

    /** Запись могла случиться именно в этом действии (а не в прежнем, уже показанном пользователю). */
    private static boolean writeInThisAction(Session session, ExecutionContext ctxAtEntry, boolean markersAtEntry) {
        ExecutionContext ctx = session.context();
        return writeMayHaveHappened(ctx) && !(ctx == ctxAtEntry && markersAtEntry);
    }

    /**
     * Контекст плана, черновик которого всё ещё ждёт подтверждения, или null. Ответы, не меняющие черновик,
     * несут его (план + draft), иначе UI по последнему ответу уберёт карточку и кнопку подтверждения (R3).
     */
    private static ExecutionContext pendingContext(Session session) {
        return session.activeDraft() != null ? session.context() : null;
    }

    private Reply sessionNotFound() {
        return new Reply(404, composer.confirmationError(null,
                "Сессия не найдена или устарела. В банк ничего не отправлено. Повторите запрос в чате."));
    }

    /** Документ, созданный в банке этим подтверждением, — для «что с моим платежом?» (STATUS_CHECK). */
    private static void rememberDocument(Session session, ExecutionContext ctx) {
        if (ctx != null && ctx.createdDocumentId() != null) {
            session.setLastDocumentId(ctx.createdDocumentId());
        }
    }

    private static Reply ok(AgentResponse body) {
        return new Reply(200, body);
    }

    private static Map<String, Object> intentDetails(ParsedRequest r, String parser) {
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("intent", r.intent().name());
        details.put("parser", parser);
        putIfSet(details, "counterparty", r.counterparty());
        putIfSet(details, "amount", r.amount());
        putIfSet(details, "purpose", r.purpose());
        putIfSet(details, "dateFrom", r.dateFrom());
        putIfSet(details, "dateTo", r.dateTo());
        putIfSet(details, "documentRef", r.documentRef());
        return details;
    }

    private static boolean hasSlots(ParsedRequest r) {
        return r.counterparty() != null || r.amount() != null || r.purpose() != null || r.dateFrom() != null
                || r.dateTo() != null || r.documentRef() != null;
    }

    private static void putIfSet(Map<String, Object> map, String key, String value) {
        if (value != null) {
            map.put(key, value);
        }
    }
}
