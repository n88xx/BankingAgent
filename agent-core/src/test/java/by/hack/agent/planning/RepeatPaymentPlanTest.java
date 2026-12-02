package by.hack.agent.planning;

import by.hack.agent.TestBankData;
import by.hack.agent.bank.BankApiException;
import by.hack.agent.bank.BankClient;
import by.hack.agent.bank.FakeBankClient;
import by.hack.agent.bank.dto.BalanceDto;
import by.hack.agent.bank.dto.ClientDto;
import by.hack.agent.bank.dto.CounterpartyDto;
import by.hack.agent.bank.dto.DocumentDto;
import by.hack.agent.draft.DocNumberAllocator;
import by.hack.agent.draft.DraftBuilder;
import by.hack.agent.validation.DraftValidator;
import by.hack.agent.draft.FieldSource;
import by.hack.agent.draft.PaymentDraft;
import by.hack.agent.execution.ExecutionContext;
import by.hack.agent.execution.ExecutionOutcome;
import by.hack.agent.execution.Executor;
import by.hack.agent.execution.Plan;
import by.hack.agent.execution.StepView;
import by.hack.agent.nlu.CounterpartyResolver;
import by.hack.agent.nlu.FallbackParser;
import by.hack.agent.nlu.Intent;
import by.hack.agent.response.AgentResponse;
import by.hack.agent.response.ResponseComposer;
import by.hack.agent.trace.Trace;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;

import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static by.hack.agent.bank.PaydocAttr.*;
import static by.hack.agent.execution.StepStatus.*;
import static org.assertj.core.api.Assertions.assertThat;

/** Сценарий дня 1 «повтори последний платёж астре» на FakeBankClient с временным data/. */
class RepeatPaymentPlanTest {

    private static final long CLIENT = TestBankData.CLIENT;
    private static final LocalDate TODAY = LocalDate.of(2026, 12, 1);

    @TempDir
    Path dataDir;

    private RecordingBank bank;
    private Planner planner;
    private final Executor executor = new Executor();
    private final FallbackParser parser = new FallbackParser();

    @BeforeEach
    void setUp() {
        writeData("24950.00");
    }

    private void writeData(String balance) {
        TestBankData.write(dataDir, balance);
        bank = new RecordingBank(new FakeBankClient(Jackson2ObjectMapperBuilder.json().build(), dataDir));
        planner = new Planner(bank, new CounterpartyResolver(), new DraftBuilder(), new DraftValidator(),
                new DocNumberAllocator());
    }

    /** Запуск плана, когда пользователь уже выбрал счёт списания PAYER (ответ на «с какого счёта платить?»). */
    private ExecutionContext start(String text) {
        return start(text, TestBankData.PAYER);
    }

    /** payerAccount — выбранный пользователем счёт или null (ещё не выбирал: план спросит). */
    private ExecutionContext start(String text, String payerAccount) {
        ExecutionContext ctx = new ExecutionContext(CLIENT, parser.parse(text), TODAY);
        ctx.setPreferredPayerAccount(payerAccount);
        Plan plan = planner.planFor(ctx.request().intent()).orElseThrow();
        executor.run(plan, ctx);
        return ctx;
    }

    private static List<Object> statuses(ExecutionContext ctx) {
        return ctx.steps().stream().map(StepView::status).map(Object.class::cast).toList();
    }

