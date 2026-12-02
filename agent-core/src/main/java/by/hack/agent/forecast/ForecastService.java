package by.hack.agent.forecast;

import by.hack.agent.bank.BankApiException;
import by.hack.agent.bank.BankClient;
import by.hack.agent.bank.BankClient.DocumentFilter;
import by.hack.agent.bank.PaydocAttr;
import by.hack.agent.bank.dto.BalanceDto;
import by.hack.agent.bank.dto.ClientDto;
import by.hack.agent.bank.dto.DocumentDto;
import by.hack.agent.execution.ExecutionContext;
import by.hack.agent.execution.Step;
import by.hack.agent.execution.StepResult;
import by.hack.agent.validation.IbanValidator;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * Прогноз «хватит ли денег до конца периода» (FORECAST, DAY2 J2.9). Только GET, черновик не создаётся.
 *
 * Алгоритм (каждый вывод — в трассу как факт / допущение / пробел):
 * 1. Остатки всех счетов клиента в BYN (сумма = стартовая точка). Счёт не в BYN не учитывается (факт).
 * 2. История платёжных документов за 3 полных прошлых месяца и текущий месяц.
 * 3. Регулярное списание — получатель (по наименованию), которому платили (статус «Принят банком» / «Исполнен»)
 *    минимум в 2 из 3 прошлых месяцев. Ожидаемая сумма — медиана помесячных сумм, ожидаемый день — медиана дней.
 *    Если в текущем месяце платёж уже был — не ожидается. Если ожидаемый день позже конца периода — не ожидается.
 * 4. Документы текущего месяца в статусе «Принят банком» (не исполнены): списание ещё может произойти —
 *    консервативно вычитаем их (допущение).
 * 5. Запас = остаток − ожидаемые списания. Поступлений в API нет → пробел (реальный остаток может быть больше).
 */
@Component
public class ForecastService implements ForecastPlanFactory {

    static final String GET_BALANCES = "Получить остатки счетов";
    static final String GET_HISTORY = "Загрузить историю платежей";
    static final String DETECT = "Найти регулярные списания";
    static final String CALC = "Посчитать прогноз";

    static final String BYN = "933";
    static final int STATUS_ACCEPTED = 17020;
    static final int STATUS_EXECUTED = 17041;
    static final int HISTORY_MONTHS = 3;
    static final int MIN_MONTHS = 2;
    private static final int PAGE = 100;
    private static final int MAX_PAGES = 20;
    private static final DateTimeFormatter DOC_DATE = DateTimeFormatter.ofPattern("dd.MM.yyyy");
    private static final DateTimeFormatter MONTH = DateTimeFormatter.ofPattern("LLLL yyyy", Locale.of("ru"));

    private final BankClient bank;

    public ForecastService(BankClient bank) {
        this.bank = bank;
    }

    /** Ожидаемое списание до конца периода. */
    record Expected(String who, BigDecimal amount, LocalDate date, String why) {}

    /** Состояние одного запроса: шаги создаются заново на каждый запрос. */
    private static final class State {
        LocalDate end;
        BigDecimal total = BigDecimal.ZERO;
        int bynAccounts;
        boolean balancesIncomplete;
        List<DocumentDto> docs = List.of();
        final List<Expected> expected = new ArrayList<>();
    }

    @Override
    public List<Step> steps() {
        State s = new State();
        return List.of(
                new Step(GET_BALANCES, ctx -> balances(ctx, s)),
                new Step(GET_HISTORY, ctx -> history(ctx, s)),
                new Step(DETECT, ctx -> detect(ctx, s)),
                new Step(CALC, ctx -> calc(ctx, s)));
    }

