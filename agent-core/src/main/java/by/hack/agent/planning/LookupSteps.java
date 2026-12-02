package by.hack.agent.planning;

import by.hack.agent.bank.BankApiException;
import by.hack.agent.bank.BankClient;
import by.hack.agent.bank.dto.BalanceDto;
import by.hack.agent.bank.dto.ClientDto;
import by.hack.agent.bank.dto.CounterpartyDto;
import by.hack.agent.bank.dto.DocumentDto;
import by.hack.agent.execution.ExecutionContext;
import by.hack.agent.execution.Step;
import by.hack.agent.execution.StepResult;
import by.hack.agent.validation.IbanValidator;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

import static by.hack.agent.bank.PaydocAttr.*;
import static by.hack.agent.planning.RepeatPaymentSteps.*;

/**
 * Операции без черновика (только GET): поиск платежа (FIND_PAYMENT) и остаток (BALANCE). Каждый шаг пишет
 * факты с источником (эндпоинт + поле), допущения и пробелы; ответ собирается в ctx.answer, ResponseComposer
 * возвращает его как ANSWER. Ошибка банка — альтернатива и причина в трассе (RepeatPaymentSteps.bankUnavailable).
 */
class LookupSteps {

    static final String FIND_PAYMENTS = "Найти платежи";
    static final String SHOW_PAYMENT = "Показать результат";
    static final String GET_ACCOUNTS = "Получить счета клиента";
    static final String GET_BALANCES = "Получить остатки";
    static final String SUM_BALANCES = "Посчитать итог";

    private static final DateTimeFormatter RU_DATE = DateTimeFormatter.ofPattern("dd.MM.yyyy");
    private static final int MAX_LISTED = 5;

    private final BankClient bank;
    private final RepeatPaymentSteps payments;

    LookupSteps(BankClient bank, RepeatPaymentSteps payments) {
        this.bank = bank;
        this.payments = payments;
    }

    // ================================================================== FIND_PAYMENT

    List<Step> findSteps() {
        return List.of(
                new Step(FIND_COUNTERPARTY, this::findCounterpartyIfNamed),
                new Step(FIND_PAYMENTS, this::findPayments),
                new Step(SHOW_PAYMENT, this::showPayment));
    }

    /** Получатель не назван — ищем последний платёж любому получателю (это допущение, пишем его). */
    private StepResult findCounterpartyIfNamed(ExecutionContext ctx) {
        String query = ctx.request().counterparty();
        if (query == null || query.isBlank()) {
            ctx.trace().assumption("Получатель не назван — ищу среди платежей всем получателям");
            return StepResult.ok();
        }
        return payments.findCounterparty(ctx, name -> "Найди последний платёж " + name);
    }

    private StepResult findPayments(ExecutionContext ctx) {
        LocalDate from = date(ctx.request().dateFrom());
        LocalDate to = date(ctx.request().dateTo());
        String period = periodText(from, to);
        List<DocumentDto> all;
        try {
            all = loadPayments(bank, ctx, from, to);
        } catch (BankApiException e) {
            ctx.suggest("Какой у меня остаток?");
            return bankUnavailable(ctx, "GET " + documentsPath(ctx), e, "получить историю платежей",
                    "Не могу найти платежи: история документов сейчас недоступна. Попробуйте позже");
        }
        CounterpartyDto cp = ctx.counterparty();
        String ref = ctx.request().documentRef();
        List<DocumentDto> matched = all.stream()
                .filter(d -> cp == null || isTo(d, cp))
                .filter(d -> ref == null || ref.strip().equals(nvl(d.attribute(DOC_NUMBER)).strip())
                        || ref.strip().equals(String.valueOf(d.id())))
                .toList();
        String query = "GET " + documentsPath(ctx) + "?docType=PAYDOCBY"
                + (from != null ? "&dateFrom=" + from : "") + (to != null ? "&dateTo=" + to : "");
        ctx.trace().fact("Платёжных документов " + period + ": " + all.size()
                        + (cp != null ? ", из них в адрес " + cp.name() + ": " + matched.size() : "")
                        + (ref != null ? ", с номером " + ref + ": " + matched.size() : ""),
                query + (cp != null ? "; фильтр по " + CONTRAGENT_UNP + " / " + CONTRAGENT
                        + " выполнил агент (в API фильтра по контрагенту нет)" : ""));
        ctx.setFound(matched);
        if (matched.isEmpty()) {
            return emptySearch(ctx, cp, ref, period, from != null || to != null);
        }
        return StepResult.ok();
    }

