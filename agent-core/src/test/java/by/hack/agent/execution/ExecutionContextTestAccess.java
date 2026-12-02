package by.hack.agent.execution;

/** Доступ из тестов других пакетов к пакетным методам ExecutionContext (только для тестов). */
public final class ExecutionContextTestAccess {

    private ExecutionContextTestAccess() {
    }

    public static void finish(ExecutionContext ctx, ExecutionOutcome outcome, String message) {
        ctx.finish(outcome, message);
    }
}
