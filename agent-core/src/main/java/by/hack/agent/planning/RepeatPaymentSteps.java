package by.hack.agent.planning;

import by.hack.agent.bank.BankApiException;
import by.hack.agent.bank.BankClient;
import by.hack.agent.bank.BankClient.DocumentFilter;
import by.hack.agent.bank.WriteGuard;
import by.hack.agent.bank.dto.BalanceDto;
import by.hack.agent.bank.dto.ClientDto;
import by.hack.agent.bank.dto.CounterpartyDto;
import by.hack.agent.bank.dto.DocumentDto;
import by.hack.agent.draft.DocNumberAllocator;
import by.hack.agent.draft.DraftBuilder;
import by.hack.agent.draft.DraftField;
import by.hack.agent.draft.FieldSource;
import by.hack.agent.draft.PaymentDraft;
import by.hack.agent.execution.ExecutionContext;
import by.hack.agent.execution.Step;
import by.hack.agent.execution.StepResult;
import by.hack.agent.nlu.CounterpartyMatch;
import by.hack.agent.nlu.CounterpartyResolver;
import by.hack.agent.trace.Trace;
import by.hack.agent.validation.DraftValidator;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.stream.Collectors;

import static by.hack.agent.bank.PaydocAttr.*;

/**
 * Шаги сценария «повтори последний платёж X» (DAY1 J1.3). Каждый шаг пишет в трассу факты с источником
 * (эндпоинт + поле), допущения и пробелы — из них потом собирается ответ и объяснение «почему».
 */
class RepeatPaymentSteps {

    static final String FIND_COUNTERPARTY = "Найти контрагента в справочнике";
    static final String FIND_LAST_PAYMENT = "Найти последний платёж";
    static final String CHECK_REQUISITES = "Проверить реквизиты";
    static final String BUILD_DRAFT = "Сформировать черновик";
    static final String CHECK_BALANCE = "Проверить остаток";
    static final String WAIT_CONFIRMATION = "Ожидание подтверждения";
    static final String CREATE_DOCUMENT = "Создать документ";
    static final String FILL_DOCUMENT = "Заполнить реквизиты";
    static final String SIGN_DOCUMENT = "Подписать и отправить";

    private static final DateTimeFormatter DOC_DATE_FORMAT = DateTimeFormatter.ofPattern("dd.MM.yyyy");
    private static final int PAGE_SIZE = 100;
    private static final int MAX_PAGES = 10;
    private static final int STATUS_ACCEPTED = 17020;
    private static final int STATUS_EXECUTED = 17041;

    private final BankClient bank;
    private final CounterpartyResolver resolver;
    private final DraftBuilder draftBuilder;
    private final DraftValidator draftValidator;
    private final DocNumberAllocator docNumbers;
    private final PayerAccounts payers;

    RepeatPaymentSteps(BankClient bank, CounterpartyResolver resolver, DraftBuilder draftBuilder,
                       DraftValidator draftValidator, DocNumberAllocator docNumbers) {
        this.bank = bank;
        this.resolver = resolver;
        this.draftBuilder = draftBuilder;
        this.draftValidator = draftValidator;
        this.docNumbers = docNumbers;
        this.payers = new PayerAccounts(bank);
    }

    List<Step> steps() {
        return List.of(
                new Step(FIND_COUNTERPARTY, this::findCounterparty),
                new Step(FIND_LAST_PAYMENT, this::findLastPayment),
                new Step(BUILD_DRAFT, this::buildDraft),
                new Step(CHECK_BALANCE, this::checkBalance),
                new Step(WAIT_CONFIRMATION, this::waitConfirmation),
                new Step(CREATE_DOCUMENT, this::createDocument),
                new Step(FILL_DOCUMENT, this::fillDocument),
                new Step(SIGN_DOCUMENT, this::signDocument));
    }

    /**
     * Новый платёж (CREATE_PAYMENT): получатель из справочника → счёт плательщика из профиля → черновик из
     * справочника, профиля и запроса → остаток → подтверждение → те же шаги записи, что у повтора.
     */
    List<Step> createSteps() {
        return List.of(
                new Step(FIND_COUNTERPARTY, ctx -> findCounterparty(ctx, name -> name)),
                new Step(CHECK_REQUISITES, this::checkRequisites),
                new Step(BUILD_DRAFT, this::buildNewDraft),
                new Step(CHECK_BALANCE, this::checkBalance),
                new Step(WAIT_CONFIRMATION, this::waitConfirmation),
                new Step(CREATE_DOCUMENT, this::createDocument),
                new Step(FILL_DOCUMENT, this::fillDocument),
                new Step(SIGN_DOCUMENT, this::signDocument));
    }

