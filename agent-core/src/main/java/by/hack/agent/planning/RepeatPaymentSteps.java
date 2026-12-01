package by.hack.agent.planning;

import by.hack.agent.bank.BankApiException;
import by.hack.agent.bank.BankClient;
import by.hack.agent.bank.BankClient.DocumentFilter;
import by.hack.agent.bank.dto.AttributeDto;
import by.hack.agent.bank.dto.BalanceDto;
import by.hack.agent.bank.dto.CounterpartyDto;
import by.hack.agent.bank.dto.DocumentDto;
import by.hack.agent.draft.DraftBuilder;
import by.hack.agent.draft.DraftField;
import by.hack.agent.draft.DraftState;
import by.hack.agent.draft.FieldSource;
import by.hack.agent.draft.PaymentDraft;
import by.hack.agent.execution.ExecutionContext;
import by.hack.agent.execution.Step;
import by.hack.agent.execution.StepResult;
import by.hack.agent.nlu.CounterpartyMatch;
import by.hack.agent.nlu.CounterpartyResolver;
import by.hack.agent.trace.Trace;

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
    static final String BUILD_DRAFT = "Сформировать черновик";
    static final String CHECK_BALANCE = "Проверить остаток";
    static final String WAIT_CONFIRMATION = "Ожидание подтверждения";
    static final String CREATE_DOCUMENT = "Создать документ";
    static final String FILL_DOCUMENT = "Заполнить реквизиты";
    static final String SIGN_DOCUMENT = "Подписать и отправить";

    private static final DateTimeFormatter DOC_DATE_FORMAT = DateTimeFormatter.ofPattern("dd.MM.yyyy");
    private static final int PAGE_SIZE = 100;
    private static final int MAX_PAGES = 10;

    private final BankClient bank;
    private final CounterpartyResolver resolver;
    private final DraftBuilder draftBuilder;

    RepeatPaymentSteps(BankClient bank, CounterpartyResolver resolver, DraftBuilder draftBuilder) {
        this.bank = bank;
        this.resolver = resolver;
        this.draftBuilder = draftBuilder;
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

    // ------------------------------------------------------------------ 1
    private StepResult findCounterparty(ExecutionContext ctx) {
        String query = ctx.request().counterparty();
        if (query == null || query.isBlank()) {
            ctx.trace().gap("В запросе не указан получатель платежа");
            ctx.suggest("Повтори последний платёж <название контрагента>");
            return StepResult.empty("Не понял, чей платёж повторить: укажите получателя.");
        }
        List<CounterpartyDto> directory = bank.getCounterparties(ctx.clientId(), null, null);
        String source = "GET " + counterpartiesPath(ctx);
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
                nf.candidates().forEach(c -> ctx.suggest("Повтори последний платёж " + c.name()));
                yield StepResult.empty("Не нашёл «" + query + "» в справочнике контрагентов.");
            }
            case CounterpartyMatch.Ambiguous amb -> {
                ctx.trace().gap("Под «" + query + "» подходят несколько контрагентов: "
                        + amb.options().stream().map(CounterpartyDto::name).collect(Collectors.joining(", ")));
                amb.options().forEach(c -> ctx.suggest("Повтори последний платёж " + c.name()));
                yield StepResult.empty("Под «" + query + "» подходят несколько контрагентов, уточните какой.");
            }
        };
    }

    // ------------------------------------------------------------------ 2
    private StepResult findLastPayment(ExecutionContext ctx) {
        CounterpartyDto cp = ctx.counterparty();
        List<DocumentDto> payments = loadAllPayments(ctx.clientId());
        ctx.setPayments(payments);

        List<DocumentDto> toCounterparty = payments.stream().filter(d -> isTo(d, cp)).toList();
        ctx.trace().fact("Платёжных документов клиента: " + payments.size()
                        + ", из них в адрес " + cp.name() + ": " + toCounterparty.size(),
                "агент: GET " + documentsPath(ctx) + "?docType=PAYDOCBY, фильтр по "
                        + CONTRAGENT_UNP + " / " + CONTRAGENT + " выполнил агент (в API такого фильтра нет)");
        if (toCounterparty.isEmpty()) {
            ctx.trace().gap("В истории нет платежей в адрес " + cp.name());
            ctx.suggest("Создать новый платёж " + cp.name());
            return StepResult.empty("Не нашёл ни одного платежа в адрес " + cp.name() + ", повторять нечего.");
        }

        DocumentDto last = toCounterparty.stream()
                .max(Comparator.comparing((DocumentDto d) -> docDate(d), Comparator.nullsFirst(Comparator.naturalOrder()))
                        .thenComparingLong(DocumentDto::id))
                .orElseThrow();
        ctx.setLastDocument(last);

        String src = "GET " + documentsPath(ctx) + " → документ " + last.id() + ", ";
        ctx.trace().fact("Последний платёж " + cp.name() + ": документ № " + nvl(last.attribute(DOC_NUMBER))
                        + " от " + nvl(last.attribute(DOC_DATE)) + " на " + nvl(last.attribute(AMOUNT)) + " BYN",
                src + DOC_NUMBER + ", " + DOC_DATE + ", " + AMOUNT);
        if (last.status() != null) {
            ctx.trace().fact("Статус этого платежа: " + last.status().name(), src + "status.name");
            if (last.status().id() == 17050) {
                ctx.trace().gap("Последний платёж " + cp.name() + " был отклонён банком — проверьте реквизиты");
            }
        }
        if (docDate(last) == null) {
            ctx.trace().assumption("У документа " + last.id() + " нет корректной даты; выбран по номеру в системе");
        }
        return StepResult.ok();
    }

    private List<DocumentDto> loadAllPayments(long clientId) {
        List<DocumentDto> all = new ArrayList<>();
        for (int page = 0; page < MAX_PAGES; page++) {
            List<DocumentDto> batch = bank.getDocuments(clientId,
                    new DocumentFilter("PAYDOCBY", null, null, null, null, PAGE_SIZE, page * PAGE_SIZE));
            all.addAll(batch);
            if (batch.size() < PAGE_SIZE) {
                break;
            }
        }
        return all;
    }

    /** Документ в адрес контрагента: совпал УНП получателя, а без УНП — нормализованное название. */
    private static boolean isTo(DocumentDto d, CounterpartyDto cp) {
        String unp = d.attribute(CONTRAGENT_UNP);
        if (unp != null && !unp.isBlank() && cp.unp() != null) {
            return unp.trim().equals(cp.unp().trim());
        }
        String name = CounterpartyResolver.normalize(d.attribute(CONTRAGENT));
        return !name.isEmpty() && name.equals(CounterpartyResolver.normalize(cp.name()));
    }

    // ------------------------------------------------------------------ 3
    private StepResult buildDraft(ExecutionContext ctx) {
        DocumentDto last = ctx.lastDocument();
        PaymentDraft draft = draftBuilder.fromDocument(last, ctx.today(), DraftBuilder.nextDocNumber(ctx.payments()));
        ctx.setDraft(draft);

        Trace t = ctx.trace();
        t.assumption("Повторяем платёж документа " + last.id() + " с теми же реквизитами и суммой");
        t.assumption("Дата нового документа — сегодня (" + draft.value(DOC_DATE) + "), номер — следующий после максимального ("
                + draft.value(DOC_NUMBER) + ")");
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
    /** Некритичный шаг: при ошибке банка план продолжается, а в трассе появляется пробел. */
    private StepResult checkBalance(ExecutionContext ctx) {
        PaymentDraft draft = ctx.draft();
        String account = draft.value(CUSTOMER_ACCOUNT);
        if (account == null) {
            ctx.trace().gap("Не знаю счёт плательщика, остаток не проверен");
            return StepResult.ok();
        }
        BalanceDto balance;
        try {
            balance = bank.getBalance(account);
        } catch (BankApiException e) {
            ctx.trace().gap("Остаток по счёту " + account + " не проверен: банк ответил ошибкой " + e.status());
            return StepResult.ok();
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
            draft.markError(AMOUNT, "Больше остатка на счёте (" + available.toPlainString() + ")");
        }
        ctx.trace().assumption("Остаток на момент проверки; к моменту исполнения он может измениться");
        return StepResult.ok();
    }

    // ------------------------------------------------------------------ 5
    private StepResult waitConfirmation(ExecutionContext ctx) {
        PaymentDraft draft = ctx.draft();
        if (draft.hasMissing()) {
            String missing = draft.fields().stream().filter(f -> f.source() == FieldSource.MISSING)
                    .map(DraftField::label).collect(Collectors.joining(", "));
            return StepResult.empty("Черновик неполный, отправлять его нельзя. Не хватает: " + missing + ".");
        }
        ctx.suggest("Изменить сумму");
        ctx.suggest("Выбрать другой платёж");
        return StepResult.waitConfirm();
    }

    // ------------------------------------------------------------------ 6–8 (изменяющие, только после CONFIRMED)
    private StepResult createDocument(ExecutionContext ctx) {
        requireConfirmed(ctx);
        long id = bank.createDocument(ctx.clientId());
        ctx.setCreatedDocumentId(id);
        ctx.trace().fact("В банке создан документ id=" + id + " (статус «Черновик»)",
                "POST " + documentsPath(ctx) + " → id");
        return StepResult.ok();
    }

    private StepResult fillDocument(ExecutionContext ctx) {
        requireConfirmed(ctx);
        List<AttributeDto> attributes = ctx.draft().fields().stream()
                .filter(f -> f.value() != null)
                .map(f -> new AttributeDto(f.key(), f.value()))
                .toList();
        DocumentDto patched = bank.patchDocument(ctx.clientId(), ctx.createdDocumentId(), attributes);
        ctx.trace().fact("Реквизиты документа заполнены (" + attributes.size() + " полей), статус «"
                        + statusName(patched) + "»",
                "PATCH " + documentsPath(ctx) + "/" + ctx.createdDocumentId() + " → status.name");
        return StepResult.ok();
    }

    private StepResult signDocument(ExecutionContext ctx) {
        requireConfirmed(ctx);
        DocumentDto signed = bank.sign(ctx.clientId(), ctx.createdDocumentId());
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

    /** Вторая линия защиты (первая — Executor.resume): без CONFIRMED изменяющий вызов не делается. */
    private static void requireConfirmed(ExecutionContext ctx) {
        PaymentDraft draft = ctx.draft();
        if (draft == null || draft.state() != DraftState.CONFIRMED) {
            throw new IllegalStateException("Изменяющий вызов банка без подтверждённого черновика запрещён");
        }
    }

    // ------------------------------------------------------------------ вспомогательное

    private static String counterpartiesPath(ExecutionContext ctx) {
        return "/api/v1/clients/" + ctx.clientId() + "/counterparties";
    }

    private static String documentsPath(ExecutionContext ctx) {
        return "/api/v1/clients/" + ctx.clientId() + "/documents";
    }

    private static LocalDate docDate(DocumentDto d) {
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

    private static BigDecimal decimal(String s) {
        if (s == null) {
            return null;
        }
        try {
            return new BigDecimal(s.trim().replace(',', '.'));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String statusName(DocumentDto d) {
        return d.status() == null ? "?" : d.status().name();
    }

    private static String nvl(String s) {
        return Objects.requireNonNullElse(s, "—");
    }
}
