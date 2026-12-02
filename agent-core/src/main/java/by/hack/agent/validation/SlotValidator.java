package by.hack.agent.validation;

import by.hack.agent.nlu.Intent;
import by.hack.agent.nlu.ParsedRequest;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Проверка слотов запроса (контракт E) до построения плана: модель и FallbackParser значения не проверяют,
 * это делает код. Две группы проблем:
 * - значение есть, но некорректно (сумма не число / ≤ 0 / больше двух знаков, дата не YYYY-MM-DD, dateFrom > dateTo);
 * - значение корректно, но сценарий его не поддерживает: например, «повтори платёж астре на 300» — повтор идёт
 *   с прежней суммой, и молча проигнорировать 300 значило бы выдать допущение за желание пользователя
 *   (красная линия 3). Такой запрос — уточнение, черновик не строится. Для повтора нечисловая сумма
 *   («триста», «другую сумму») — тоже не ошибка формата, а просьба сменить сумму: ответ тот же.
 */
@Component
public class SlotValidator {

    /** Проблема слота: slot — имя поля контракта E, problem — текст для пользователя. */
    public record SlotProblem(String slot, String problem) {}

    static final int MAX_COUNTERPARTY_LENGTH = 200;
    private static final Pattern AMOUNT = Pattern.compile("-?\\d+(\\.\\d+)?");

    public List<SlotProblem> validate(ParsedRequest r) {
        List<SlotProblem> problems = new ArrayList<>();
        checkFormats(r, problems);
        if (r.intent() == Intent.REPEAT_PAYMENT && problems.isEmpty()) {
            checkRepeatSupports(r, problems);
        }
        return problems;
    }

    private static void checkFormats(ParsedRequest r, List<SlotProblem> problems) {
        if (r.counterparty() != null && r.counterparty().length() > MAX_COUNTERPARTY_LENGTH) {
            problems.add(new SlotProblem("counterparty", "Название получателя слишком длинное."));
        }
        if (r.amount() != null) {
            String a = r.amount().strip();
            if (!AMOUNT.matcher(a).matches()) {
                // «на триста», «другую сумму», «1500, 500»: для повтора это не ошибка формата, а просьба
                // сменить сумму — на неё отвечает checkRepeatSupports
                if (r.intent() != Intent.REPEAT_PAYMENT) {
                    problems.add(new SlotProblem("amount", "Сумма «" + r.amount() + "» не похожа на число."));
                }
            } else {
                BigDecimal value = new BigDecimal(a);
                if (value.signum() <= 0) {
                    problems.add(new SlotProblem("amount", "Сумма должна быть больше нуля, а указано " + a + "."));
                } else if (value.stripTrailingZeros().scale() > 2) {
                    problems.add(new SlotProblem("amount", "В сумме не может быть больше двух знаков после точки (копейки)."));
                }
            }
        }
        LocalDate from = date(r.dateFrom(), "dateFrom", problems);
        LocalDate to = date(r.dateTo(), "dateTo", problems);
        if (from != null && to != null && from.isAfter(to)) {
            problems.add(new SlotProblem("dateFrom", "Начало периода позже его конца."));
        }
    }

    /** Повтор платежа берёт реквизиты и сумму из прошлого документа; другие слоты он применить не может. */
    private static void checkRepeatSupports(ParsedRequest r, List<SlotProblem> problems) {
        if (r.amount() != null) {
            String a = r.amount().strip();
            String said = AMOUNT.matcher(a).matches() ? "а вы указали " + a + "."
                    : a.isEmpty() ? "а в запросе есть указание на другую сумму."
                    : "а в запросе указано «" + a + "».";
            problems.add(new SlotProblem("amount", "Повторить платёж я могу только с прежней суммой, " + said
                    + " Изменять сумму при повторе я пока не умею."));
        }
        if (r.purpose() != null) {
            problems.add(new SlotProblem("purpose", "Повторить платёж я могу только с прежним назначением."));
        }
        if (r.dateFrom() != null || r.dateTo() != null || r.documentRef() != null) {
            problems.add(new SlotProblem(r.documentRef() != null ? "documentRef" : "dateFrom",
                    "Повторяю только последний платёж получателю; выбрать платёж по дате или номеру я пока не умею."));
        }
    }

    private static LocalDate date(String raw, String slot, List<SlotProblem> problems) {
        if (raw == null) {
            return null;
        }
        try {
            return LocalDate.parse(raw.strip());
        } catch (DateTimeParseException e) {
            problems.add(new SlotProblem(slot, "Дата «" + raw + "» не распознана."));
            return null;
        }
    }
}