    // ------------------------------------------------------------------ 1
    private StepResult findCounterparty(ExecutionContext ctx) {
        return findCounterparty(ctx, name -> "Повтори последний платёж " + name);
    }

    /**
     * Поиск получателя в справочнике. suggestion — как подсказать найденных кандидатов (для повтора — командой
     * «Повтори последний платёж X», для нового платежа — просто названием: оно продолжит ожидающее уточнение).
     * Справочник недоступен — альтернатива «попробуйте позже», без стектрейса (DAY2 J1.10).
     */
    StepResult findCounterparty(ExecutionContext ctx, java.util.function.Function<String, String> suggestion) {
        String query = ctx.request().counterparty();
        if (query == null || query.isBlank()) {
            ctx.trace().gap("В запросе не указан получатель платежа");
            ctx.suggest("Повтори последний платёж <название контрагента>");
            ctx.trace().clarification("В запросе не было получателя: без него не знаю, чей платёж повторить, "
                    + "а выбирать получателя за вас я не вправе");
            return StepResult.empty("Не понял, чей платёж повторить: укажите получателя.");
        }
        String source = "GET " + counterpartiesPath(ctx);
        List<CounterpartyDto> directory;
        try {
            directory = bank.getCounterparties(ctx.clientId(), null, null);
        } catch (BankApiException e) {
            return bankUnavailable(ctx, source, e, "найти получателя «" + query + "» в справочнике контрагентов",
                    "Не могу найти получателя: справочник контрагентов сейчас недоступен. Попробуйте позже");
        }
        return switch (resolver.resolve(query, directory)) {
            case CounterpartyMatch.Found found -> {
                CounterpartyDto cp = found.counterparty();
                ctx.setCounterparty(cp);
                ctx.trace().fact("Получатель: " + cp.name() + ", УНП " + cp.unp(),
                        source + " → counterparty_id=" + cp.counterpartyId() + ", name, unp");
                if (!query.strip().equalsIgnoreCase(cp.name())) {
                    ctx.trace().assumption("«" + query + "» понят как " + cp.name()
                            + " (совпадение названия без учёта падежа и формы собственности)");
                }
                yield StepResult.ok();
            }
            case CounterpartyMatch.NotFound nf -> {
                ctx.trace().gap("Контрагента «" + query + "» нет в справочнике клиента");
                ctx.trace().clarification("Получателя «" + query + "» нет в справочнике контрагентов клиента ("
                        + source + "). Реквизиты беру только из справочника, поэтому без известного получателя "
                        + "платёж не готовлю");
                nf.candidates().forEach(c -> ctx.suggest(suggestion.apply(c.name())));
                yield StepResult.empty("Не нашёл «" + query + "» в справочнике контрагентов."
                        + (nf.candidates().isEmpty() ? "" : " Выберите получателя из подсказок или назовите другого."));
            }
            case CounterpartyMatch.Ambiguous amb -> {
                String names = amb.options().stream().map(CounterpartyDto::name).collect(Collectors.joining(", "));
                ctx.trace().gap("Под «" + query + "» подходят несколько контрагентов: " + names);
                ctx.trace().clarification("Под «" + query + "» подходят несколько контрагентов (" + names
                        + "): выбрать получателя за вас я не вправе");
                amb.options().forEach(c -> ctx.suggest(suggestion.apply(c.name())));
                yield StepResult.empty("Под «" + query + "» подходят несколько контрагентов, уточните какой.");
            }
        };
    }

