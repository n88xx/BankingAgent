package by.hack.agent.bank;

import by.hack.agent.bank.dto.AttributeDto;
import by.hack.agent.bank.dto.BalanceDto;
import by.hack.agent.bank.dto.ClientDto;
import by.hack.agent.bank.dto.CounterpartyDto;
import by.hack.agent.bank.dto.DocumentDto;

import java.time.LocalDate;
import java.util.List;

/**
 * Доступ к API банка (контракт A, CLAUDE.md 6).
 * Реализации: FakeBankClient (bank.mode=fake), HttpBankClient (bank.mode=http); поверх них AuditingBankClient.
 *
 * ВАЖНО (красная линия 2): изменяющие методы create / patch / sign вызываются только для черновика
 * в состоянии CONFIRMED. Проверка стоит в ConfirmationService и в реализации этих методов.
 */
public interface BankClient {

    ClientDto getClient(long clientId);

    /** unp, name — необязательные фильтры (null = без фильтра). */
    List<CounterpartyDto> getCounterparties(long clientId, String unp, String name);

    BalanceDto getBalance(String accountNumber);

    List<DocumentDto> getDocuments(long clientId, DocumentFilter filter);

    long createDocument(long clientId);

    DocumentDto patchDocument(long clientId, long documentId, List<AttributeDto> attributes);

    DocumentDto sign(long clientId, long documentId);

    /** Query-параметры GET /documents. null = параметр не передаётся. */
    record DocumentFilter(String docType, Integer statusId, LocalDate dateFrom, LocalDate dateTo,
                          Boolean isFavorite, Integer limit, Integer offset) {

        public static DocumentFilter payments() {
            return new DocumentFilter("PAYDOCBY", null, null, null, null, 100, 0);
        }
    }
}