    // ------------------------------------------------------------------ 1
    private StepResult balances(ExecutionContext ctx, State s) {
        s.end = periodEnd(ctx);
        if (s.end.isBefore(ctx.today())) {
            ctx.trace().clarification("Конец периода " + ru(s.end) + " уже прошёл: прогноз строится только вперёд");
            ctx.suggest("Хватит денег до конца месяца?");
            return StepResult.empty("Период прогноза закончился " + ru(s.end) + ". Назовите дату в будущем, "
                    + "например «хватит денег до конца месяца?».");
        }
        String path = "GET /api/v1/clients/" + ctx.clientId();
        ClientDto client;
        try {
            client = bank.getClient(ctx.clientId());
        } catch (BankApiException e) {
            return unavailable(ctx, path, e, "получить список счетов",
                    "Не могу построить прогноз: список ваших счетов сейчас недоступен. Попробуйте позже");
        }
        ctx.setClient(client);
        List<String> accounts = client.accounts() == null ? List.of() : client.accounts();
        if (accounts.isEmpty()) {
            ctx.trace().gap("В профиле клиента нет ни одного счёта");
            return StepResult.empty("В вашем профиле в банке нет ни одного счёта — прогнозировать нечего.");
        }
        ctx.trace().fact("Счета клиента: " + String.join(", ", accounts), path + " → accounts");
        int failed = 0;
        BankApiException last = null;
        for (String account : accounts) {
            if (!IbanValidator.isValid(account)) {
                ctx.trace().gap("Контрольные разряды IBAN счёта " + account
                        + " не сходятся — расхождение в данных банка; остаток учитываю как есть");
            }
            BalanceDto b;
            try {
                b = ctx.cachedBalance(account) != null ? ctx.cachedBalance(account) : bank.getBalance(account);
                ctx.cacheBalance(account, b);
            } catch (BankApiException e) {
                failed++;
                last = e;
                s.balancesIncomplete = true;
                ctx.trace().gap("Остаток по счёту " + account + " не получен (ошибка " + code(e)
                        + "): прогноз неполный, реальная сумма может быть больше");
                continue;
            }
            String src = "GET /api/v1/accounts/" + account + "/balance → balance, currency.code";
            String cur = b.currency() == null ? null : b.currency().code();
            BigDecimal value = decimal(b.balance());
            if (!BYN.equals(cur) || value == null) {
                ctx.trace().fact("Счёт " + account + " не в BYN (" + (b.currency() == null ? "?" : b.currency().alphaCode())
                        + " " + b.balance() + ") — в прогнозе в BYN не учитываю", src);
                continue;
            }
            ctx.trace().fact("Остаток на счёте " + account + ": " + b.balance() + " BYN", src);
            s.total = s.total.add(value);
            s.bynAccounts++;
        }
        if (failed == accounts.size()) {
            return unavailable(ctx, "GET /api/v1/accounts/{счёт}/balance", last,
                    "получить остаток ни по одному из счетов",
                    "Не могу построить прогноз: банк сейчас не отвечает на запрос остатка. Попробуйте чуть позже "
                            + "или посмотрите последние платежи");
        }
        if (s.bynAccounts == 0) {
            ctx.trace().gap("Нет ни одного счёта в BYN с известным остатком");
            return StepResult.empty("Не нашёл счетов в BYN с известным остатком — прогноз в BYN построить не из чего.");
        }
        ctx.trace().fact("Итого остаток в BYN: " + money(s.total) + " BYN",
                "агент: сумма balance по счетам с currency.code=933");
        return StepResult.ok();
    }

    // ------------------------------------------------------------------ 2
    private StepResult history(ExecutionContext ctx, State s) {
        LocalDate from = YearMonth.from(ctx.today()).minusMonths(HISTORY_MONTHS).atDay(1);
        LocalDate to = ctx.today();
        String path = "/api/v1/clients/" + ctx.clientId() + "/documents";
        List<DocumentDto> all = new ArrayList<>();
        try {
            for (int page = 0; page < MAX_PAGES; page++) {
                List<DocumentDto> chunk = bank.getDocuments(ctx.clientId(),
                        new DocumentFilter("PAYDOCBY", null, from, to, null, PAGE, page * PAGE));
                all.addAll(chunk);
                if (chunk.size() < PAGE) {
                    break;
                }
            }
        } catch (BankApiException e) {
            ctx.suggest("Какой у меня остаток?");
            return unavailable(ctx, "GET " + path, e, "получить историю платежей (без неё регулярные списания не найти)",
                    "Не могу построить прогноз: история платежей сейчас недоступна. Могу показать текущий остаток");
        }
        s.docs = all;
        ctx.trace().fact("Платёжных документов с " + ru(from) + " по " + ru(to) + ": " + all.size(),
                "GET " + path + "?docType=PAYDOCBY&dateFrom=" + from + "&dateTo=" + to);
        return StepResult.ok();
    }