    /**
     * Ошибка GET банка, после которой шаг продолжать нельзя (AuditingBankClient уже повторил 5xx / таймаут один раз):
     * пробел и причина в трассе (для «почему не получилось?»), пользователю — что не сделано и что можно сделать.
     * Вызывается только до подтверждения, поэтому «в банк ничего не отправлено» здесь всегда верно.
     */
    static StepResult bankUnavailable(ExecutionContext ctx, String endpoint, BankApiException e, String notDone,
                                      String userMessage) {
        boolean retried = e.status() == 0 || e.status() >= 500;
        String code = e.status() == 0 ? "«нет ответа» (таймаут)" : String.valueOf(e.status());
        ctx.trace().gap("Вызов " + endpoint + " завершился ошибкой " + code + (retried ? " и после повторной попытки" : "")
                + ": не удалось " + notDone);
        ctx.trace().failure("Вызов " + endpoint + " вернул ошибку " + code + (retried ? " дважды (повторил один раз)" : "")
                + ". Не сделано: " + notDone + ". В банк ничего не отправлено");
        return StepResult.failed(userMessage + ". В банк ничего не отправлено.");
    }

    // ------------------------------------------------------------------ 2 (новый платёж)
    /**
     * Реквизиты: получатель из справочника (факт с источником), счёт плательщика из профиля клиента (R1, общий
     * выбор). Корректность IBAN / BIC проверит DraftValidator на следующем шаге — ошибка будет у поля.
     */
    private StepResult checkRequisites(ExecutionContext ctx) {
        CounterpartyDto cp = ctx.counterparty();
        ctx.trace().fact("Реквизиты получателя из справочника: счёт " + nvl(cp.account()) + ", BIC " + nvl(cp.bic())
                        + ", банк " + nvl(cp.bank()),
                "GET " + counterpartiesPath(ctx) + " → counterparty_id=" + cp.counterpartyId() + ", account, bic, bank");
        return payers.choose(ctx, null);
    }

    // ------------------------------------------------------------------ 3 (новый платёж)
    private StepResult buildNewDraft(ExecutionContext ctx) {
        List<DocumentDto> payments;
        try {
            payments = loadAllPayments(ctx);
        } catch (BankApiException e) {
            // номер документа — предложение агента; без истории предлагаем 1 и честно пишем об этом
            ctx.trace().gap("История документов недоступна (ошибка " + (e.status() == 0 ? "«нет ответа»" : e.status())
                    + "): номер документа предложен без учёта прошлых номеров, банк может его отвергнуть");
            payments = List.of();
        }
        ctx.setPayments(payments);
        ClientDto client = ctx.client();
        Long creator = payments.stream().map(DocumentDto::customerCreatorId).filter(Objects::nonNull).findFirst().orElse(null);
        PaymentDraft draft = draftBuilder.forNewPayment(ctx.counterparty(), ctx.request().amount(), ctx.request().purpose(),
                ctx.payerAccount(), client == null ? null : client.unp(), ctx.today(),
                docNumbers.next(ctx.clientId(), payments), creator);
        ctx.setDraft(draft);
        draftValidator.validate(draft, ctx.counterparty(), ctx.trace());
        applyPayerChecks(ctx, draft);

        Trace t = ctx.trace();
        t.fact("Сумма " + nvl(draft.value(AMOUNT)) + " BYN и назначение «" + nvl(draft.value(PAYMENT_PURPOSE))
                + "» — из вашего запроса", "агент: слоты amount, purpose");
        if (client != null && client.unp() != null) {
            t.fact("УНП плательщика " + client.unp(), "GET /api/v1/clients/" + ctx.clientId() + " → unp");
        }
        t.assumption("Дата нового документа — сегодня (" + draft.value(DOC_DATE) + "), номер — следующий после максимального ("
                + draft.value(DOC_NUMBER) + ")");
        draft.fields().stream()
                .filter(f -> f.source() == FieldSource.AGENT && !f.key().equals(DOC_DATE) && !f.key().equals(DOC_NUMBER)
                        && !f.key().equals(AMOUNT) && !f.key().equals(PAYMENT_PURPOSE))
                .forEach(f -> t.assumption("«" + f.label() + "» — стандартное значение " + f.value()));
        draft.fields().stream()
                .filter(f -> f.source() == FieldSource.MISSING)
                .forEach(f -> t.gap("Нет значения реквизита «" + f.label() + "»"));
        return StepResult.ok();
    }

