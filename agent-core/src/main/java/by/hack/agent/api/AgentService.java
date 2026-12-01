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
import by.hack.agent.nlu.ParsedRequest;
import by.hack.agent.planning.Planner;
import by.hack.agent.response.AgentResponse;
import by.hack.agent.response.ResponseComposer;
import by.hack.agent.session.Session;
import by.hack.agent.session.SessionStore;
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
    private final Planner planner;
    private final Executor executor;
    private final ConfirmationService confirmation;
    private final ResponseComposer composer;
    private final AuditLogger audit;
    private final Clock clock;
    private final long clientId;

    public AgentService(SessionStore sessions, FallbackParser parser, Planner planner, Executor executor,
                        ConfirmationService confirmation, ResponseComposer composer, AuditLogger audit, Clock clock,
                        @Value("${agent.client-id:2000000020}") long clientId) {
        this.sessions = sessions;
        this.parser = parser;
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
        return guarded(session, () -> {
            confirmation.expireIfDue(session);
            audit.event(AuditType.USER_MESSAGE, null, Map.of("chars", text == null ? 0 : text.length()));
            ParsedRequest request = parser.parse(text);
            audit.event(AuditType.INTENT_PARSED, null, intentDetails(request, "fallback"));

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
        return guarded(session, () -> {
            ExecutionContext ctx = confirmation.confirm(session, draftId, hash, "button");
            return ok(composer.compose(ctx, confirmation.timeoutSeconds()));
        });
    }

    public Reply reject(String sessionId, String draftId) {
        Session session = sessions.find(sessionId).orElse(null);
        if (session == null) {
            return sessionNotFound();
        }
        return guarded(session, () -> {
            ExecutionContext ctx = confirmation.reject(session, draftId, "пользователь отменил");
            return ok(composer.compose(ctx, confirmation.timeoutSeconds()));
        });
    }

    // ------------------------------------------------------------------------

    private Reply runPlan(Session session, ParsedRequest request) {
        Optional<Plan> plan = planner.planFor(request.intent());
        if (plan.isEmpty()) {
            audit.event(AuditType.CLARIFICATION_ASKED, null, Map.of("reason", "unsupported_intent",
                    "intent", request.intent().name()));
            return ok(composer.unsupported(request.intent()));
        }
        supersedeActiveDraft(session);

        ExecutionContext ctx = new ExecutionContext(clientId, request, LocalDate.now(clock.withZone(MINSK)));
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
                draft.reject();
                audit.event(AuditType.CONFIRMATION_REJECTED, draft, Map.of("actor", "agent",
                        "reason", "черновик не прошёл проверку, подтверждение не запрашивалось"));
            }
        }
        if (outcome == ExecutionOutcome.EMPTY) {
            audit.event(AuditType.CLARIFICATION_ASKED, null, Map.of("reason", String.valueOf(ctx.message())));
        }
        return ok(composer.compose(ctx, confirmation.timeoutSeconds()));
    }

    /** Новый запрос при неподтверждённом черновике: старый отменяется, подтвердить его уже нельзя. */
    private void supersedeActiveDraft(Session session) {
        PaymentDraft active = session.activeDraft();
        if (active != null) {
            confirmation.reject(session, active.id(), "заменён новым запросом");
        }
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
        return ok(composer.compose(ctx, confirmation.timeoutSeconds()));
    }

    private Reply rejectByText(Session session) {
        PaymentDraft active = session.activeDraft();
        if (active == null) {
            return ok(composer.nothingToConfirm(Intent.REJECT));
        }
        ExecutionContext ctx = confirmation.reject(session, active.id(), "пользователь отменил");
        return ok(composer.compose(ctx, confirmation.timeoutSeconds()));
    }

    private Reply explain(Session session) {
        AgentResponse response = composer.explain(session.context());
        audit.event(AuditType.EXPLANATION_GIVEN, session.draft(),
                Map.of("facts", response.facts().size(), "steps", response.plan().size()));
        return ok(response);
    }

    /** Один traceId на действие, сессия под локом; ошибки → AgentResponse без стектрейса. */
    private Reply guarded(Session session, Supplier<Reply> action) {
        synchronized (session.lock()) {
            try (var scope = AuditContext.open(session.id(), UUID.randomUUID().toString())) {
                try {
                    return action.get();
                } catch (ConfirmationException e) {
                    return new Reply(e.httpStatus(), composer.confirmationError(session.context(), e.getMessage()));
                } catch (AuditUnavailableException e) {
                    log.error("Аудит недоступен в сессии {}", session.id(), e);
                    return ok(composer.confirmationError(session.context(), e.getMessage()
                            + " В банк ничего не отправлено. Сообщите администратору и повторите позже."));
                } catch (RuntimeException e) {
                    log.error("Ошибка обработки в сессии {}", session.id(), e);
                    return ok(composer.internalError());
                }
            }
        }
    }

    private Reply sessionNotFound() {
        return new Reply(404, composer.confirmationError(null,
                "Сессия не найдена или устарела. В банк ничего не отправлено. Повторите запрос в чате."));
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

    private static void putIfSet(Map<String, Object> map, String key, String value) {
        if (value != null) {
            map.put(key, value);
        }
    }
}