    /** Пусто: не ошибка, а предложение — другой период, всё время, другой контрагент (DAY2 J1.10). */
    private StepResult emptySearch(ExecutionContext ctx, CounterpartyDto cp, String ref, String period, boolean hasPeriod) {
        String who = cp != null ? " в адрес " + cp.name() : "";
        String what = ref != null ? "Платёж № " + ref + who + " " + period + " не найден"
                : (hasPeriod ? "За этот период (" + period.replaceFirst("^за ", "") + ") платежей" + who + " нет"
                : "Платежей" + who + " в истории нет");
        ctx.trace().gap(what);
        ctx.trace().clarification(what + ": подставлять другой период или получателя за вас я не стал — уточните, где искать");
        String name = cp != null ? " " + cp.name() : "";
        if (hasPeriod) {
            ctx.suggest("Найди последний платёж" + name + " за 3 месяца");
            ctx.suggest("Найди последний платёж" + name + " за всё время");
        }
        ctx.suggest(cp != null ? "Найди последний платёж" : "Какой у меня остаток?");
        if (cp != null) {
            ctx.suggest("Переведи " + cp.name());
        }
        List<String> options = new ArrayList<>();
        if (hasPeriod) {
            options.add("за 3 месяца");
            options.add("за всё время");
        }
        if (cp != null) {
            options.add("по другому контрагенту");
        }
        return StepResult.empty(what + "." + (options.isEmpty() ? "" : " Можно поискать " + String.join(", ", options) + ".")
                + (cp != null && !hasPeriod ? " Или подготовить новый платёж " + cp.name() + "." : ""));
    }

    private StepResult showPayment(ExecutionContext ctx) {
        List<DocumentDto> found = new ArrayList<>(ctx.found());
        Comparator<DocumentDto> byDate = Comparator
                .comparing((DocumentDto d) -> docDate(d), Comparator.nullsFirst(Comparator.naturalOrder()))
                .thenComparingLong(DocumentDto::id);
        found.sort(byDate.reversed());
        DocumentDto last = found.get(0);
        ctx.setLastDocument(last);
        String src = "GET " + documentsPath(ctx) + " → документ " + last.id() + ", ";
        ctx.trace().fact("Документ № " + nvl(last.attribute(DOC_NUMBER)) + " от " + nvl(last.attribute(DOC_DATE)),
                src + DOC_NUMBER + ", " + DOC_DATE);
        ctx.trace().fact("Получатель: " + nvl(last.attribute(CONTRAGENT)), src + CONTRAGENT);
        ctx.trace().fact("Сумма: " + nvl(last.attribute(AMOUNT)) + " BYN", src + AMOUNT);
        ctx.trace().fact("Назначение: " + nvl(last.attribute(PAYMENT_PURPOSE)), src + PAYMENT_PURPOSE);
        ctx.trace().fact("Статус: " + statusName(last), src + "status.name");
        if (last.attribute(DATE_EXECUTION) != null) {
            ctx.trace().fact("Исполнен " + last.attribute(DATE_EXECUTION), src + DATE_EXECUTION);
        }
        CounterpartyDto cp = ctx.counterparty();
        if (cp != null) {
            String unp = last.attribute(CONTRAGENT_UNP);
            if (unp != null && cp.unp() != null && !unp.trim().equals(cp.unp().trim())) {
                ctx.trace().gap("УНП получателя в документе (" + unp.trim() + ") не совпадает со справочником ("
                        + cp.unp() + "): документ отнесён к " + cp.name() + " по названию");
            }
        }
        if (docDate(last) == null) {
            ctx.trace().assumption("У документа " + last.id() + " нет корректной даты; «последний» выбран по номеру в системе");
        }
        found.stream().skip(1).limit(MAX_LISTED - 1).forEach(d -> ctx.trace().fact("Ранее: № " + nvl(d.attribute(DOC_NUMBER))
                        + " от " + nvl(d.attribute(DOC_DATE)) + " на " + nvl(d.attribute(AMOUNT)) + " BYN, «" + statusName(d) + "»",
                "GET " + documentsPath(ctx) + " → документ " + d.id() + ", " + DOC_NUMBER + ", " + DOC_DATE + ", " + AMOUNT));

        StringBuilder sb = new StringBuilder(found.size() == 1 ? "Нашёл платёж" : "Последний платёж");
        if (cp != null) {
            sb.append(' ').append(cp.name());
        }
        sb.append(": документ № ").append(nvl(last.attribute(DOC_NUMBER)))
                .append(" от ").append(nvl(last.attribute(DOC_DATE)))
                .append(" на ").append(nvl(last.attribute(AMOUNT))).append(" BYN");
        if (cp == null) {
            sb.append(", получатель ").append(nvl(last.attribute(CONTRAGENT)));
        }
        sb.append(", назначение «").append(nvl(last.attribute(PAYMENT_PURPOSE))).append("», статус «")
                .append(statusName(last)).append("».");
        if (found.size() > 1) {
            sb.append(" Всего найдено платежей: ").append(found.size()).append('.');
        }
        sb.append(" Источник — история документов банка (GET ").append(documentsPath(ctx)).append(").");
        ctx.setAnswer(sb.toString());
        if (cp != null) {
            ctx.suggest("Повтори последний платёж " + cp.name());
        }
        ctx.suggest("Почему?");
        return StepResult.ok();
    }

