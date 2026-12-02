package by.hack.agent.planning;

import by.hack.agent.bank.BankClient;
import by.hack.agent.draft.DocNumberAllocator;
import by.hack.agent.draft.DraftBuilder;
import by.hack.agent.validation.DraftValidator;
import by.hack.agent.execution.Plan;
import by.hack.agent.nlu.CounterpartyResolver;
import by.hack.agent.nlu.Intent;
import org.springframework.stereotype.Component;

import java.util.Optional;

/**
 * Шаблон плана под интент — видимый пользователю алгоритм (plan[] в ответе, PLAN.md §4).
 * Для EXPLAIN / CONFIRM / REJECT / UNKNOWN плана нет: их обрабатывает AgentService.
 */
@Component
public class Planner {

    private final RepeatPaymentSteps repeatPayment;
    private final LookupSteps lookup;

    public Planner(BankClient bank, CounterpartyResolver resolver, DraftBuilder draftBuilder,
                   DraftValidator draftValidator, DocNumberAllocator docNumbers) {
        this.repeatPayment = new RepeatPaymentSteps(bank, resolver, draftBuilder, draftValidator, docNumbers);
        this.lookup = new LookupSteps(bank, repeatPayment);
    }

    public Optional<Plan> planFor(Intent intent) {
        return switch (intent) {
            case REPEAT_PAYMENT -> Optional.of(new Plan(intent, repeatPayment.steps()));
            case CREATE_PAYMENT -> Optional.of(new Plan(intent, repeatPayment.createSteps()));
            case FIND_PAYMENT -> Optional.of(new Plan(intent, lookup.findSteps()));
            case BALANCE -> Optional.of(new Plan(intent, lookup.balanceSteps()));
            case STATUS_CHECK -> Optional.of(new Plan(intent, lookup.statusSteps()));
            default -> Optional.empty();
        };
    }
}
