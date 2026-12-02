package by.hack.agent.execution;

import by.hack.agent.bank.BankApiException;
import by.hack.agent.draft.PaymentDraft;
import by.hack.agent.nlu.Intent;
import by.hack.agent.nlu.ParsedRequest;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static by.hack.agent.execution.StepStatus.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ExecutorTest {

    private final Executor executor = new Executor();
    private final List<String> calls = new ArrayList<>();

    private ExecutionContext ctx() {
        return new ExecutionContext(1L, ParsedRequest.of(Intent.REPEAT_PAYMENT), LocalDate.of(2026, 12, 1));
    }

    private Step step(String title, StepResult result) {
        return new Step(title, c -> {
            calls.add(title);
            return result;
        });
    }

    private List<StepStatus> statuses(ExecutionContext ctx) {
        return ctx.steps().stream().map(StepView::status).toList();
    }

    @Test
    void stopsOnWaitConfirmAndResumesOnlyAfterConfirmation() {
        Plan plan = new Plan(Intent.REPEAT_PAYMENT, List.of(
                new Step("a", c -> {
                    c.setDraft(new PaymentDraft("d-1", List.of()));
                    return StepResult.ok();
                }),
                step("wait", StepResult.waitConfirm()),
                step("write", StepResult.ok())));
        ExecutionContext ctx = ctx();

        assertThat(executor.run(plan, ctx)).isEqualTo(ExecutionOutcome.WAITING_CONFIRMATION);
        assertThat(statuses(ctx)).containsExactly(DONE, WAITING, PENDING);
        assertThat(calls).containsExactly("wait");

        // без подтверждения продолжать нельзя, шаг записи не вызывается
        assertThatThrownBy(() -> executor.resume(ctx)).isInstanceOf(IllegalStateException.class);
        assertThat(calls).doesNotContain("write");

        ctx.draft().confirm();
        assertThat(executor.resume(ctx)).isEqualTo(ExecutionOutcome.COMPLETED);
        assertThat(statuses(ctx)).containsExactly(DONE, DONE, DONE);
        assertThat(calls).containsExactly("wait", "write");
        assertThat(ctx.trace().steps()).extracting(t -> t.title() + ":" + t.status())
                .containsExactly("a:DONE", "wait:WAITING", "wait:DONE", "write:DONE");
    }

    @Test
    void cancelSkipsRemainingStepsWithoutCallingThem() {
        Plan plan = new Plan(Intent.REPEAT_PAYMENT, List.of(
                step("wait", StepResult.waitConfirm()), step("write", StepResult.ok())));
        ExecutionContext ctx = ctx();
        executor.run(plan, ctx);

        assertThat(executor.cancel(ctx, "отменено пользователем")).isEqualTo(ExecutionOutcome.CANCELLED);
        assertThat(statuses(ctx)).containsExactly(SKIPPED, SKIPPED);
        assertThat(calls).containsExactly("wait");
        assertThatThrownBy(() -> executor.resume(ctx)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void emptyResultStopsPlanAndSkipsRest() {
        Plan plan = new Plan(Intent.REPEAT_PAYMENT, List.of(
                step("find", StepResult.empty("нет такого")), step("next", StepResult.ok())));
        ExecutionContext ctx = ctx();

        assertThat(executor.run(plan, ctx)).isEqualTo(ExecutionOutcome.EMPTY);
        assertThat(ctx.message()).isEqualTo("нет такого");
        assertThat(statuses(ctx)).containsExactly(FAILED, SKIPPED);
        assertThat(calls).containsExactly("find");
    }

    @Test
    void exceptionsBecomeFailedStepWithoutStacktrace() {
        Plan bankError = new Plan(Intent.REPEAT_PAYMENT, List.of(new Step("bank", c -> {
            throw new BankApiException(500, "АБС недоступна");
        })));
        ExecutionContext ctx = ctx();
        assertThat(executor.run(bankError, ctx)).isEqualTo(ExecutionOutcome.FAILED);
        assertThat(ctx.message()).contains("500").contains("АБС недоступна");

        Plan bug = new Plan(Intent.REPEAT_PAYMENT, List.of(new Step("bug", c -> {
            throw new NullPointerException("x.y");
        })));
        ExecutionContext ctx2 = ctx();
        assertThat(executor.run(bug, ctx2)).isEqualTo(ExecutionOutcome.FAILED);
        assertThat(ctx2.message()).isEqualTo("Внутренняя ошибка агента на шаге «bug»");
    }
}
