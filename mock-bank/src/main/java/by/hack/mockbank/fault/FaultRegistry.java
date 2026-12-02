package by.hack.mockbank.fault;

import by.hack.mockbank.error.BankException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Включатель сбоев (CLAUDE.md 6.6), только для демо. Источники: заголовок X-Mock-Fault (один запрос) или
 * POST /admin/faults (до выключения). Режимы: 500 — ошибка АБС; empty — пустой результат (список → [], объект → 404);
 * delay — ответ через mock.delay-seconds (по умолчанию 7 с, больше таймаута агента 5 с).
 */
@Component
public class FaultRegistry {

    private static final Logger log = LoggerFactory.getLogger(FaultRegistry.class);

    public static final Set<String> ENDPOINTS = Set.of("balance", "documents", "counterparties", "client", "create", "patch", "sign");
    public static final Set<String> MODES = Set.of("500", "empty", "delay");

    private final Map<String, String> active = new ConcurrentHashMap<>();
    private final long delayMs;

    public FaultRegistry(@Value("${mock.delay-seconds:7}") long delaySeconds) {
        this.delayMs = delaySeconds * 1000;
    }

    public void set(String endpoint, String mode) {
        if (endpoint == null || !ENDPOINTS.contains(endpoint)) {
            throw BankException.badRequest("endpoint должен быть одним из " + new java.util.TreeSet<>(ENDPOINTS));
        }
        if ("off".equals(mode)) {
            active.remove(endpoint);
        } else if (mode != null && MODES.contains(mode)) {
            active.put(endpoint, mode);
        } else {
            throw BankException.badRequest("mode должен быть одним из 500, empty, delay, off");
        }
        log.warn("mock-bank: сбой {} → {}", endpoint, mode);
    }

    public Map<String, String> active() {
        return new TreeMap<>(active);
    }

    public void clear() {
        active.clear();
    }

    /**
     * Применить сбой к вызову. 500 → исключение, delay → пауза, затем обычная обработка.
     * @return true, если нужно вернуть пустой результат (режим empty)
     */
    public boolean apply(String endpoint, String headerMode) {
        String mode = headerMode != null && !headerMode.isBlank() ? headerMode.strip() : active.get(endpoint);
        if (mode == null) {
            return false;
        }
        switch (mode) {
            case "500" -> throw new BankException(500, "Сбой АБС (имитация mock-bank, endpoint=" + endpoint + ")");
            case "delay" -> {
                try {
                    Thread.sleep(delayMs);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return false;
            }
            case "empty" -> {
                return true;
            }
            default -> throw BankException.badRequest("Неизвестный режим X-Mock-Fault: " + mode);
        }
    }
}