    // ------------------------------------------------------------------ 2
    private StepResult findLastPayment(ExecutionContext ctx) {
        CounterpartyDto cp = ctx.counterparty();
        List<DocumentDto> payments;
        try {
            payments = loadAllPayments(ctx);
        } catch (BankApiException e) {
            ctx.suggest("Переведи " + cp.name());
            return bankUnavailable(ctx, "GET " + documentsPath(ctx), e, "найти прошлый платёж в адрес " + cp.name(),
                    "Не могу найти прошлый платёж: история документов сейчас недоступна. Могу подготовить новый платёж "
                            + cp.name() + ", если назовёте сумму и назначение");
        }
        ctx.setPayments(payments);

        List<DocumentDto> toCounterparty = payments.stream().filter(d -> isTo(d, cp)).toList();
        // база для повтора — только платёж, который банк принял или исполнил (не черновик, не отклонённый)
        List<DocumentDto> usable = toCounterparty.stream().filter(RepeatPaymentSteps::isAcceptedPayment).toList();
        ctx.trace().fact("Платёжных документов клиента: " + payments.size()
                        + ", из них в адрес " + cp.name() + ": " + toCounterparty.size()
                        + ", принятых или исполненных: " + usable.size(),
                "агент: GET " + documentsPath(ctx) + "?docType=PAYDOCBY, фильтр по "
                        + CONTRAGENT_UNP + " / " + CONTRAGENT + " и status.id выполнил агент (в API фильтра по контрагенту нет)");
        if (usable.isEmpty()) {
            ctx.trace().gap(toCounterparty.isEmpty()
                    ? "В истории нет платежей в адрес " + cp.name()
                    : "Есть документы в адрес " + cp.name() + ", но ни один не принят и не исполнен банком");
            ctx.suggest("Создать новый платёж " + cp.name());
            return StepResult.empty("Не нашёл ни одного принятого или исполненного платежа в адрес " + cp.name()
                    + ", повторять нечего.");
        }

        Comparator<DocumentDto> byDate = Comparator
                .comparing((DocumentDto d) -> docDate(d), Comparator.nullsFirst(Comparator.naturalOrder()))
                .thenComparingLong(DocumentDto::id);
        DocumentDto last = usable.stream().max(byDate).orElseThrow();
        ctx.setLastDocument(last);
        toCounterparty.stream()
                .filter(d -> !isAcceptedPayment(d) && byDate.compare(d, last) > 0)
                .forEach(d -> ctx.trace().assumption("Более поздний документ " + d.id()
                        + (d.status() == null ? " без статуса" : " в статусе «" + statusName(d) + "»")
                        + " не взят за основу: повторяем только принятые банком или исполненные платежи"));

        String src = "GET " + documentsPath(ctx) + " → документ " + last.id() + ", ";
        ctx.trace().fact("Последний платёж " + cp.name() + ": документ № " + nvl(last.attribute(DOC_NUMBER))
                        + " от " + nvl(last.attribute(DOC_DATE)) + " на " + nvl(last.attribute(AMOUNT)) + " BYN",
                src + DOC_NUMBER + ", " + DOC_DATE + ", " + AMOUNT);
        if (last.status() != null) {
            ctx.trace().fact("Статус этого платежа: " + last.status().name(), src + "status.name");
        }
        if (docDate(last) == null) {
            ctx.trace().assumption("У документа " + last.id() + " нет корректной даты; выбран по номеру в системе");
        }
        return StepResult.ok();
    }

    private List<DocumentDto> loadAllPayments(ExecutionContext ctx) {
        return loadPayments(bank, ctx, null, null);
    }

    /** Все платёжные документы клиента за период (null — без границы), постранично до MAX_PAGES страниц. */
    static List<DocumentDto> loadPayments(BankClient bank, ExecutionContext ctx, LocalDate from, LocalDate to) {
        List<DocumentDto> all = new ArrayList<>();
        for (int page = 0; page < MAX_PAGES; page++) {
            List<DocumentDto> batch = bank.getDocuments(ctx.clientId(),
                    new DocumentFilter("PAYDOCBY", null, from, to, null, PAGE_SIZE, page * PAGE_SIZE));
            all.addAll(batch);
            if (batch.size() < PAGE_SIZE) {
                return all;
            }
        }
        ctx.trace().gap("Прочитаны только первые " + all.size() + " документов: более поздние платежи могли не попасть "
                + "в выборку, «последний» платёж и номер документа могут быть неточными");
        return all;
    }

