package by.hack.agent.execution;

import by.hack.agent.nlu.Intent;

import java.util.List;

/** План: упорядоченный список шагов под интент. Строит Planner, выполняет Executor. */
public record Plan(Intent intent, List<Step> steps) {

    public Plan {
        steps = List.copyOf(steps);
    }
}
