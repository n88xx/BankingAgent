package by.hack.agent.audit;

/**
 * sessionId и traceId текущей обработки сообщения (поток запроса). Нужны AuditingBankClient, чтобы вызовы банка
 * попадали в журнал с правильной сессией без протаскивания идентификаторов через бизнес-код.
 *
 * Использование: {@code try (var scope = AuditContext.open(sessionId, traceId)) { ... }}.
 */
public final class AuditContext {

    private record Ids(String sessionId, String traceId) {}

    private static final ThreadLocal<Ids> CURRENT = new ThreadLocal<>();

    private AuditContext() {
    }

    public static Scope open(String sessionId, String traceId) {
        Ids previous = CURRENT.get();
        CURRENT.set(new Ids(sessionId, traceId));
        return () -> {
            if (previous == null) {
                CURRENT.remove();
            } else {
                CURRENT.set(previous);
            }
        };
    }

    public static String sessionId() {
        Ids ids = CURRENT.get();
        return ids == null ? null : ids.sessionId();
    }

    public static String traceId() {
        Ids ids = CURRENT.get();
        return ids == null ? null : ids.traceId();
    }

    /** AutoCloseable без checked-исключения. */
    public interface Scope extends AutoCloseable {
        @Override
        void close();
    }
}