    /** Белый список: только «Принят банком» и «Исполнен». Без статуса или с неизвестным статусом — не база. */
    static boolean isAcceptedPayment(DocumentDto d) {
        if (d.status() == null) {
            return false;
        }
        int status = d.status().id();
        return status == STATUS_ACCEPTED || status == STATUS_EXECUTED;
    }

    /**
     * Документ в адрес контрагента: совпал УНП получателя ИЛИ нормализованное название. Только УНП нельзя:
     * в данных банка УНП в документах и в справочнике расходятся (PLAN.md раздел 6) — расхождение покажет
     * DraftValidator предупреждением у поля.
     */
    static boolean isTo(DocumentDto d, CounterpartyDto cp) {
        String unp = d.attribute(CONTRAGENT_UNP);
        if (unp != null && cp.unp() != null && unp.trim().equals(cp.unp().trim())) {
            return true;
        }
        String name = CounterpartyResolver.normalize(d.attribute(CONTRAGENT));
        return !name.isEmpty() && name.equals(CounterpartyResolver.normalize(cp.name()));
    }

    // ------------------------------------------------------------------ 3
    /**
     * Сначала выбирается счёт плательщика по профилю клиента (R1): он входит в хеш, поэтому выбрать его нужно
     * до сборки черновика. Несколько BYN-счетов → уточнение, черновик не строится.
     */
    private StepResult buildDraft(ExecutionContext ctx) {
        DocumentDto last = ctx.lastDocument();
        String docAccount = last.attribute(CUSTOMER_ACCOUNT);
        StepResult payer = payers.choose(ctx, docAccount);
        if (payer.kind() != StepResult.Kind.OK) {
            return payer;
        }
        String override = ctx.payerAccount() != null && !ctx.payerAccount().equals(docAccount) ? ctx.payerAccount() : null;
        PaymentDraft draft = draftBuilder.fromDocument(last, ctx.today(),
                docNumbers.next(ctx.clientId(), ctx.payments()), override);
        ctx.setDraft(draft);
        draftValidator.validate(draft, ctx.counterparty(), ctx.trace());
        applyPayerChecks(ctx, draft);

        Trace t = ctx.trace();
        t.assumption("Повторяем платёж документа " + last.id() + " с теми же реквизитами и суммой");
        t.assumption("Дата нового документа — сегодня (" + draft.value(DOC_DATE) + "), номер — следующий после максимального ("
                + draft.value(DOC_NUMBER) + ")");
        String sourceAmount = last.attribute(AMOUNT);
        if (sourceAmount != null && draft.value(AMOUNT) != null && !sourceAmount.equals(draft.value(AMOUNT))) {
            t.assumption("Сумма «" + sourceAmount + "» из документа " + last.id() + " приведена к формату x.xx: "
                    + draft.value(AMOUNT));
        }
        draft.fields().stream()
                .filter(f -> f.source() == FieldSource.AGENT && !f.key().equals(DOC_DATE) && !f.key().equals(DOC_NUMBER))
                .forEach(f -> t.assumption("«" + f.label() + "» нет в исходном документе, подставлено стандартное значение "
                        + f.value()));
        draft.fields().stream()
                .filter(f -> f.source() == FieldSource.MISSING)
                .forEach(f -> t.gap("В исходном документе нет реквизита «" + f.label() + "»"));
        return StepResult.ok();
    }