    @Test
    void repeatLastAstraPaymentStopsAtConfirmationWithFullDraft() {
        ExecutionContext ctx = start("повтори последний платёж астре");

        assertThat(ctx.outcome()).isEqualTo(ExecutionOutcome.WAITING_CONFIRMATION);
        assertThat(ctx.steps()).extracting(StepView::title).containsExactly(
                "Найти контрагента в справочнике", "Найти последний платёж", "Сформировать черновик",
                "Проверить остаток", "Ожидание подтверждения", "Создать документ", "Заполнить реквизиты",
                "Подписать и отправить");
        assertThat(statuses(ctx)).containsExactly(DONE, DONE, DONE, DONE, WAITING, PENDING, PENDING, PENDING);
        assertThat(bank.writes).isEmpty();

        // выбран самый поздний платёж АСТРА (10.11), а не более поздний платёж Белтехсервису
        assertThat(ctx.lastDocument().id()).isEqualTo(20095191L);
        PaymentDraft draft = ctx.draft();
        assertThat(draft.value(AMOUNT)).isEqualTo("5000.00");
        assertThat(draft.field(AMOUNT).source()).isEqualTo(FieldSource.API);
        assertThat(draft.value(CONTRAGENT_UNP)).isEqualTo("191111111");
        assertThat(draft.value(DOC_DATE)).isEqualTo("01.12.2026");
        assertThat(draft.value(DOC_NUMBER)).isEqualTo("119");
        assertThat(draft.field(DOC_NUMBER).source()).isEqualTo(FieldSource.AGENT);
        assertThat(draft.field(PAYMENT_URGENCY).source()).isEqualTo(FieldSource.AGENT); // в документе не было
        assertThat(draft.field(DOC_REFERENCE)).isNull();
        assertThat(draft.field(DATE_EXECUTION)).isNull();
        assertThat(draft.hasMissing()).isFalse();

        Trace t = ctx.trace();
        assertThat(t.facts()).extracting(Trace.Fact::source)
                .anyMatch(s -> s.contains("/counterparties"))
                .anyMatch(s -> s.contains("фильтр") && s.contains("выполнил агент"))
                .anyMatch(s -> s.contains("документ 20095191") && s.contains(AMOUNT))
                .anyMatch(s -> s.contains("/balance"))
                .anyMatch(s -> s.equals("GET /api/v1/clients/" + CLIENT + " → accounts"));
        assertThat(bank.calls).containsExactly("counterparties", "documents", "client", "balance");
        assertThat(t.assumptions()).anyMatch(a -> a.contains("«астре» понят как ООО \"АСТРА\""));
        assertThat(t.gaps()).isEmpty();
        assertThat(ctx.suggestions()).isEmpty();
    }

    @Test
    void afterConfirmationCreatesPatchesAndSignsDocument() {
        ExecutionContext ctx = start("повтори последний платёж астре");
        ctx.draft().confirm();

        assertThat(executor.resume(ctx)).isEqualTo(ExecutionOutcome.COMPLETED);
        assertThat(statuses(ctx)).containsOnly(DONE);
        assertThat(bank.writes).containsExactly("create", "patch", "sign");

        DocumentDto signed = ctx.signedDocument();
        assertThat(signed.status().name()).isEqualTo("Принят банком");
        assertThat(signed.attribute(AMOUNT)).isEqualTo("5000.00");
        assertThat(signed.attribute(DATE_RECEIVED)).isNotNull();
        assertThat(ctx.trace().gaps()).anyMatch(g -> g.contains("Принят банком ≠ исполнен"));
    }

    @Test
    void cancelMakesNoWritingCalls() {
        ExecutionContext ctx = start("повтори последний платёж астре");
        ctx.draft().reject();
        executor.cancel(ctx, "Операция отменена");
        assertThat(bank.writes).isEmpty();
        assertThat(statuses(ctx)).containsExactly(DONE, DONE, DONE, DONE, SKIPPED, SKIPPED, SKIPPED, SKIPPED);
    }

    @Test
    void unknownCounterpartyIsEmptyWithSuggestions() {
        ExecutionContext ctx = start("повтори платёж ромашке");
        assertThat(ctx.outcome()).isEqualTo(ExecutionOutcome.EMPTY);
        assertThat(ctx.message()).contains("ромашке");
        assertThat(statuses(ctx).get(0)).isEqualTo(FAILED);
        assertThat(statuses(ctx).subList(1, 8)).containsOnly(SKIPPED);
        assertThat(ctx.suggestions()).contains("Повтори последний платёж ООО \"АСТРА\"");
        assertThat(bank.calls).containsExactly("counterparties");
    }

    @Test
    void missingCounterpartyInRequestAsksForIt() {
        ExecutionContext ctx = start("повтори последний платёж");
        assertThat(ctx.outcome()).isEqualTo(ExecutionOutcome.EMPTY);
        assertThat(bank.calls).isEmpty();
        assertThat(ctx.trace().gaps()).containsExactly("В запросе не указан получатель платежа");
    }

    @Test
    void insufficientBalanceIsGapAndFieldError() {
        writeData("1000.00");
        ExecutionContext ctx = start("повтори последний платёж астре");
        assertThat(ctx.outcome()).isEqualTo(ExecutionOutcome.WAITING_CONFIRMATION);
        assertThat(ctx.trace().gaps()).anyMatch(g -> g.contains("больше остатка"));
        assertThat(ctx.draft().field(AMOUNT).error()).contains("1000.00");
    }

