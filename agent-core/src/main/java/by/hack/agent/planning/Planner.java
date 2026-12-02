package by.hack.agent.planning;

import by.hack.agent.bank.BankClient;
import by.hack.agent.draft.DocNumberAllocator;
import by.hack.agent.draft.DraftBuilder;
import by.hack.agent.execution.ExecutionContext;
import by.hack.agent.execution.Step;
import by.hack.agent.execution.StepResult;
import by.hack.agent.forecast.ForecastPlanFactory;
import by.hack.agent.validation.DraftValidator;
import by.hack.agent.execution.Plan;
import by.hack.agent.nlu.CounterpartyResolver;
import by.hack.agent.nlu.Intent;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * Шаблон плана под интент — видимый пользователю алгоритм (plan[] в ответе, PLAN.md §4).
 * Для EXPLAIN / CONFIRM / REJECT / UNKNOWN плана нет: их обрабатывает AgentService.
 * FORECAST — шаги из ForecastPlanFactory (реализация J2); пока её нет — честный ответ «прогноз пока недоступен».
 */
@Component
public class Planner {

    static final String FORECAST_UNAVAILABLE_STEP = "Построить прогноз";

    private final RepeatPaymentSteps repeatPayment;
    private final LookupSteps lookup;
    private final Supplier<ForecastPlanFactory> forecast;

    public Planner(BankClient bank, CounterpartyResolver resolver, DraftBuilder draftBuilder,
                   DraftValidator draftValidator, DocNumberAllocator docNumbers) {
        this(bank, resolver, draftBuilder, draftValidator, docNumbers, () -> null);
    }

    @Autowired
    public Planner(BankClient bank, CounterpartyResolver resolver, DraftBuilder draftBuilder,
                   DraftValidator draftValidator, DocNumberAllocator docNumbers,
                   ObjectProvider<ForecastPlanFactory> forecast) {
        this(bank, resolver, draftBuilder, draftValidator, docNumbers, (Supplier<ForecastPlanFactory>) forecast::getIfAvailable);
    }

    Planner(BankClient bank, CounterpartyResolver resolver, DraftBuilder draftBuilder,
            DraftValidator draftValidator, DocNumberAllocator docNumbers, Supplier<ForecastPlanFactory> forecast) {
        this.repeatPayment = new RepeatPaymentSteps(bank, resolver, draftBuilder, draftValidator, docNumbers);
        this.lookup = new LookupSteps(bank, repeatPayment);
        this.forecast = forecast;
    }

    public Optional<Plan> planFor(Intent intent) {
        return switch (intent) {
            case REPEAT_PAYMENT -> Optional.of(new Plan(intent, repeatPayment.steps()));
            case CREATE_PAYMENT -> Optional.of(new Plan(intent, repeatPayment.createSteps()));
            case FIND_PAYMENT -> Optional.of(new Plan(intent, lookup.findSteps()));
            case BALANCE -> Optional.of(new Plan(intent, lookup.balanceSteps()));
            case STATUS_CHECK -> Optional.of(new Plan(intent, lookup.statusSteps()));
            case FORECAST -> Optional.of(new Plan(intent, forecastSteps()));
            default -> Optional.empty();
        };
    }

    private List<Step> forecastSteps() {
        ForecastPlanFactory factory = forecast.get();
        return factory != null ? factory.steps() : List.of(new Step(FORECAST_UNAVAILABLE_STEP, Planner::forecastUnavailable));
    }

    /** Модуля прогноза нет: ни одной цифры не выдумываем, пробел в трассе, альтернатива — остаток и платежи. */
    private static StepResult forecastUnavailable(ExecutionContext ctx) {
        ctx.trace().gap("Прогноз пока недоступен: модуль прогноза не подключён. Вывод «хватит / не хватит» не сделан, "
                + "цифр прогноза нет");
        ctx.setAnswer("Прогноз пока недоступен: эта функция ещё не подключена, поэтому ни «хватит», ни «не хватит» "
                + "сказать не могу. Могу показать текущий остаток по счетам и последние платежи.");
        ctx.suggest("Какой у меня остаток?");
        ctx.suggest("Найди последний платёж");
        return StepResult.ok();
    }
}