    // ------------------------------------------------------------------ 4
    /**
     * Некритичный шаг: при ошибке банка план продолжается, а в трассе появляется пробел (остаток не проверен —
     * банк может отклонить платёж). Счёт плательщика уже сверен с профилем клиента при сборке черновика (R1);
     * остаток счёта не из профиля не запрашивается. Остаток, полученный при выборе счёта, повторно не запрашивается.
     */
    StepResult checkBalance(ExecutionContext ctx) {
        PaymentDraft draft = ctx.draft();
        String account = draft.value(CUSTOMER_ACCOUNT);
        if (ctx.payerBlocking() != null) {
            ctx.trace().gap("Остаток не проверен: не выбран счёт плательщика из профиля клиента");
            return StepResult.ok();
        }
        if (account == null) {
            ctx.trace().gap("Не знаю счёт плательщика, остаток не проверен");
            return StepResult.ok();
        }
        BalanceDto balance = ctx.cachedBalance(account);
        if (balance == null) {
            try {
                balance = bank.getBalance(account);
            } catch (BankApiException e) {
                String code = e.status() == 0 ? "(нет ответа)" : String.valueOf(e.status());
                ctx.trace().gap("Остаток по счёту " + account + " не проверен: банк ответил ошибкой " + code
                        + ". Черновик показан, но если денег не хватит, банк может отклонить платёж");
                ctx.suggest("Какой у меня остаток?");
                return StepResult.ok();
            }
            ctx.cacheBalance(account, balance);
        }
        ctx.setBalance(balance);
        String currency = balance.currency() == null ? "" : " " + balance.currency().alphaCode();
        ctx.trace().fact("Остаток на счёте " + account + ": " + balance.balance() + currency,
                "GET /api/v1/accounts/" + account + "/balance → balance");

        BigDecimal amount = decimal(draft.value(AMOUNT));
        BigDecimal available = decimal(balance.balance());
        if (amount == null || available == null) {
            ctx.trace().gap("Не удалось сравнить сумму платежа с остатком");
        } else if (amount.compareTo(available) > 0) {
            String msg = "Суммы " + amount.toPlainString() + " больше остатка " + available.toPlainString()
                    + currency + ": банк может отклонить платёж";
            ctx.trace().gap(msg);
            addFieldError(draft, AMOUNT, "Больше остатка на счёте (" + available.toPlainString() + ")");
        }
        ctx.trace().assumption("Остаток на момент проверки; к моменту исполнения он может измениться");
        return StepResult.ok();
    }

    /**
     * Итог выбора счёта плательщика — у поля карточки (предупреждение о подстановке или блокирующая ошибка),
     * и сверка УНП плательщика с профилем клиента (предупреждение: в данных банка они расходятся).
     */
    static void applyPayerChecks(ExecutionContext ctx, PaymentDraft draft) {
        if (ctx.payerWarning() != null) {
            addFieldError(draft, CUSTOMER_ACCOUNT, ctx.payerWarning());
        }
        if (ctx.payerBlocking() != null) {
            draft.markBlockingError(CUSTOMER_ACCOUNT, ctx.payerBlocking());
        }
        ClientDto client = ctx.client();
        String payerUnp = draft.value(CUSTOMER_UNP);
        if (client != null && payerUnp != null && client.unp() != null && !payerUnp.trim().equals(client.unp().trim())) {
            addFieldError(draft, CUSTOMER_UNP, "Предупреждение: УНП не совпадает с профилем клиента (" + client.unp() + ")");
            ctx.trace().gap("УНП плательщика в прошлом документе (" + payerUnp.trim()
                    + ") не совпадает с профилем клиента (" + client.unp() + ")");
        }
    }

    /** Добавить ошибку к полю, не потеряв уже отмеченную (например, предупреждение предвалидации). */
    private static void addFieldError(PaymentDraft draft, String key, String error) {
        DraftField field = draft.field(key);
        String existing = field == null ? null : field.error();
        draft.markError(key, existing == null || existing.isBlank() ? error : existing + "; " + error);
    }

    // ------------------------------------------------------------------ 5
    private StepResult waitConfirmation(ExecutionContext ctx) {
        PaymentDraft draft = ctx.draft();
        List<String> problems = new ArrayList<>(draft.blockingErrors());
        draft.fields().stream().filter(f -> f.source() == FieldSource.MISSING)
                .forEach(f -> problems.add(f.label() + ": нужно заполнить"));
        if (!problems.isEmpty()) {
            // «ошибка не покидает клиента»: подтверждение не запрашивается, в банк ничего не уходит
            return StepResult.empty("Черновик не прошёл проверку, отправлять его нельзя. "
                    + String.join("; ", problems) + ". В банк ничего не отправлено.");
        }
        return StepResult.waitConfirm();
    }

    // ------------------------------------------------------------------ 6–8 (изменяющие, только после CONFIRMED)
    private StepResult createDocument(ExecutionContext ctx) {
        requireConfirmed(ctx);
        return write(ctx, CREATE_DOCUMENT, "документ мог быть создан", () -> {
            long id = bank.createDocument(ctx.clientId(), ctx.draft());
            ctx.setCreatedDocumentId(id);
            ctx.trace().fact("В банке создан документ id=" + id + " (статус «Черновик»)",
                    "POST " + documentsPath(ctx) + " → id");
            return StepResult.ok();
        });
    }