    // ------------------------------------------------------------------ регрессия по ревью

    private void withDocuments(String... docs) {
        TestBankData.writeDocuments(dataDir, docs);
        bank = new RecordingBank(new FakeBankClient(Jackson2ObjectMapperBuilder.json().build(), dataDir));
        planner = new Planner(bank, new CounterpartyResolver(), new DraftBuilder(), new DraftValidator(),
                new DocNumberAllocator());
    }

    private static final String ASTRA = "ООО \\\"АСТРА\\\"";

    /** Ревью, п.3: контрагент сменил счёт — старый документ не должен отправить деньги на старый счёт. */
    @Test
    void recipientAccountDifferentFromDirectoryBlocksDraft() {
        withDocuments(TestBankData.doc(1, "1", "10.11.2026", "5000.00", ASTRA, "191111111", TestBankData.BELTECH_ACCOUNT));
        ExecutionContext ctx = start("повтори последний платёж астре");

        assertThat(ctx.outcome()).isEqualTo(ExecutionOutcome.EMPTY);
        assertThat(ctx.message()).contains("не прошёл проверку").contains("ничего не отправлено");
        assertThat(ctx.draft().field(CONTRAGENT_ACCOUNT).error()).contains("отличается от справочника");
        assertThat(ctx.draft().blockingErrors()).isNotEmpty();
        assertThat(statuses(ctx).get(4)).isEqualTo(FAILED);
        assertThat(bank.writes).isEmpty();
    }

    @Test
    void invalidRecipientIbanBlocksDraft() {
        withDocuments(TestBankData.doc(1, "1", "10.11.2026", "5000.00", ASTRA, "191111111",
                "BY20BPSB30120000000000000000"));
        ExecutionContext ctx = start("повтори последний платёж астре");
        assertThat(ctx.outcome()).isEqualTo(ExecutionOutcome.EMPTY);
        assertThat(ctx.draft().field(CONTRAGENT_ACCOUNT).error()).contains("контрольные разряды");
        assertThat(bank.writes).isEmpty();
    }

    @Test
    void invalidAmountInSourceDocumentBlocksDraft() {
        withDocuments(TestBankData.doc(1, "1", "10.11.2026", "-500", ASTRA, "191111111", TestBankData.ASTRA_ACCOUNT));
        ExecutionContext ctx = start("повтори последний платёж астре");
        assertThat(ctx.outcome()).isEqualTo(ExecutionOutcome.EMPTY);
        assertThat(ctx.draft().field(AMOUNT).error()).contains("положительным");
    }

    /** PLAN.md разд. 6: УНП АСТРА в документах и в справочнике разный — платёж всё равно находится, с предупреждением. */
    @Test
    void unpMismatchStillFindsPaymentWithWarning() {
        withDocuments(TestBankData.doc(1, "1", "10.11.2026", "5000.00", ASTRA, "200000100", TestBankData.ASTRA_ACCOUNT));
        ExecutionContext ctx = start("повтори последний платёж астре");
        assertThat(ctx.outcome()).isEqualTo(ExecutionOutcome.WAITING_CONFIRMATION);
        assertThat(ctx.draft().field(CONTRAGENT_UNP).error()).startsWith("Предупреждение");
        assertThat(ctx.trace().gaps()).anyMatch(g -> g.contains("УНП"));
    }

    /** Ревью, п.9: база для повтора — только принятый / исполненный платёж. */
    @Test
    void laterRejectedOrDraftDocumentIsNotUsedAsBase() {
        withDocuments(
                TestBankData.doc(1, "1", "10.11.2026", "5000.00", ASTRA, "191111111", TestBankData.ASTRA_ACCOUNT),
                TestBankData.doc(2, "2", "25.11.2026", "9999.00", ASTRA, "191111111", TestBankData.ASTRA_ACCOUNT,
                        17050, "Отклонен"),
                TestBankData.doc(3, "3", "28.11.2026", "7777.00", ASTRA, "191111111", TestBankData.ASTRA_ACCOUNT,
                        17001, "Черновик"));
        ExecutionContext ctx = start("повтори последний платёж астре");
        assertThat(ctx.lastDocument().id()).isEqualTo(1L);
        assertThat(ctx.draft().value(AMOUNT)).isEqualTo("5000.00");
        assertThat(ctx.trace().assumptions()).anyMatch(a -> a.contains("документ 2") && a.contains("Отклонен"));
        assertThat(ctx.trace().assumptions()).anyMatch(a -> a.contains("документ 3") && a.contains("Черновик"));
    }

