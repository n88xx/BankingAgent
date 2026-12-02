package by.hack.agent.audit;

import by.hack.agent.bank.BankApiException;
import by.hack.agent.bank.BankClient;
import by.hack.agent.bank.RequestIdHolder;
import by.hack.agent.bank.WriteGuard;
import by.hack.agent.bank.dto.BalanceDto;
import by.hack.agent.bank.dto.ClientDto;
import by.hack.agent.bank.dto.CounterpartyDto;
import by.hack.agent.bank.dto.DocumentDto;
import by.hack.agent.draft.PaymentDraft;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Декоратор над любым BankClient: каждый вызов банка → API_CALL или API_ERROR в журнале (контракт C).
 * Генерирует X-Request-ID (через RequestIdHolder его подхватывает HttpBankClient), меряет latencyMs.
 * Бизнес-код вызовы банка вручную не логирует.
 *
 * Изменяющий вызов без CONFIRMED-черновика блокируется здесь же, до делегата, и тоже попадает в журнал
 * (API_ERROR, details.blocked=true) — попытка нарушить красную линию 2 видна в аудите.
 */
public class AuditingBankClient implements BankClient {

    private final BankClient delegate;
    private final AuditLogger audit;

    public AuditingBankClient(BankClient delegate, AuditLogger audit) {
        this.delegate = delegate;
        this.audit = audit;
    }

    public BankClient delegate() {
        return delegate;
    }

    @Override
    public ClientDto getClient(long clientId) {
        return call("GET", "/api/v1/clients/" + clientId, null, 200, Map.of(),
                () -> delegate.getClient(clientId), r -> Map.of());
    }

    @Override
    public List<CounterpartyDto> getCounterparties(long clientId, String unp, String name) {
        Map<String, Object> query = new LinkedHashMap<>();
        if (unp != null) {
            query.put("unp", unp);
        }
        if (name != null) {
            query.put("name", name);
        }
        return call("GET", "/api/v1/clients/" + clientId + "/counterparties", null, 200, query,
                () -> delegate.getCounterparties(clientId, unp, name), r -> Map.of("count", r.size()));
    }

    @Override
    public BalanceDto getBalance(String accountNumber) {
        return call("GET", "/api/v1/accounts/" + accountNumber + "/balance", null, 200, Map.of(),
                () -> delegate.getBalance(accountNumber), r -> Map.of());
    }

    @Override
    public List<DocumentDto> getDocuments(long clientId, DocumentFilter filter) {
        Map<String, Object> query = new LinkedHashMap<>();
        if (filter != null) {
            putIfSet(query, "docType", filter.docType());
            putIfSet(query, "statusId", filter.statusId());
            putIfSet(query, "dateFrom", filter.dateFrom() == null ? null : filter.dateFrom().toString());
            putIfSet(query, "dateTo", filter.dateTo() == null ? null : filter.dateTo().toString());
            putIfSet(query, "isFavorite", filter.isFavorite());
            putIfSet(query, "limit", filter.limit());
            putIfSet(query, "offset", filter.offset());
        }
        return call("GET", "/api/v1/clients/" + clientId + "/documents", null, 200, query,
                () -> delegate.getDocuments(clientId, filter), r -> Map.of("count", r.size()));
    }

    @Override
    public long createDocument(long clientId, PaymentDraft draft) {
        String endpoint = "/api/v1/clients/" + clientId + "/documents";
        guard("POST", endpoint, draft);
        return call("POST", endpoint, draft, 201, Map.of(),
                () -> delegate.createDocument(clientId, draft), id -> Map.of("documentId", id));
    }

    @Override
    public DocumentDto patchDocument(long clientId, long documentId, PaymentDraft draft) {
        String endpoint = "/api/v1/clients/" + clientId + "/documents/" + documentId;
        guard("PATCH", endpoint, draft);
        return call("PATCH", endpoint, draft, 200, Map.of("attributes", draft.toAttributes().size()),
                () -> delegate.patchDocument(clientId, documentId, draft), AuditingBankClient::statusDetails);
    }

    @Override
    public DocumentDto sign(long clientId, long documentId, PaymentDraft draft) {
        String endpoint = "/api/v1/clients/" + clientId + "/documents/" + documentId + "/sign";
        guard("POST", endpoint, draft);
        return call("POST", endpoint, draft, 200, Map.of(),
                () -> delegate.sign(clientId, documentId, draft), AuditingBankClient::statusDetails);
    }

