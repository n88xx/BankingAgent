package by.hack.agent.audit;

/**
 * Журнал аудита не записался, а действие требует следа в журнале (красная линия 6): действие не выполняется.
 * Сообщение — для пользователя.
 */
public class AuditUnavailableException extends IllegalStateException {

    public AuditUnavailableException(AuditType type) {
        super("Журнал аудита недоступен (событие " + type + " не записано), поэтому операция остановлена "
                + "до обращения к банку.");
    }
}