    @Test
    void onlyRejectedPaymentsMeansNothingToRepeat() {
        withDocuments(TestBankData.doc(2, "2", "25.11.2026", "9999.00", ASTRA, "191111111", TestBankData.ASTRA_ACCOUNT,
                17050, "Отклонен"));
        ExecutionContext ctx = start("повтори последний платёж астре");
        assertThat(ctx.outcome()).isEqualTo(ExecutionOutcome.EMPTY);
        assertThat(ctx.trace().gaps()).anyMatch(g -> g.contains("ни один не принят"));
    }

    /** Ревью, п.2: таймаут на sign — результат неизвестен; не «не отправлено» и не совет повторить. */
    @Test
    void signTimeoutIsReportedAsUnknownOutcome() {
        ExecutionContext ctx = start("повтори последний платёж астре");
        bank.signFailure = new BankApiException(0, "Банк не ответил за 5 с или недоступен");
        ctx.draft().confirm();

        assertThat(executor.resume(ctx)).isEqualTo(ExecutionOutcome.FAILED);
        assertThat(ctx.writeOutcomeUnknown()).isEqualTo("Подписать и отправить");
        assertThat(ctx.trace().gaps()).anyMatch(g -> g.contains("неизвестен") && g.contains("второй платёж"));

        AgentResponse response = new ResponseComposer().compose(ctx, 120);
        assertThat(response.reply()).contains("Результат неизвестен").contains("Не отправляйте платёж повторно")
                .doesNotContain("ничего не отправлено").doesNotContain("не подписан");
        assertThat(response.suggestions()).isEmpty();
    }

    @Test
    void sign5xxIsAlsoUnknownButSign409IsDefiniteRefusal() {
        ExecutionContext unknown = start("повтори последний платёж астре");
        bank.signFailure = new BankApiException(500, "Сбой АБС");
        unknown.draft().confirm();
        executor.resume(unknown);
        assertThat(unknown.writeOutcomeUnknown()).isNotNull();

        ExecutionContext refused = start("повтори последний платёж астре");
        bank.signFailure = new BankApiException(409, "Подписание запрещено");
        refused.draft().confirm();
        executor.resume(refused);
        assertThat(refused.writeOutcomeUnknown()).isNull();
        assertThat(new ResponseComposer().compose(refused, 120).reply()).contains("создан в банке, но не подписан");
    }

    /** Ревью, п.10: два параллельных черновика одного клиента не получают один номер. */
    @Test
    void parallelDraftsGetDistinctNumbers() {
        ExecutionContext first = start("повтори последний платёж астре");
        ExecutionContext second = start("повтори последний платёж астре");
        assertThat(first.draft().value(DOC_NUMBER)).isEqualTo("119");
        assertThat(second.draft().value(DOC_NUMBER)).isEqualTo("120");
    }

    // ------------------------------------------------------------------ ревью 2: запись без ответа банка

    @Test
    void createTimeoutIsUnknownOutcomeWithoutDocumentId() {
        ExecutionContext ctx = start("повтори последний платёж астре");
        bank.createFailure = new BankApiException(0, "Банк не ответил за 5 с или недоступен");
        ctx.draft().confirm();

        assertThat(executor.resume(ctx)).isEqualTo(ExecutionOutcome.FAILED);
        assertThat(ctx.writeOutcomeUnknown()).isEqualTo("Создать документ");
        assertThat(ctx.createdDocumentId()).isNull();
        assertThat(bank.writes).containsExactly("create");

        AgentResponse response = new ResponseComposer().compose(ctx, 120);
        assertThat(response.reply()).contains("Результат неизвестен").doesNotContain("ничего не отправлено");
        assertThat(response.suggestions()).isEmpty();
    }

