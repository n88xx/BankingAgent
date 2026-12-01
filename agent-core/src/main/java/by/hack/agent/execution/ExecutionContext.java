package by.hack.agent.execution;

import by.hack.agent.bank.dto.BalanceDto;
import by.hack.agent.bank.dto.CounterpartyDto;
import by.hack.agent.bank.dto.DocumentDto;
import by.hack.agent.draft.PaymentDraft;
import by.hack.agent.nlu.ParsedRequest;
import by.hack.agent.trace.Trace;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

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
}