    // ================================================================== BALANCE

    List<Step> balanceSteps() {
        return List.of(
                new Step(GET_ACCOUNTS, this::getAccounts),
                new Step(GET_BALANCES, this::getBalances),
                new Step(SUM_BALANCES, this::sumBalances));
    }

    private StepResult getAccounts(ExecutionContext ctx) {
        String path = "GET /api/v1/clients/" + ctx.clientId();
        ClientDto client;
        try {
            client = bank.getClient(ctx.clientId());
        } catch (BankApiException e) {
            ctx.suggest("Найди последний платёж");
            return bankUnavailable(ctx, path, e, "получить список счетов",
                    "Не могу узнать остаток: список ваших счетов сейчас недоступен. Попробуйте позже");
        }
        ctx.setClient(client);
        List<String> accounts = client.accounts() == null ? List.of() : client.accounts();
        if (accounts.isEmpty()) {
            ctx.trace().gap("В профиле клиента нет ни одного счёта");
            return StepResult.empty("В вашем профиле в банке нет ни одного счёта, показать остаток нечего.");
        }
        ctx.trace().fact("Счета клиента: " + String.join(", ", accounts), path + " → accounts");
        accounts.stream().filter(a -> !IbanValidator.isValid(a)).forEach(a -> ctx.trace().gap("Контрольные разряды IBAN счёта "
                + a + " не сходятся — расхождение в данных банка; остаток показываю как есть"));
        return StepResult.ok();
    }

    private StepResult getBalances(ExecutionContext ctx) {
        List<String> accounts = ctx.client().accounts();
        int failed = 0;
        BankApiException lastError = null;
        for (String account : accounts) {
            try {
                BalanceDto b = bank.getBalance(account);
                ctx.cacheBalance(account, b);
                ctx.trace().fact("Остаток на счёте " + account + ": " + b.balance() + " " + alpha(b),
                        "GET /api/v1/accounts/" + account + "/balance → balance, currency");
            } catch (BankApiException e) {
                failed++;
                lastError = e;
                ctx.trace().gap("Остаток по счёту " + account + " не получен: банк ответил ошибкой "
                        + (e.status() == 0 ? "«нет ответа»" : e.status()) + " и после повторной попытки. "
                        + "Итог по счетам неполный, реальная сумма может быть больше");
            }
        }
        if (failed == accounts.size()) {
            ctx.suggest("Найди последний платёж");
            ctx.suggest("Какой у меня остаток?");
            return bankUnavailable(ctx, "GET /api/v1/accounts/{счёт}/balance", lastError,
                    "получить остаток ни по одному из счетов (" + accounts.size() + ")",
                    "Не могу показать остаток: банк сейчас не отвечает на запрос остатка. Попробуйте чуть позже "
                            + "или посмотрите последние платежи");
        }
        return StepResult.ok();
    }