    @Test
    void patch5xxIsUnknownOutcomeAndNamesCreatedDocument() {
        ExecutionContext ctx = start("повтори последний платёж астре");
        bank.patchFailure = new BankApiException(500, "Сбой АБС");
        ctx.draft().confirm();

        assertThat(executor.resume(ctx)).isEqualTo(ExecutionOutcome.FAILED);
        assertThat(ctx.writeOutcomeUnknown()).isEqualTo("Заполнить реквизиты");
        assertThat(ctx.createdDocumentId()).isNotNull();
        assertThat(bank.writes).containsExactly("create", "patch");

        AgentResponse response = new ResponseComposer().compose(ctx, 120);
        assertThat(response.reply()).contains("Результат неизвестен")
                .contains(String.valueOf(ctx.createdDocumentId()))
                .doesNotContain("ничего не отправлено");
        assertThat(response.suggestions()).isEmpty();
    }

    // ------------------------------------------------------------------ ревью 2: история и статусы

    @Test
    void historyLongerThanTenPagesIsReportedAsGap() {
        List<String> docs = new ArrayList<>();
        docs.add(TestBankData.doc(1, "1", "10.11.2026", "5000.00", ASTRA, "191111111", TestBankData.ASTRA_ACCOUNT));
        for (int i = 2; i <= 1001; i++) {
            docs.add(TestBankData.doc(i, String.valueOf(i), "01.10.2026", "10.00", "УП Белтехсервис", "192222222",
                    TestBankData.BELTECH_ACCOUNT));
        }
        withDocuments(docs.toArray(String[]::new));
        ExecutionContext ctx = start("повтори последний платёж астре");

        assertThat(bank.calls.stream().filter("documents"::equals)).hasSize(10);
        assertThat(ctx.payments()).hasSize(1000);
        assertThat(ctx.trace().gaps()).anyMatch(g -> g.contains("Прочитаны только первые 1000"));
    }

    @Test
    void laterDocumentWithoutStatusIsNotUsedAsBase() {
        withDocuments(
                TestBankData.doc(1, "1", "10.11.2026", "5000.00", ASTRA, "191111111", TestBankData.ASTRA_ACCOUNT),
                TestBankData.withoutStatus(TestBankData.doc(2, "2", "28.11.2026", "7777.00", ASTRA, "191111111",
                        TestBankData.ASTRA_ACCOUNT)));
        ExecutionContext ctx = start("повтори последний платёж астре");
        assertThat(ctx.lastDocument().id()).isEqualTo(1L);
        assertThat(ctx.trace().assumptions()).anyMatch(a -> a.contains("документ 2 без статуса"))
                .noneMatch(a -> a.contains("«?»"));
    }

    @Test
    void onlyDocumentWithoutStatusMeansNothingToRepeat() {
        withDocuments(TestBankData.withoutStatus(
                TestBankData.doc(2, "2", "28.11.2026", "7777.00", ASTRA, "191111111", TestBankData.ASTRA_ACCOUNT)));
        ExecutionContext ctx = start("повтори последний платёж астре");
        assertThat(ctx.outcome()).isEqualTo(ExecutionOutcome.EMPTY);
        assertThat(ctx.message()).contains("нечего");
        assertThat(ctx.draft()).isNull();
    }

    // ------------------------------------------------------------------ ревью 2: предвалидация

    private void assertBlocked(String attribute, String value, String field) {
        withDocuments(TestBankData.withAttribute(
                TestBankData.doc(1, "1", "10.11.2026", "5000.00", ASTRA, "191111111", TestBankData.ASTRA_ACCOUNT),
                attribute, value));
        ExecutionContext ctx = start("повтори последний платёж астре");
        assertThat(ctx.outcome()).isEqualTo(ExecutionOutcome.EMPTY);
        assertThat(ctx.draft().blockingErrors()).isNotEmpty();
        assertThat(ctx.draft().field(field).error()).isNotNull();
        assertThat(bank.writes).isEmpty();
    }

    @Test
    void foreignCurrencyBlocksDraft() {
        assertBlocked(CUSTOMER_CURRENCY_CODE, "840", CUSTOMER_CURRENCY_CODE);
    }

    @Test
    void foreignBankCountryBlocksDraft() {
        assertBlocked(CONTRAGENT_BANK_COUNTRY_CODE, "643", CONTRAGENT_BANK_COUNTRY_CODE);
    }

    @Test
    void invalidPayerUnpBlocksDraft() {
        assertBlocked(CUSTOMER_UNP, "12345", CUSTOMER_UNP);
    }