    // ------------------------------------------------------------------------

    private void guard(String method, String endpoint, PaymentDraft draft) {
        try {
            WriteGuard.requireConfirmed(draft);
        } catch (IllegalStateException e) {
            audit.apiCall(AuditType.API_ERROR, null, method, endpoint, null, 0, draft,
                    Map.of("blocked", true, "reason", e.getMessage()));
            throw e;
        }
    }

    /**
     * GET повторяется ровно один раз на 5xx и таймаут (status=0): чтение безопасно повторять, а сбой АБС часто
     * разовый. Каждая попытка — отдельный вызов со своим X-Request-ID и своей записью (details.attempt = 1, 2).
     * Изменяющие вызовы (POST / PATCH / sign) не повторяются никогда: банк мог выполнить первый, и повтор создал бы
     * второй документ.
     */
    private <T> T call(String method, String endpoint, PaymentDraft draft, int okStatus, Map<String, Object> request,
                       Supplier<T> action, Function<T, Map<String, Object>> resultDetails) {
        if (!"GET".equals(method)) {
            return attempt(method, endpoint, draft, okStatus, request, action, resultDetails, 0);
        }
        try {
            return attempt(method, endpoint, draft, okStatus, request, action, resultDetails, 1);
        } catch (BankApiException e) {
            if (e.status() != 0 && e.status() < 500) {
                throw e; // 4xx — банк ответил по существу, повтор ничего не изменит
            }
            return attempt(method, endpoint, draft, okStatus, request, action, resultDetails, 2);
        }
    }

    /** Одна попытка вызова банка. attempt = 0 — изменяющий вызов (без номера попытки), 1 / 2 — попытки GET. */
    private <T> T attempt(String method, String endpoint, PaymentDraft draft, int okStatus, Map<String, Object> query,
                          Supplier<T> action, Function<T, Map<String, Object>> resultDetails, int attempt) {
        Map<String, Object> request = new LinkedHashMap<>(query);
        if (attempt > 0) {
            request.put("attempt", attempt);
        }
        String requestId = UUID.randomUUID().toString();
        if (!"GET".equals(method)) {
            // след в журнале ДО обращения к банку: если процесс упадёт после sign, попытка всё равно видна;
            // если журнал не пишется — AuditUnavailableException, банк не вызывается (fail closed)
            Map<String, Object> details = new LinkedHashMap<>(request);
            details.put("phase", "request");
            audit.apiCallStrict(AuditType.API_CALL, requestId, method, endpoint, draft, details);
        }
        RequestIdHolder.set(requestId);
        long started = System.nanoTime();
        try {
            T result = action.get();
            Map<String, Object> details = new LinkedHashMap<>(request);
            details.putAll(resultDetails.apply(result));
            if (!"GET".equals(method)) {
                details.put("phase", "response");
            }
            audit.apiCall(AuditType.API_CALL, requestId, method, endpoint, okStatus, elapsedMs(started), draft, details);
            return result;
        } catch (BankApiException e) {
            Map<String, Object> details = new LinkedHashMap<>(request);
            details.put("message", e.getMessage());
            audit.apiCall(AuditType.API_ERROR, requestId, method, endpoint, e.status() > 0 ? e.status() : null,
                    elapsedMs(started), draft, details);
            throw e;
        } catch (RuntimeException e) {
            Map<String, Object> details = new LinkedHashMap<>(request);
            details.put("error", e.getClass().getSimpleName());
            audit.apiCall(AuditType.API_ERROR, requestId, method, endpoint, null, elapsedMs(started), draft, details);
            throw e;
        } finally {
            RequestIdHolder.clear();
        }
    }

    private static Map<String, Object> statusDetails(DocumentDto d) {
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("documentId", d.id());
        if (d.status() != null) {
            details.put("statusId", d.status().id());
            details.put("status", d.status().name());
        }
        return details;
    }

    private static void putIfSet(Map<String, Object> map, String key, Object value) {
        if (value != null) {
            map.put(key, value);
        }
    }

    private static long elapsedMs(long startedNanos) {
        return (System.nanoTime() - startedNanos) / 1_000_000;
    }
}