    private StepResult fillDocument(ExecutionContext ctx) {
        requireConfirmed(ctx);
        return write(ctx, FILL_DOCUMENT, "реквизиты могли быть сохранены", () -> {
            DocumentDto patched = bank.patchDocument(ctx.clientId(), ctx.createdDocumentId(), ctx.draft());
            ctx.trace().fact("Реквизиты документа заполнены (" + ctx.draft().toAttributes().size()
                            + " полей), статус «" + statusName(patched) + "»",
                    "PATCH " + documentsPath(ctx) + "/" + ctx.createdDocumentId() + " → status.name");
            return StepResult.ok();
        });
    }

    private StepResult signDocument(ExecutionContext ctx) {
        requireConfirmed(ctx);
        return write(ctx, SIGN_DOCUMENT, "документ мог быть подписан и принят банком", () -> signAndRecord(ctx));
    }

    /**
     * Изменяющий вызов. Таймаут, обрыв или 5xx НЕ означают, что банк ничего не сделал: запрос мог быть
     * выполнен, а ответ потерян. Такой исход — «результат неизвестен» (пробел в трассе), а не «не отправлено»;
     * повтор не предлагается — он может создать второй платёж. 4xx — банк явно отказал, это обычная ошибка.
     */
    private static StepResult write(ExecutionContext ctx, String step, String mayHaveHappened,
                                    java.util.function.Supplier<StepResult> call) {
        try {
            return call.get();
        } catch (BankApiException e) {
            if (e.status() != 0 && e.status() < 500) {
                throw e;
            }
            ctx.setWriteOutcomeUnknown(step);
            ctx.trace().gap("Результат шага «" + step + "» неизвестен: " + mayHaveHappened
                    + ", но банк этого не подтвердил (" + (e.status() == 0 ? e.getMessage() : "ошибка " + e.status())
                    + "). Повторная отправка может создать второй платёж — сначала проверьте статус документа");
            return StepResult.failed("Банк не подтвердил результат шага «" + step + "»");
        }
    }

    private StepResult signAndRecord(ExecutionContext ctx) {
        DocumentDto signed = bank.sign(ctx.clientId(), ctx.createdDocumentId(), ctx.draft());
        ctx.setSignedDocument(signed);
        String src = "POST " + documentsPath(ctx) + "/" + ctx.createdDocumentId() + "/sign → ";
        ctx.trace().fact("Документ № " + nvl(signed.attribute(DOC_NUMBER)) + " в статусе «" + statusName(signed) + "»",
                src + "status.name");
        if (signed.attribute(DATE_RECEIVED) != null) {
            ctx.trace().fact("Принят банком " + signed.attribute(DATE_RECEIVED), src + DATE_RECEIVED);
        }
        ctx.trace().gap("Принят банком ≠ исполнен: исполнение ещё не подтверждено");
        return StepResult.ok();
    }

    /** Проверка до вызова банка (дублирует Executor.resume и WriteGuard в BankClient: защита в глубину). */
    private static void requireConfirmed(ExecutionContext ctx) {
        WriteGuard.requireConfirmed(ctx.draft());
    }

    // ------------------------------------------------------------------ вспомогательное

    static String counterpartiesPath(ExecutionContext ctx) {
        return "/api/v1/clients/" + ctx.clientId() + "/counterparties";
    }

    static String documentsPath(ExecutionContext ctx) {
        return "/api/v1/clients/" + ctx.clientId() + "/documents";
    }

    static LocalDate docDate(DocumentDto d) {
        String raw = d.attribute(DOC_DATE);
        if (raw == null) {
            return null;
        }
        try {
            return LocalDate.parse(raw.trim(), DOC_DATE_FORMAT);
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    static BigDecimal decimal(String s) {
        if (s == null) {
            return null;
        }
        try {
            return new BigDecimal(s.trim().replace(',', '.'));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    static String statusName(DocumentDto d) {
        return d.status() == null ? "?" : d.status().name();
    }

    static String nvl(String s) {
        return Objects.requireNonNullElse(s, "—");
    }
}