    // ------------------------------------------------------------------ 3
    private StepResult detect(ExecutionContext ctx, State s) {
        YearMonth current = YearMonth.from(ctx.today());
        YearMonth first = current.minusMonths(HISTORY_MONTHS);
        String src = "GET /api/v1/clients/" + ctx.clientId() + "/documents → ";

        // получатель → (месяц → сумма за месяц), дни платежей, отображаемое имя
        Map<String, TreeMap<YearMonth, BigDecimal>> byMonth = new LinkedHashMap<>();
        Map<String, List<Integer>> days = new LinkedHashMap<>();
        Map<String, String> names = new LinkedHashMap<>();
        Map<String, List<DocumentDto>> thisMonth = new LinkedHashMap<>();

        for (DocumentDto d : s.docs) {
            LocalDate date = date(d);
            BigDecimal amount = decimal(d.attribute(PaydocAttr.AMOUNT));
            String name = d.attribute(PaydocAttr.CONTRAGENT);
            int status = d.status() == null ? 0 : d.status().id();
            if (date == null || amount == null || name == null || name.isBlank()) {
                continue;
            }
            String key = key(name);
            names.putIfAbsent(key, name.strip());
            YearMonth ym = YearMonth.from(date);
            if (ym.equals(current)) {
                if (status == STATUS_ACCEPTED || status == STATUS_EXECUTED) {
                    thisMonth.computeIfAbsent(key, k -> new ArrayList<>()).add(d);
                }
                if (status == STATUS_ACCEPTED) {
                    s.expected.add(new Expected(name.strip(), amount, date, "документ № " + d.attribute(PaydocAttr.DOC_NUMBER)
                            + " от " + ru(date) + " принят банком, но ещё не исполнен"));
                    ctx.trace().fact("Документ № " + d.attribute(PaydocAttr.DOC_NUMBER) + " от " + ru(date) + " на "
                                    + money(amount) + " BYN (" + name.strip() + ") в статусе «Принят банком»",
                            src + "документ " + d.id() + ", status.id=" + STATUS_ACCEPTED + ", " + PaydocAttr.AMOUNT);
                    ctx.trace().assumption("Документ № " + d.attribute(PaydocAttr.DOC_NUMBER)
                            + " принят, но не исполнен: не знаю, списан ли он уже с остатка, поэтому вычитаю его (осторожная оценка)");
                }
                continue;
            }
            if (ym.isBefore(first) || (status != STATUS_ACCEPTED && status != STATUS_EXECUTED)) {
                continue; // черновики и отклонённые не говорят о регулярности
            }
            byMonth.computeIfAbsent(key, k -> new TreeMap<>()).merge(ym, amount, BigDecimal::add);
            days.computeIfAbsent(key, k -> new ArrayList<>()).add(date.getDayOfMonth());
        }

        int regular = 0;
        for (var e : byMonth.entrySet()) {
            String key = e.getKey();
            String name = names.get(key);
            TreeMap<YearMonth, BigDecimal> months = e.getValue();
            if (months.size() < MIN_MONTHS) {
                continue;
            }
            regular++;
            List<String> history = new ArrayList<>();
            months.forEach((ym, sum) -> history.add(MONTH.format(ym) + " — " + money(sum)));
            BigDecimal median = median(new ArrayList<>(months.values()));
            int day = (int) Math.round(medianInt(days.get(key)));
            LocalDate when = current.atDay(Math.min(day, current.lengthOfMonth()));
            ctx.trace().fact("Регулярный платёж " + name + ": " + months.size() + " из " + HISTORY_MONTHS + " мес. ("
                    + String.join("; ", history) + " BYN), обычно около " + day + "-го числа", src + PaydocAttr.CONTRAGENT
                    + ", " + PaydocAttr.DOC_DATE + ", " + PaydocAttr.AMOUNT + " (агент сгруппировал по получателю)");
            if (thisMonth.containsKey(key)) {
                DocumentDto paid = thisMonth.get(key).get(0);
                ctx.trace().fact(name + ": в этом месяце уже оплачено (документ № " + paid.attribute(PaydocAttr.DOC_NUMBER)
                        + " от " + paid.attribute(PaydocAttr.DOC_DATE) + ") — повторно не ожидаю", src + "документ " + paid.id());
                continue;
            }
            if (when.isAfter(s.end)) {
                ctx.trace().assumption(name + ": обычно платите около " + day + "-го — это после " + ru(s.end)
                        + ", в прогноз не включаю");
                continue;
            }
            s.expected.add(new Expected(name, median, when.isBefore(ctx.today()) ? ctx.today() : when,
                    "регулярный платёж, медиана за " + months.size() + " мес."));
            ctx.trace().assumption(name + ": в этом месяце платежа ещё не было — ожидаю " + money(median) + " BYN (медиана) "
                    + (when.isBefore(ctx.today()) ? "в ближайшие дни (обычный срок уже прошёл)" : "около " + ru(when)));
        }
        if (regular == 0) {
            ctx.trace().gap("Регулярных платежей (не реже чем в " + MIN_MONTHS + " из " + HISTORY_MONTHS
                    + " прошлых месяцев) не нашёл — прогноз учитывает только уже принятые банком документы");
        }
        return StepResult.ok();
    }

