package by.hack.agent;

import by.hack.agent.audit.AuditLogger;
import by.hack.agent.audit.AuditingBankClient;
import by.hack.agent.bank.BankApiException;
import by.hack.agent.bank.BankClient;
import by.hack.agent.bank.FakeBankClient;
import by.hack.agent.bank.dto.BalanceDto;
import by.hack.agent.bank.dto.ClientDto;
import by.hack.agent.bank.dto.CounterpartyDto;
import by.hack.agent.bank.dto.DocumentDto;
import by.hack.agent.draft.PaymentDraft;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Аналог включателя сбоев mock-bank (CLAUDE.md 6.6) для тестов agent-core: операция («client», «counterparties»,
 * «balance», «documents», «create», «patch», «sign») бросает заданную ошибку, пока сбой не снят. Стоит ПОД
 * AuditingBankClient, поэтому повтор GET и журнал работают как в бою. Счётчик вызовов — по операции.
 */
public class FaultInjectingBankClient implements BankClient {

    private final BankClient delegate;
    private final Map<String, BankApiException> faults = new ConcurrentHashMap<>();
    private final Map<String, AtomicInteger> calls = new ConcurrentHashMap<>();
    private final Map<String, AtomicInteger> remaining = new ConcurrentHashMap<>();

    public FaultInjectingBankClient(BankClient delegate) {
        this.delegate = delegate;
    }

    public void fail(String operation, int status) {
        failTimes(operation, status, Integer.MAX_VALUE);
    }

    /** Сбой только на ближайшие times вызовов операции (разовый сбой АБС). */
    public void failTimes(String operation, int status, int times) {
        faults.put(operation, new BankApiException(status, status == 0 ? "Банк не ответил за 5 с" : "Сбой АБС (имитация " + status + ")"));
        remaining.put(operation, new AtomicInteger(times));
    }

    public void heal() {
        faults.clear();
        remaining.clear();
    }

    public int calls(String operation) {
        return calls.getOrDefault(operation, new AtomicInteger()).get();
    }

    public void resetCalls() {
        calls.clear();
    }

    private void enter(String operation) {
        calls.computeIfAbsent(operation, k -> new AtomicInteger()).incrementAndGet();
        BankApiException e = faults.get(operation);
        AtomicInteger left = remaining.get(operation);
        if (e != null && left != null && left.getAndDecrement() > 0) {
            throw new BankApiException(e.status(), e.getMessage());
        }
    }

    @Override
    public ClientDto getClient(long clientId) {
        enter("client");
        return delegate.getClient(clientId);
    }

    @Override
    public List<CounterpartyDto> getCounterparties(long clientId, String unp, String name) {
        enter("counterparties");
        return delegate.getCounterparties(clientId, unp, name);
    }

    @Override
    public BalanceDto getBalance(String accountNumber) {
        enter("balance");
        return delegate.getBalance(accountNumber);
    }

    @Override
    public List<DocumentDto> getDocuments(long clientId, DocumentFilter filter) {
        enter("documents");
        return delegate.getDocuments(clientId, filter);
    }

    @Override
    public long createDocument(long clientId, PaymentDraft draft) {
        enter("create");
        return delegate.createDocument(clientId, draft);
    }

    @Override
    public DocumentDto patchDocument(long clientId, long documentId, PaymentDraft draft) {
        enter("patch");
        return delegate.patchDocument(clientId, documentId, draft);
    }

    @Override
    public DocumentDto sign(long clientId, long documentId, PaymentDraft draft) {
        enter("sign");
        return delegate.sign(clientId, documentId, draft);
    }

    /** Подключение в @SpringBootTest: @Import(FaultInjectingBankClient.Config.class). */
    @TestConfiguration
    public static class Config {

        @Bean
        public FaultInjectingBankClient faultInjectingBankClient(ObjectMapper mapper, @Value("${data.dir}") String dataDir,
                                                                 Clock clock) {
            return new FaultInjectingBankClient(new FakeBankClient(mapper, Path.of(dataDir), clock));
        }

        @Bean
        @Primary
        public BankClient faultyAuditedBankClient(FaultInjectingBankClient faults, AuditLogger audit) {
            return new AuditingBankClient(faults, audit);
        }
    }
}
