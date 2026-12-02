package by.hack.agent.execution;

import by.hack.agent.bank.dto.BalanceDto;
import by.hack.agent.bank.dto.ClientDto;
import by.hack.agent.bank.dto.CounterpartyDto;
import by.hack.agent.bank.dto.DocumentDto;
import by.hack.agent.draft.PaymentDraft;
import by.hack.agent.nlu.ParsedRequest;
import by.hack.agent.trace.Trace;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Состояние выполнения плана: входные данные, результаты шагов, трасса и plan[] для UI.
 * Шаги читают и пишут сюда; Executor ведёт статусы шагов.
 * Живёт в сессии между run() и resume(). Один запрос — один поток, синхронизация не нужна.
 */
public class ExecutionContext {

    private final long clientId;
    private final ParsedRequest request;
    private final LocalDate today;
    private final Trace trace = new Trace();
    private final List<StepView> steps = new ArrayList<>();
    private final List<String> suggestions = new ArrayList<>();

    private Plan plan;
    private ExecutionOutcome outcome = ExecutionOutcome.NOT_STARTED;
    private int waitingStep = -1;
    /** Текст для пользователя при EMPTY / FAILED (что случилось). */
    private String message;

    private CounterpartyDto counterparty;
    private List<DocumentDto> payments = List.of();
    private DocumentDto lastDocument;
    private PaymentDraft draft;
    private BalanceDto balance;
    private Long createdDocumentId;
    private DocumentDto signedDocument;
    /** Название изменяющего шага, результат которого неизвестен (таймаут / 5xx): банк мог его выполнить. */
    private String writeOutcomeUnknown;

    /** Профиль клиента (GET /clients/{id}), если уже получен в этом плане. */
    private ClientDto client;
    /** Остатки, уже полученные в этом плане (по нормализованному IBAN): второй раз банк не вызываем. */
    private final Map<String, BalanceDto> balances = new LinkedHashMap<>();
    /** Счёт плательщика, выбранный агентом для черновика (R1), или null. */
    private String payerAccount;
    /** Счёт, который пользователь выбрал в ответ на уточнение «с какого счёта платить?». */
    private String preferredPayerAccount;
    /** Предупреждение к полю счёта плательщика (подставлен счёт из профиля). */
    private String payerWarning;
    /** Блокирующая проблема счёта плательщика (в профиле нет BYN-счёта). */
    private String payerBlocking;
    /** Варианты ответа на уточнение «с какого счёта платить?». */
    private List<String> payerOptions = List.of();
    /** Текст ответа для операций без черновика (поиск, остаток, статус, прогноз). */
    private String answer;
    /** Найденные документы (поиск платежа / статус). */
    private List<DocumentDto> found = List.of();
    private Long sessionDocumentId;

    public ExecutionContext(long clientId, ParsedRequest request, LocalDate today) {
        this.clientId = clientId;
        this.request = request;
        this.today = today;
    }

    // ------------------------------------------------ управление шагами (Executor)

    void start(Plan plan) {
        this.plan = plan;
        steps.clear();
        plan.steps().forEach(s -> steps.add(new StepView(s.title(), StepStatus.PENDING)));
        outcome = ExecutionOutcome.NOT_STARTED;
        waitingStep = -1;
        message = null;
    }

    void setStatus(int index, StepStatus status) {
        steps.set(index, new StepView(steps.get(index).title(), status));
    }

    void finish(ExecutionOutcome outcome, String message) {
        this.outcome = outcome;
        this.message = message;
    }

    void setWaitingStep(int index) {
        this.waitingStep = index;
    }

    // ------------------------------------------------ чтение

    public long clientId() {
        return clientId;
    }

    public ParsedRequest request() {
        return request;
    }

    public LocalDate today() {
        return today;
    }

    public Trace trace() {
        return trace;
    }

    public Plan plan() {
        return plan;
    }

    /** plan[] для ответа UI. */
    public List<StepView> steps() {
        return Collections.unmodifiableList(steps);
    }

