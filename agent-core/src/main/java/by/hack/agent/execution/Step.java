package by.hack.agent.execution;

import java.util.function.Function;

/** Шаг плана: видимое пользователю название + действие над контекстом. */
public record Step(String title, Function<ExecutionContext, StepResult> action) {}
