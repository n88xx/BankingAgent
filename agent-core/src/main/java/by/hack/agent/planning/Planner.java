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
 * Шаблон плана под интент — видимый пользователю алгоритм (plan[] в ответе).
 * День 1: только REPEAT_PAYMENT; для остальных интентов плана нет (ответ строит ResponseComposer).
 */
@Component
public class Planner {

    private final RepeatPaymentSteps repeatPayment;

    public Planner(BankClient bank, CounterpartyResolver resolver, DraftBuilder draftBuilder,
                   DraftValidator draftValidator, DocNumberAllocator docNumbers) {
        this.repeatPayment = new RepeatPaymentSteps(bank, resolver, draftBuilder, draftValidator, docNumbers);
    }

    public Optional<Plan> planFor(Intent intent) {
        return switch (intent) {
            case REPEAT_PAYMENT -> Optional.of(new Plan(intent, repeatPayment.steps()));
            case CREATE_PAYMENT -> Optional.of(new Plan(intent, repeatPayment.createSteps()));
            default -> Optional.empty();
        };
    }
}