    private StepResult sumBalances(ExecutionContext ctx) {
        List<String> accounts = ctx.client().accounts();
        BigDecimal total = BigDecimal.ZERO;
        List<String> lines = new ArrayList<>();
        List<String> missing = new ArrayList<>();
        int byn = 0;
        for (String account : accounts) {
            BalanceDto b = ctx.cachedBalance(account);
            if (b == null) {
                missing.add(account);
                continue;
            }
            lines.add(account + " — " + b.balance() + " " + alpha(b));
            BigDecimal value = decimal(b.balance());
            if (b.currency() != null && PayerAccounts.BYN_CODE.equals(b.currency().code()) && value != null) {
                total = total.add(value);
                byn++;
            }
        }
        StringBuilder sb = new StringBuilder("Остатки на ").append(ctx.today().format(RU_DATE)).append(": ")
                .append(String.join("; ", lines)).append('.');
        if (byn > 0) {
            String sum = total.setScale(2, java.math.RoundingMode.UNNECESSARY).toPlainString();
            ctx.trace().fact("Итого по счетам в BYN: " + sum + " BYN",
                    "агент: сумма balance по счетам с currency.code=933 (GET /api/v1/accounts/{счёт}/balance)");
            sb.append(" Итого в BYN: ").append(sum).append(" BYN");
            sb.append(missing.isEmpty() ? "." : " — неполный итог: нет данных по " + String.join(", ", missing) + ".");
        }
        if (!missing.isEmpty()) {
            sb.append(" По счёту ").append(String.join(", ", missing))
                    .append(" банк не ответил, остаток не показан — спросите ещё раз чуть позже.");
        }
        ctx.trace().assumption("Остаток на момент запроса; он меняется с каждым списанием и поступлением");
        ctx.setAnswer(sb.toString());
        ctx.suggest("Хватит денег до конца месяца?");
        return StepResult.ok();
    }

    // ================================================================== STATUS_CHECK

    static final String FIND_DOCUMENT = "Найти документ";
    static final String EXPLAIN_STATUS = "Объяснить статус";
    static final String PATH = "Путь документа: Черновик → Готов к подписанию → Принят банком → Исполнен (или Отклонён).";

    List<Step> statusSteps() {
        return List.of(
                new Step(FIND_DOCUMENT, this::findDocument),
                new Step(EXPLAIN_STATUS, this::explainStatus));
    }

    /**
     * Какой документ: названный номер (documentRef) → документ, отправленный в этой сессии → последний платёж
     * получателю (если назван) → последний платёж клиента. Выбор без явного номера — допущение в трассе.
     */
    private StepResult findDocument(ExecutionContext ctx) {
        String query = ctx.request().counterparty();
        if (query != null && !query.isBlank()) {
            StepResult cp = payments.findCounterparty(ctx, name -> "Что с платежом " + name + "?");
            if (cp.kind() != StepResult.Kind.OK) {
                return cp;
            }
        }
        List<DocumentDto> all;
        try {
            all = loadPayments(bank, ctx, null, null);
        } catch (BankApiException e) {
            return bankUnavailable(ctx, "GET " + documentsPath(ctx), e, "найти документ и узнать его статус",
                    "Не могу узнать статус: история документов сейчас недоступна. Попробуйте позже");
        }
        String src = "GET " + documentsPath(ctx) + "?docType=PAYDOCBY";
        Comparator<DocumentDto> byDate = Comparator
                .comparing((DocumentDto d) -> docDate(d), Comparator.nullsFirst(Comparator.naturalOrder()))
                .thenComparingLong(DocumentDto::id);
        String ref = ctx.request().documentRef();
        DocumentDto doc;
        if (ref != null) {
            doc = all.stream().filter(d -> ref.strip().equals(nvl(d.attribute(DOC_NUMBER)).strip())
                    || ref.strip().equals(String.valueOf(d.id()))).max(byDate).orElse(null);
            if (doc == null) {
                ctx.trace().gap("Документа № " + ref + " нет среди платёжных документов клиента (" + all.size() + ")");
                ctx.trace().clarification("Документа с номером " + ref + " нет в истории: проверьте номер");
                ctx.suggest("Что с моим платежом?");
                ctx.suggest("Найди последний платёж");
                return StepResult.empty("Документ № " + ref + " не нашёл среди ваших платёжных документов. Проверьте номер.");
            }
            ctx.trace().fact("Документ № " + ref + " найден (id " + doc.id() + ")", src + " → id, " + DOC_NUMBER);
        } else if (ctx.sessionDocumentId() != null && ctx.counterparty() == null
                && all.stream().anyMatch(d -> d.id() == ctx.sessionDocumentId())) {
            doc = all.stream().filter(d -> d.id() == ctx.sessionDocumentId()).findFirst().orElseThrow();
            ctx.trace().fact("Документ id " + doc.id() + " отправлен в банк в этой сессии", src + " → id");
            ctx.trace().assumption("Номер не назван — беру документ, который вы отправили в этом разговоре");
        } else {
            CounterpartyDto cp = ctx.counterparty();
            doc = all.stream().filter(d -> cp == null || isTo(d, cp)).max(byDate).orElse(null);
            if (doc == null) {
                ctx.trace().gap(cp == null ? "У клиента нет платёжных документов" : "Платежей в адрес " + cp.name() + " нет");
                ctx.suggest("Найди последний платёж");
                return StepResult.empty(cp == null ? "Платёжных документов у вас пока нет, проверять нечего."
                        : "Платежей в адрес " + cp.name() + " не нашёл.");
            }
            ctx.trace().assumption("Номер документа не назван — беру последний по дате платёж"
                    + (cp == null ? " клиента" : " в адрес " + cp.name()));
        }
        ctx.setLastDocument(doc);
        return StepResult.ok();
    }