    // ------------------------------------------------------------------ 4
    private StepResult calc(ExecutionContext ctx, State s) {
        BigDecimal out = s.expected.stream().map(Expected::amount).reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal rest = s.total.subtract(out);
        ctx.trace().fact("Ожидаемые списания до " + ru(s.end) + ": " + money(out) + " BYN; остаток после них: "
                + money(rest) + " BYN", "агент: остаток в BYN − сумма ожидаемых списаний");
        ctx.trace().gap("Поступлений (оплат от ваших покупателей) в данных банка нет — реальный остаток может быть больше");
        ctx.trace().gap("Разовые платежи, которых не было в истории, предсказать нельзя — они не учтены");
        if (s.balancesIncomplete) {
            ctx.trace().gap("Остаток получен не по всем счетам — итог занижен");
        }

        StringBuilder sb = new StringBuilder();
        boolean enough = rest.signum() >= 0;
        sb.append("По моей оценке, денег до ").append(ru(s.end))
                .append(enough ? " хватит. " : " может не хватить. ");
        sb.append("Сейчас на счетах в BYN ").append(money(s.total)).append(" BYN. ");
        if (s.expected.isEmpty()) {
            sb.append("Ожидаемых списаний до этой даты не нашёл. ");
        } else {
            sb.append("Ожидаю списания на ").append(money(out)).append(" BYN: ");
            List<String> items = new ArrayList<>();
            for (Expected e : s.expected) {
                items.add(e.who() + " — " + money(e.amount()) + " (" + e.why() + ")");
            }
            sb.append(String.join("; ", items)).append(". ");
        }
        sb.append(enough ? "Останется около " : "Не хватает около ")
                .append(money(rest.abs())).append(" BYN. ");
        sb.append("Это прогноз, а не факт: поступления в данных банка не видны, а регулярные платежи я оцениваю по истории.");
        ctx.setAnswer(sb.toString());
        ctx.suggest("Почему?");
        ctx.suggest("Какой у меня остаток?");
        return StepResult.ok();
    }

    // ------------------------------------------------------------------ вспомогательное

    private static LocalDate periodEnd(ExecutionContext ctx) {
        String raw = ctx.request() == null ? null : ctx.request().dateTo();
        if (raw != null) {
            try {
                return LocalDate.parse(raw.strip());
            } catch (DateTimeParseException ignored) {
                // формат проверяет SlotValidator; сюда битая дата не доходит
            }
        }
        return YearMonth.from(ctx.today()).atEndOfMonth();
    }

    private static StepResult unavailable(ExecutionContext ctx, String endpoint, BankApiException e, String notDone,
                                          String userMessage) {
        boolean retried = e == null || e.status() == 0 || e.status() >= 500;
        String code = e == null ? "?" : code(e);
        ctx.trace().gap("Вызов " + endpoint + " завершился ошибкой " + code + (retried ? " и после повторной попытки" : "")
                + ": не удалось " + notDone);
        ctx.trace().failure("Вызов " + endpoint + " вернул ошибку " + code + (retried ? " дважды (повторил один раз)" : "")
                + ". Не сделано: " + notDone + ". Прогноз не построен, в банк ничего не отправлено");
        ctx.suggest("Какой у меня остаток?");
        ctx.suggest("Найди последний платёж");
        return StepResult.failed(userMessage + ". В банк ничего не отправлено.");
    }

    private static String code(BankApiException e) {
        return e.status() == 0 ? "«нет ответа» (таймаут)" : String.valueOf(e.status());
    }

    /** Ключ группировки получателя: без кавычек, регистра и лишних пробелов («ООО "АСТРА"» = «ООО «Астра»»). */
    static String key(String name) {
        return name.toLowerCase(Locale.ROOT).replaceAll("[\"'«»“”„]", "").replaceAll("\\s+", " ").strip();
    }

    private static LocalDate date(DocumentDto d) {
        String raw = d.attribute(PaydocAttr.DOC_DATE);
        if (raw == null) {
            return null;
        }
        try {
            return LocalDate.parse(raw.strip(), DOC_DATE);
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    private static BigDecimal decimal(String raw) {
        if (raw == null) {
            return null;
        }
        try {
            return new BigDecimal(raw.strip());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    static BigDecimal median(List<BigDecimal> values) {
        List<BigDecimal> v = values.stream().sorted().toList();
        int n = v.size();
        BigDecimal m = n % 2 == 1 ? v.get(n / 2) : v.get(n / 2 - 1).add(v.get(n / 2)).divide(BigDecimal.TWO, 2, RoundingMode.HALF_UP);
        return m.setScale(2, RoundingMode.HALF_UP);
    }

    private static double medianInt(List<Integer> values) {
        List<Integer> v = values.stream().sorted().toList();
        int n = v.size();
        return n % 2 == 1 ? v.get(n / 2) : (v.get(n / 2 - 1) + v.get(n / 2)) / 2.0;
    }

    private static String money(BigDecimal v) {
        return v.setScale(2, RoundingMode.HALF_UP).toPlainString();
    }

    private static String ru(LocalDate d) {
        return d.format(DOC_DATE);
    }
}