    public List<String> suggestions() {
        return Collections.unmodifiableList(suggestions);
    }

    public ExecutionOutcome outcome() {
        return outcome;
    }

    public int waitingStep() {
        return waitingStep;
    }

    public String message() {
        return message;
    }

    // ------------------------------------------------ результаты шагов

    public void suggest(String suggestion) {
        if (!suggestions.contains(suggestion)) {
            suggestions.add(suggestion);
        }
    }

    public CounterpartyDto counterparty() {
        return counterparty;
    }

    public void setCounterparty(CounterpartyDto counterparty) {
        this.counterparty = counterparty;
    }

    /** Все платёжные документы клиента, полученные на шаге поиска (для номера нового документа). */
    public List<DocumentDto> payments() {
        return payments;
    }

    public void setPayments(List<DocumentDto> payments) {
        this.payments = List.copyOf(payments);
    }

    public DocumentDto lastDocument() {
        return lastDocument;
    }

    public void setLastDocument(DocumentDto lastDocument) {
        this.lastDocument = lastDocument;
    }

    public PaymentDraft draft() {
        return draft;
    }

    public void setDraft(PaymentDraft draft) {
        this.draft = draft;
    }

    public BalanceDto balance() {
        return balance;
    }

    public void setBalance(BalanceDto balance) {
        this.balance = balance;
    }

    public Long createdDocumentId() {
        return createdDocumentId;
    }

    public void setCreatedDocumentId(Long createdDocumentId) {
        this.createdDocumentId = createdDocumentId;
    }

    public DocumentDto signedDocument() {
        return signedDocument;
    }

    public void setSignedDocument(DocumentDto signedDocument) {
        this.signedDocument = signedDocument;
    }

    public String writeOutcomeUnknown() {
        return writeOutcomeUnknown;
    }

    public void setWriteOutcomeUnknown(String stepTitle) {
        this.writeOutcomeUnknown = stepTitle;
    }

    public ClientDto client() {
        return client;
    }

    public void setClient(ClientDto client) {
        this.client = client;
    }

    /** Остаток, уже полученный в этом плане, или null. key — IBAN (нормализуется). */
    public BalanceDto cachedBalance(String account) {
        return account == null ? null : balances.get(normalizeAccount(account));
    }

    public void cacheBalance(String account, BalanceDto balance) {
        balances.put(normalizeAccount(account), balance);
    }

    private static String normalizeAccount(String account) {
        return account.replaceAll("\\s+", "").toUpperCase(java.util.Locale.ROOT);
    }

    public String payerAccount() {
        return payerAccount;
    }

    public void setPayerAccount(String payerAccount) {
        this.payerAccount = payerAccount;
    }

    public String preferredPayerAccount() {
        return preferredPayerAccount;
    }

    public void setPreferredPayerAccount(String preferredPayerAccount) {
        this.preferredPayerAccount = preferredPayerAccount;
    }

    public String payerWarning() {
        return payerWarning;
    }

    public void setPayerWarning(String payerWarning) {
        this.payerWarning = payerWarning;
    }

    public String payerBlocking() {
        return payerBlocking;
    }

    public void setPayerBlocking(String payerBlocking) {
        this.payerBlocking = payerBlocking;
    }

    public List<String> payerOptions() {
        return payerOptions;
    }

    public void setPayerOptions(List<String> payerOptions) {
        this.payerOptions = List.copyOf(payerOptions);
    }

    public String answer() {
        return answer;
    }

    public void setAnswer(String answer) {
        this.answer = answer;
    }

    /** id документа, созданного в банке в этой сессии (для STATUS_CHECK), или null. */
    public Long sessionDocumentId() {
        return sessionDocumentId;
    }

    public void setSessionDocumentId(Long sessionDocumentId) {
        this.sessionDocumentId = sessionDocumentId;
    }

    public List<DocumentDto> found() {
        return found;
    }

    public void setFound(List<DocumentDto> found) {
        this.found = List.copyOf(found);
    }
}