    private StepResult explainStatus(ExecutionContext ctx) {
        DocumentDto d = ctx.lastDocument();
        String src = "GET " + documentsPath(ctx) + " → документ " + d.id() + ", ";
        String number = nvl(d.attribute(DOC_NUMBER));
        ctx.trace().fact("Документ № " + number + " от " + nvl(d.attribute(DOC_DATE)) + " на " + nvl(d.attribute(AMOUNT))
                + " BYN, получатель " + nvl(d.attribute(CONTRAGENT)), src + DOC_NUMBER + ", " + DOC_DATE + ", " + AMOUNT + ", " + CONTRAGENT);
        if (d.status() == null) {
            ctx.trace().gap("Банк не вернул статус документа " + d.id());
            ctx.setAnswer("Документ № " + number + " найден, но банк не сообщил его статус. " + PATH
                    + " Уточнить этап сейчас не могу — спросите ещё раз чуть позже.");
            return StepResult.ok();
        }
        ctx.trace().fact("Статус: «" + d.status().name() + "» (id " + d.status().id() + ")", src + "status.id, status.name");
        String received = d.attribute(DATE_RECEIVED);
        String executed = d.attribute(DATE_EXECUTION);
        if (received != null) {
            ctx.trace().fact("Принят банком " + received, src + DATE_RECEIVED);
        }
        if (executed != null) {
            ctx.trace().fact("Исполнен " + executed, src + DATE_EXECUTION);
        }
        String stage = switch (d.status().id()) {
            case 17001 -> "Это черновик: документ создан, но не заполнен и не подписан. На исполнение в банк он не отправлен.";
            case 17010 -> "Реквизиты заполнены, документ ждёт подписи. Пока его не подписали, банк его не исполнит.";
            case 17020 -> "Документ принят банком" + (received != null ? " " + received : "") + ". Это ещё не исполнение: "
                    + "дальше проверки банка и межбанковский расчёт. Когда платёж исполнят, статус сменится на «Исполнен».";
            case 17041 -> "Банк исполнил платёж" + (executed != null ? " " + executed : "") + ": списание проведено. "
                    + "Зачисление на счёт получателя подтверждает уже банк получателя.";
            case 17050 -> "Банк отклонил документ" + (d.status().businessDescription() != null
                    ? ": " + d.status().businessDescription() : "") + ". Платёж не исполнен; исправьте причину и отправьте новый документ.";
            default -> "Статус «" + d.status().name() + "» — его этап на пути документа мне неизвестен.";
        };
        if (d.status().id() == 17050 && d.status().businessDescription() == null) {
            ctx.trace().gap("Банк не сообщил причину отклонения");
        }
        if (d.status().id() == 17020) {
            ctx.trace().gap("Принят банком ≠ исполнен: исполнение ещё не подтверждено");
        }
        ctx.setAnswer("Документ № " + number + " от " + nvl(d.attribute(DOC_DATE)) + " на " + nvl(d.attribute(AMOUNT))
                + " BYN (получатель " + nvl(d.attribute(CONTRAGENT)) + "): статус «" + d.status().name() + "». "
                + stage + " " + PATH);
        ctx.suggest("Почему?");
        return StepResult.ok();
    }

    // ================================================================== вспомогательное

    private static String alpha(BalanceDto b) {
        return b.currency() == null || b.currency().alphaCode() == null ? "" : b.currency().alphaCode();
    }

    private static LocalDate date(String iso) {
        return iso == null ? null : LocalDate.parse(iso.strip());
    }

    static String periodText(LocalDate from, LocalDate to) {
        if (from == null && to == null) {
            return "за всё время";
        }
        if (from != null && to != null) {
            return from.equals(to) ? "за " + from.format(RU_DATE) : "за " + from.format(RU_DATE) + "–" + to.format(RU_DATE);
        }
        return from != null ? "с " + from.format(RU_DATE) : "по " + to.format(RU_DATE);
    }

}
