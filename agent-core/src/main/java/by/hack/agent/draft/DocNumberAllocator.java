package by.hack.agent.draft;

import by.hack.agent.bank.dto.DocumentDto;
import org.springframework.stereotype.Component;

import java.math.BigInteger;
import java.util.Collection;
import java.util.HashMap;
import java.util.Map;

/**
 * Номер нового документа: max(максимальный номер в банке, последний выданный агентом) + 1.
 * Помнит выданные номера, поэтому два параллельных черновика одного клиента не получат одинаковый номер
 * (в пределах процесса агента; номер — предложение агента, source=AGENT, банк может его отвергнуть).
 */
@Component
public class DocNumberAllocator {

    private final Map<Long, BigInteger> lastIssued = new HashMap<>();

    public synchronized String next(long clientId, Collection<DocumentDto> knownDocuments) {
        BigInteger maxInBank = new BigInteger(DraftBuilder.nextDocNumber(knownDocuments)).subtract(BigInteger.ONE);
        BigInteger base = maxInBank.max(lastIssued.getOrDefault(clientId, BigInteger.ZERO));
        BigInteger next = base.add(BigInteger.ONE);
        lastIssued.put(clientId, next);
        return next.toString();
    }

    /**
     * Черновик отменён / истёк / не прошёл проверку — номер в банк не ушёл. Если это последний выданный номер,
     * он возвращается, чтобы в нумерации не было дыр. Номер из середины (уже выдан следующий) не возвращается:
     * иначе два черновика получили бы один номер.
     */
    public synchronized void release(long clientId, String number) {
        if (number == null || !number.trim().matches("\\d+")) {
            return;
        }
        BigInteger n = new BigInteger(number.trim());
        if (n.equals(lastIssued.get(clientId))) {
            lastIssued.put(clientId, n.subtract(BigInteger.ONE));
        }
    }
}