    @Test
    void amountWithoutDecimalsIsNormalized() {
        withDocuments(TestBankData.doc(1, "1", "10.11.2026", "5000", ASTRA, "191111111", TestBankData.ASTRA_ACCOUNT));
        ExecutionContext ctx = start("повтори последний платёж астре");
        assertThat(ctx.outcome()).isEqualTo(ExecutionOutcome.WAITING_CONFIRMATION);
        assertThat(ctx.draft().value(AMOUNT)).isEqualTo("5000.00");
        assertThat(ctx.draft().field(AMOUNT).source()).isEqualTo(FieldSource.API);
        assertThat(ctx.trace().assumptions()).anyMatch(a -> a.contains("x.xx"));
    }

    // ------------------------------------------------------------------ ревью 2: счёт плательщика (DAY2 J1.7)

    // R1 (решение 02.12): счёт списания всегда выбирает пользователь; PAYER из документа может не быть в профиле
    private static final String PROFILE_1 = "BY02BPSB30121962750139330010";
    private static final String PROFILE_2 = "BY03BPSB30121692710539330020";

    private void profileWithBalances(String... balances) {
        TestBankData.writeBalances(dataDir, balances);
        withDocuments(TestBankData.doc(1, "1", "10.11.2026", "5000.00", ASTRA, "191111111", TestBankData.ASTRA_ACCOUNT));
    }

    @Test
    void singleBynAccountIsAskedNotSubstituted() {
        TestBankData.writeClient(dataDir, "190000001", PROFILE_1);
        profileWithBalances(TestBankData.balance(PROFILE_1, "933", "BYN", "8000.00"));
        ExecutionContext ctx = start("повтори последний платёж астре", null);

        assertThat(ctx.outcome()).isEqualTo(ExecutionOutcome.EMPTY);
        assertThat(ctx.draft()).isNull();
        assertThat(ctx.message()).startsWith("С какого счёта платить?")
                .contains("У вас один счёт в BYN: " + PROFILE_1 + " (остаток 8000.00 BYN)")
                .contains("Счёта " + TestBankData.PAYER + " из прошлого платежа в вашем профиле нет");
        assertThat(ctx.payerOptions()).containsExactly(PROFILE_1);
        assertThat(ctx.trace().clarificationReason()).contains("счёт списания выбирает владелец денег")
                .contains("ни когда счёт один");
        assertThat(bank.writes).isEmpty();
    }

    @Test
    void chosenAccountNotFromDocumentIsWarnedAndBalanceChecked() {
        TestBankData.writeClient(dataDir, "190000001", PROFILE_1);
        profileWithBalances(TestBankData.balance(PROFILE_1, "933", "BYN", "8000.00"));
        ExecutionContext ctx = start("повтори последний платёж астре", PROFILE_1);

        assertThat(ctx.outcome()).isEqualTo(ExecutionOutcome.WAITING_CONFIRMATION);
        assertThat(ctx.draft().value(CUSTOMER_ACCOUNT)).isEqualTo(PROFILE_1);
        assertThat(ctx.draft().field(CUSTOMER_ACCOUNT).source()).isEqualTo(FieldSource.API);
        assertThat(ctx.draft().field(CUSTOMER_ACCOUNT).error()).contains("Предупреждение")
                .contains(TestBankData.PAYER).contains("нет в профиле клиента");
        assertThat(ctx.draft().blockingErrors()).isEmpty();
        assertThat(ctx.trace().facts()).anyMatch(f -> f.text().contains(PROFILE_1 + " выбран вами"));
        assertThat(ctx.trace().gaps()).anyMatch(g -> g.contains("В прошлом документе был счёт " + TestBankData.PAYER));
        assertThat(ctx.balance().balance()).isEqualTo("8000.00");
        assertThat(ctx.trace().facts()).anyMatch(f -> f.text().contains("Остаток на счёте " + PROFILE_1));
        assertThat(bank.writes).isEmpty();
    }

    @Test
    void severalBynAccountsAreListedWithBalances() {
        TestBankData.writeClient(dataDir, "190000001", PROFILE_1, PROFILE_2);
        profileWithBalances(TestBankData.balance(PROFILE_1, "933", "BYN", "8000.00"),
                TestBankData.balance(PROFILE_2, "933", "BYN", "100.00"));
        ExecutionContext ctx = start("повтори последний платёж астре", null);

        assertThat(ctx.outcome()).isEqualTo(ExecutionOutcome.EMPTY);
        assertThat(ctx.draft()).isNull();
        assertThat(ctx.message()).startsWith("С какого счёта платить? Ваши счета в BYN:")
                .contains(PROFILE_1 + " (остаток 8000.00 BYN)").contains(PROFILE_2 + " (остаток 100.00 BYN)");
        assertThat(ctx.payerOptions()).containsExactly(PROFILE_1, PROFILE_2);
        assertThat(ctx.suggestions()).contains("Со счёта " + PROFILE_1, "Со счёта " + PROFILE_2);
        assertThat(bank.writes).isEmpty();
    }

