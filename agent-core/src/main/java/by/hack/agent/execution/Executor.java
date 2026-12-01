package by.hack.agent.execution;

import by.hack.agent.audit.AuditUnavailableException;
import by.hack.agent.bank.BankApiException;
import by.hack.agent.draft.DraftState;
import by.hack.agent.draft.PaymentDraft;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Детерминированное пошаговое выполнение плана (цепочкой управляет код, не LLM).
 *
 * run() идёт по шагам до первого WAIT_CONFIRM / EMPTY / FAILED. resume() продолжает с шага после ожидания,
 * и только если черновик в состоянии CONFIRMED (красная линия 2, первая из проверок).
 * Исключения шагов не пробрасываются: шаг помечается FAILED, остальные SKIPPED, пользователь получает текст
 * без стектрейса.
 */
@Component
public class Executor {

    private static final Logger log = LoggerFactory.getLogger(Executor.class);

    public ExecutionOutcome run(Plan plan, ExecutionContext ctx) {
        ctx.start(plan);
        return continueFrom(ctx, 0);
    }

    /** Продолжить после подтверждения. Без CONFIRMED-черновика — IllegalStateException, банк не вызывается. */
    public ExecutionOutcome resume(ExecutionContext ctx) {
        requireWaiting(ctx);
        PaymentDraft draft = ctx.draft();
        if (draft == null || draft.state() != DraftState.CONFIRMED) {
            throw new IllegalStateException("Продолжение плана без подтверждённого черновика запрещено");
        }
        int waiting = ctx.waitingStep();
        complete(ctx, waiting, StepStatus.DONE, "подтверждено пользователем");
        return continueFrom(ctx, waiting + 1);
    }

    /** Отмена на шаге подтверждения: изменяющие шаги помечаются SKIPPED, банк не вызывается. */
    public ExecutionOutcome cancel(ExecutionContext ctx, String reason) {
        requireWaiting(ctx);
        int waiting = ctx.waitingStep();
        complete(ctx, waiting, StepStatus.SKIPPED, reason);
        skipFrom(ctx, waiting + 1);
        ctx.finish(ExecutionOutcome.CANCELLED, reason);
        return ExecutionOutcome.CANCELLED;
    }

    private static void requireWaiting(ExecutionContext ctx) {
        if (ctx.outcome() != ExecutionOutcome.WAITING_CONFIRMATION) {
            throw new IllegalStateException("План не ожидает подтверждения (состояние " + ctx.outcome() + ")");
        }
    }

    private ExecutionOutcome continueFrom(ExecutionContext ctx, int from) {
        List<Step> steps = ctx.plan().steps();
        for (int i = from; i < steps.size(); i++) {
            Step step = steps.get(i);
            ctx.setStatus(i, StepStatus.RUNNING);
            StepResult result = execute(step, ctx);
            switch (result.kind()) {
                case OK -> complete(ctx, i, StepStatus.DONE, null);
                case WAIT_CONFIRM -> {
                    complete(ctx, i, StepStatus.WAITING, null);
                    ctx.setWaitingStep(i);
                    ctx.finish(ExecutionOutcome.WAITING_CONFIRMATION, null);
                    return ExecutionOutcome.WAITING_CONFIRMATION;
                }
                case EMPTY, FAILED -> {
                    complete(ctx, i, StepStatus.FAILED, result.message());
                    skipFrom(ctx, i + 1);
                    ExecutionOutcome outcome = result.kind() == StepResult.Kind.EMPTY
                            ? ExecutionOutcome.EMPTY : ExecutionOutcome.FAILED;
                    ctx.finish(outcome, result.message());
                    return outcome;
                }
            }
        }
        ctx.finish(ExecutionOutcome.COMPLETED, null);
        return ExecutionOutcome.COMPLETED;
    }

    private static StepResult execute(Step step, ExecutionContext ctx) {
        try {
            StepResult result = step.action().apply(ctx);
            return result == null ? StepResult.ok() : result;
        } catch (BankApiException e) {
            return StepResult.failed(e.status() > 0
                    ? "Банк ответил ошибкой (код " + e.status() + "): " + e.getMessage()
                    : e.getMessage());
        } catch (AuditUnavailableException e) {
            return StepResult.failed(e.getMessage());
        } catch (RuntimeException e) {
            log.error("Шаг «{}» упал", step.title(), e);
            return StepResult.failed("Внутренняя ошибка агента на шаге «" + step.title() + "»");
        }
    }

    private static void complete(ExecutionContext ctx, int index, StepStatus status, String detail) {
        ctx.setStatus(index, status);
        ctx.trace().step(ctx.steps().get(index).title(), status.name(), detail);
    }

    private static void skipFrom(ExecutionContext ctx, int from) {
        for (int i = from; i < ctx.steps().size(); i++) {
            complete(ctx, i, StepStatus.SKIPPED, null);
        }
    }
}
