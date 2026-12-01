package by.hack.agent.planning;

import by.hack.agent.bank.BankClient;
import by.hack.agent.bank.FakeBankClient;
import by.hack.agent.bank.dto.AttributeDto;
import by.hack.agent.bank.dto.BalanceDto;
import by.hack.agent.bank.dto.ClientDto;
import by.hack.agent.bank.dto.CounterpartyDto;
import by.hack.agent.bank.dto.DocumentDto;
import by.hack.agent.draft.DraftBuilder;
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
import by.hack.agent.trace.Trace;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static by.hack.agent.bank.PaydocAttr.*;
import static by.hack.agent.execution.StepStatus.*;
import static org.assertj.core.api.Assertions.assertThat;

/** Сценарий дня 1 «повтори последний платёж астре» на FakeBankClient с временным data/. */
class RepeatPaymentPlanTest {

    private static final long CLIENT = 2000000020L;
    private static final String PAYER = "BY13NBRB36000000000000000000";
    private static final LocalDate TODAY = LocalDate.of(2026, 12, 1);

    @TempDir
    Path dataDir;

    private RecordingBank bank;
    private Planner planner;
    private final Executor executor = new Executor();
    private final FallbackParser parser = new FallbackParser();

    @BeforeEach
    void setUp() throws IOException {
        writeData("24950.00");
    }

    private void writeData(String balance) throws IOException {
        write("clients.json", """
                [ { "id": 2000000020, "name": "ИП Тестов Т.Т.", "unp": "190000001", "accounts": ["%s"] } ]
                """.formatted(PAYER));
        write("balances.json", """
                [ { "accountNumber": "%s", "clientId": 2000000020,
                    "currency": { "code": "933", "alphaCode": "BYN" }, "balance": "%s" } ]
                """.formatted(PAYER, balance));
        write("statuses.json", """
                [ { "id": 17001, "name": "Черновик" }, { "id": 17010, "name": "Готов к подписанию" },
                  { "id": 17020, "name": "Принят банком" }, { "id": 17041, "name": "Исполнен" } ]
                """);
        write("counterparties/2000000020.json", """
                [ { "counterparty_id": "cp-1", "name": "ООО \\"АСТРА\\"", "unp": "191111111",
                    "account": "BY20BPSB30120000000000000000", "bank": "ОАО \\"БПС-Сбербанк\\"", "bic": "BPSBBY2X" },
                  { "counterparty_id": "cp-2", "name": "УП Белтехсервис", "unp": "192222222",
                    "account": "BY30BPSB30120000000000000001", "bank": "ОАО \\"БПС-Сбербанк\\"", "bic": "BPSBBY2X" } ]
                """);
        write("documents/2000000020.json", "[" + String.join(",",
                doc(20095190, "105", "01.10.2026", "3000.00", "ООО \\\"АСТРА\\\"", "191111111"),
                doc(20095191, "112", "10.11.2026", "5000.00", "ООО \\\"АСТРА\\\"", "191111111"),
                doc(20095192, "118", "20.11.2026", "700.00", "УП Белтехсервис", "192222222"))
                + "]");
        bank = new RecordingBank(new FakeBankClient(Jackson2ObjectMapperBuilder.json().build(), dataDir));
        planner = new Planner(bank, new CounterpartyResolver(), new DraftBuilder());
    }

    private static String doc(long id, String number, String date, String amount, String contragent, String unp) {
        return """
                { "id": %d, "docType": "PAYDOCBY", "isFavorite": false, "status": { "id": 17041, "name": "Исполнен" },
                  "attributes": [
                    { "enumName": "COMMON_COLUMNS_DOC_NUMBER", "value": "%s" },
                    { "enumName": "COMMON_COLUMNS_DOC_DATE", "value": "%s" },
                    { "enumName": "COMMON_COLUMNS_AMOUNT", "value": "%s" },
                    { "enumName": "COMMON_COLUMNS_CUSTOMER_ACCOUNT", "value": "%s" },
                    { "enumName": "COMMON_COLUMNS_CUSTOMER_UNP", "value": "190000001" },
                    { "enumName": "COMMON_COLUMNS_CONTRAGENT", "value": "%s" },
                    { "enumName": "COMMON_COLUMNS_CONTRAGENT_IDENTIFICATION_NUMBER", "value": "%s" },
                    { "enumName": "COMMON_COLUMNS_CONTRAGENT_ACCOUNT", "value": "BY20BPSB30120000000000000000" },
                    { "enumName": "COMMON_COLUMNS_CONTRAGENT_BANK_BIC", "value": "BPSBBY2X" },
                    { "enumName": "CONTRAGENT_BANK_NAME", "value": "ОАО \\"БПС-Сбербанк\\"" },
                    { "enumName": "PAYMENT_PURPOSE", "value": "Оплата по договору" },
                    { "enumName": "COMMON_COLUMNS_DOC_REFERENCE", "value": "REF-%d" },
                    { "enumName": "COMMON_COLUMNS_DATE_EXECUTION", "value": "%s 12:00:00" } ] }
                """.formatted(id, number, date, amount, PAYER, contragent, unp, id, date);
    }

    private void write(String relative, String json) throws IOException {
        Path file = dataDir.resolve(relative);
        Files.createDirectories(file.getParent());
        Files.writeString(file, json, StandardCharsets.UTF_8);
    }

    private ExecutionContext start(String text) {
        ExecutionContext ctx = new ExecutionContext(CLIENT, parser.parse(text), TODAY);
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
                .anyMatch(s -> s.contains("/balance"));
        assertThat(t.assumptions()).anyMatch(a -> a.contains("«астре» понят как ООО \"АСТРА\""));
        assertThat(t.gaps()).isEmpty();
        assertThat(ctx.suggestions()).contains("Изменить сумму");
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
    void insufficientBalanceIsGapAndFieldError() throws IOException {
        writeData("1000.00");
        ExecutionContext ctx = start("повтори последний платёж астре");
        assertThat(ctx.outcome()).isEqualTo(ExecutionOutcome.WAITING_CONFIRMATION);
        assertThat(ctx.trace().gaps()).anyMatch(g -> g.contains("больше остатка"));
        assertThat(ctx.draft().field(AMOUNT).error()).contains("1000.00");
    }

    @Test
    void plannerHasNoPlanForOtherIntentsYet() {
        assertThat(planner.planFor(Intent.BALANCE)).isEmpty();
    }

    /** Делегат, записывающий вызовы: проверяем, что до подтверждения нет create/patch/sign. */
    static class RecordingBank implements BankClient {
        final BankClient delegate;
        final List<String> calls = new ArrayList<>();
        final List<String> writes = new ArrayList<>();

        RecordingBank(BankClient delegate) {
            this.delegate = delegate;
        }

        @Override
        public ClientDto getClient(long clientId) {
            calls.add("client");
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
        public long createDocument(long clientId) {
            writes.add("create");
            return delegate.createDocument(clientId);
        }

        @Override
        public DocumentDto patchDocument(long clientId, long documentId, List<AttributeDto> attributes) {
            writes.add("patch");
            return delegate.patchDocument(clientId, documentId, attributes);
        }

        @Override
        public DocumentDto sign(long clientId, long documentId) {
            writes.add("sign");
            return delegate.sign(clientId, documentId);
        }
    }
}