    @Test
    void documentAccountInProfileIsStillAskedAndListedFirst() {
        TestBankData.writeClient(dataDir, "190000001", PROFILE_1, TestBankData.PAYER);
        profileWithBalances(TestBankData.balance(PROFILE_1, "933", "BYN", "8000.00"),
                TestBankData.balance(TestBankData.PAYER, "933", "BYN", "24950.00"));
        ExecutionContext ctx = start("повтори последний платёж астре", null);

        assertThat(ctx.outcome()).isEqualTo(ExecutionOutcome.EMPTY);
        assertThat(ctx.payerOptions()).containsExactly(TestBankData.PAYER, PROFILE_1);
        assertThat(ctx.message()).contains("В прошлом платеже был счёт " + TestBankData.PAYER);
        assertThat(ctx.draft()).isNull();
    }

    @Test
    void foreignCurrencyAccountIsNotOffered() {
        TestBankData.writeClient(dataDir, "190000001", PROFILE_1, PROFILE_2);
        profileWithBalances(TestBankData.balance(PROFILE_1, "840", "USD", "8000.00"),
                TestBankData.balance(PROFILE_2, "933", "BYN", "9000.00"));
        ExecutionContext ctx = start("повтори последний платёж астре", null);

        assertThat(ctx.payerOptions()).containsExactly(PROFILE_2);
        assertThat(ctx.trace().facts()).anyMatch(f -> f.text().contains(PROFILE_1 + " не в BYN"));
    }

    @Test
    void chosenAccountMissingFromProfileIsAskedAgain() {
        TestBankData.writeClient(dataDir, "190000001", PROFILE_1);
        profileWithBalances(TestBankData.balance(PROFILE_1, "933", "BYN", "8000.00"));
        ExecutionContext ctx = start("повтори последний платёж астре", PROFILE_2);
        assertThat(ctx.outcome()).isEqualTo(ExecutionOutcome.EMPTY);
        assertThat(ctx.payerOptions()).containsExactly(PROFILE_1);
    }

    @Test
    void payerNotInProfileAndNoBynAccountBlocksDraft() {
        TestBankData.writeClient(dataDir, "190000001", PROFILE_1);
        profileWithBalances(TestBankData.balance(PROFILE_1, "840", "USD", "8000.00"));
        ExecutionContext ctx = start("повтори последний платёж астре", null);

        assertThat(ctx.outcome()).isEqualTo(ExecutionOutcome.EMPTY);
        assertThat(ctx.draft().blockingErrors()).anyMatch(e -> e.contains("нет счёта в BYN"));
        assertThat(ctx.draft().field(CUSTOMER_ACCOUNT).error()).contains("нет счёта в BYN");
        assertThat(ctx.trace().gaps()).anyMatch(g -> g.contains("Счёт плательщика не выбран"));
        assertThat(bank.writes).isEmpty();
    }

    @Test
    void chosenDocumentAccountHasNoWarningAndOneBalanceCall() {
        TestBankData.writeClient(dataDir, "190000001", PROFILE_1, TestBankData.PAYER);
        ExecutionContext ctx = start("повтори последний платёж астре");

        assertThat(ctx.outcome()).isEqualTo(ExecutionOutcome.WAITING_CONFIRMATION);
        assertThat(ctx.draft().value(CUSTOMER_ACCOUNT)).isEqualTo(TestBankData.PAYER);
        assertThat(ctx.draft().field(CUSTOMER_ACCOUNT).error()).isNull();
        assertThat(ctx.trace().facts()).anyMatch(f -> f.text().contains("выбран вами, он есть в профиле клиента"));
        assertThat(bank.calls.stream().filter("balance"::equals).count()).isEqualTo(1);
    }

