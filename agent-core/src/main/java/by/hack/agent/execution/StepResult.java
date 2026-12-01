package by.hack.agent.execution;

/**
 * Результат шага.
 * OK — идём дальше; EMPTY — данных нет, нужно уточнение (не ошибка); FAILED — ошибка;
 * WAIT_CONFIRM — остановиться и ждать подтверждения пользователя.
 */
public record StepResult(Kind kind, String message) {

    public enum Kind { OK, EMPTY, FAILED, WAIT_CONFIRM }

    private static final StepResult OK = new StepResult(Kind.OK, null);
    private static final StepResult WAIT = new StepResult(Kind.WAIT_CONFIRM, null);

    public static StepResult ok() {
        return OK;
    }

    public static StepResult empty(String message) {
        return new StepResult(Kind.EMPTY, message);
    }

    public static StepResult failed(String message) {
        return new StepResult(Kind.FAILED, message);
    }

    public static StepResult waitConfirm() {
        return WAIT;
    }
}
