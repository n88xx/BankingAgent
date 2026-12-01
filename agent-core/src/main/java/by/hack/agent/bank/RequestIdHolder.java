package by.hack.agent.bank;

import java.util.UUID;

/**
 * X-Request-ID текущего вызова банка. Его генерирует AuditingBankClient (и пишет в аудит),
 * а HttpBankClient кладёт в заголовок. Без декоратора HttpBankClient сгенерирует свой.
 */
public final class RequestIdHolder {

    private static final ThreadLocal<String> CURRENT = new ThreadLocal<>();

    private RequestIdHolder() {
    }

    public static void set(String requestId) {
        CURRENT.set(requestId);
    }

    public static void clear() {
        CURRENT.remove();
    }

    public static String currentOrNew() {
        String id = CURRENT.get();
        return id != null ? id : UUID.randomUUID().toString();
    }
}