    @Test
    void payerUnpDifferentFromProfileIsWarning() {
        TestBankData.writeClient(dataDir, "190000009", TestBankData.PAYER);
        withDocuments(TestBankData.doc(1, "1", "10.11.2026", "5000.00", ASTRA, "191111111", TestBankData.ASTRA_ACCOUNT));
        ExecutionContext ctx = start("повтори последний платёж астре");

        assertThat(ctx.outcome()).isEqualTo(ExecutionOutcome.WAITING_CONFIRMATION);
        assertThat(ctx.draft().field(CUSTOMER_UNP).error()).startsWith("Предупреждение").contains("190000009");
        assertThat(ctx.trace().gaps()).anyMatch(g -> g.contains("УНП плательщика"));
        assertThat(bank.calls).contains("balance");
    }

    @Test
    void payerWarningsAreCombinedNotOverwritten() {
        // выбранный счёт из профиля с невалидным IBAN (как в данных банка): предупреждение DraftValidator
        // о контрольных разрядах и предупреждение «счёта из документа нет в профиле» — оба у поля
        TestBankData.writeClient(dataDir, "190000001", PROFILE_1);
        profileWithBalances(TestBankData.balance(PROFILE_1, "933", "BYN", "8000.00"));
        ExecutionContext ctx = start("повтори последний платёж астре", PROFILE_1);

        assertThat(ctx.outcome()).isEqualTo(ExecutionOutcome.WAITING_CONFIRMATION);
        assertThat(ctx.draft().field(CUSTOMER_ACCOUNT).error()).contains("Контрольные разряды").contains("профиле клиента");
    }

    @Test
    void clientProfileFailureStopsWithoutDraft() {
        bank.clientFailure = new BankApiException(500, "Сбой АБС");
        ExecutionContext ctx = start("повтори последний платёж астре", null);

        assertThat(ctx.outcome()).isEqualTo(ExecutionOutcome.FAILED);
        assertThat(ctx.draft()).isNull();
        assertThat(ctx.message()).contains("не могу уточнить, с какого счёта платить").contains("ничего не отправлено");
        assertThat(ctx.trace().failureReason()).contains("GET /api/v1/clients/2000000020").contains("500");
        assertThat(bank.writes).isEmpty();
    }

    @Test
    void plannerHasNoPlanForOtherIntentsYet() {
        assertThat(planner.planFor(Intent.EXPLAIN)).isEmpty();
        assertThat(planner.planFor(Intent.UNKNOWN)).isEmpty();
    }

    /** Делегат, записывающий вызовы: проверяем, что до подтверждения нет create/patch/sign. */
    static class RecordingBank implements BankClient {
        final BankClient delegate;
        final List<String> calls = new ArrayList<>();
        final List<String> writes = new ArrayList<>();
        /** Если задано — соответствующий вызов бросает это (имитация таймаута / ошибки банка). */
        BankApiException createFailure;
        BankApiException patchFailure;
        BankApiException clientFailure;
        BankApiException signFailure;

        RecordingBank(BankClient delegate) {
            this.delegate = delegate;
        }

        @Override
        public ClientDto getClient(long clientId) {
            calls.add("client");
            if (clientFailure != null) {
                throw clientFailure;
            }
            return delegate.getClient(clientId);
        }

        @Override
        public List<CounterpartyDto> getCounterparties(long clientId, String unp, String name) {
            calls.add("counterparties");
            return delegate.getCounterparties(clientId, unp, name);
        }

        @Override
        public BalanceDto getBalance(String accountNumber) {
            calls.add("balance");
            return delegate.getBalance(accountNumber);
        }

        @Override
        public List<DocumentDto> getDocuments(long clientId, DocumentFilter filter) {
            calls.add("documents");
            return delegate.getDocuments(clientId, filter);
        }

        @Override
        public long createDocument(long clientId, PaymentDraft draft) {
            writes.add("create");
            if (createFailure != null) {
                throw createFailure;
            }
            return delegate.createDocument(clientId, draft);
        }

        @Override
        public DocumentDto patchDocument(long clientId, long documentId, PaymentDraft draft) {
            writes.add("patch");
            if (patchFailure != null) {
                throw patchFailure;
            }
            return delegate.patchDocument(clientId, documentId, draft);
        }

        @Override
        public DocumentDto sign(long clientId, long documentId, PaymentDraft draft) {
            writes.add("sign");
            if (signFailure != null) {
                throw signFailure;
            }
            return delegate.sign(clientId, documentId, draft);
        }
    }
}
