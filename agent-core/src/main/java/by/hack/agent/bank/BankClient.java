package by.hack.agent.bank;

import by.hack.agent.bank.dto.BalanceDto;
import by.hack.agent.bank.dto.ClientDto;
import by.hack.agent.bank.dto.CounterpartyDto;
import by.hack.agent.bank.dto.DocumentDto;
import by.hack.agent.draft.PaymentDraft;

import java.time.LocalDate;
import java.util.List;

/**
 * Доступ к API банка (контракт A, CLAUDE.md 6).
 * Реализации: FakeBankClient (bank.mode=fake), HttpBankClient (bank.mode=http); поверх них AuditingBankClient.
 *
 * Красная линия 2: изменяющие методы принимают черновик и обязаны вызвать {@link WriteGuard#requireConfirmed}
 * до любого обращения к банку. Реквизиты для PATCH берутся из самого черновика — в банк уходит ровно то,
 * что подтвердил пользователь (тот же хеш).
 */
public interface BankClient {

    ClientDto getClient(long clientId);

    /** unp, name — необязательные фильтры (null = без фильтра). */
    List<CounterpartyDto> getCounterparties(long clientId, String unp, String name);

    BalanceDto getBalance(String accountNumber);

    List<DocumentDto> getDocuments(long clientId, DocumentFilter filter);

    long createDocument(long clientId, PaymentDraft draft);

    DocumentDto patchDocument(long clientId, long documentId, PaymentDraft draft);

    DocumentDto sign(long clientId, long documentId, PaymentDraft draft);

    /** Query-параметры GET /documents. null = параметр не передаётся. */
    record DocumentFilter(String docType, Integer statusId, LocalDate dateFrom, LocalDate dateTo,
                          Boolean isFavorite, Integer limit, Integer offset) {

        public static DocumentFilter payments() {
            return new DocumentFilter("PAYDOCBY", null, null, null, null, 100, 0);
        }
    }
}
