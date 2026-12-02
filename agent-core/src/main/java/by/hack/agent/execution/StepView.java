package by.hack.agent.execution;

/** Элемент plan[] ответа UI (контракт B): { title, status }. */
public record StepView(String title, StepStatus status) {}
