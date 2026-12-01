package by.hack.agent.execution;

/** Статус шага плана для UI (контракт B, plan[].status). */
public enum StepStatus {
    PENDING, RUNNING, DONE, WAITING, FAILED, SKIPPED
}
