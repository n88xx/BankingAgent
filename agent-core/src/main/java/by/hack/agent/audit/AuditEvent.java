package by.hack.agent.audit;

import java.util.Map;

/**
 * Одна строка logs/audit.jsonl (контракт C). Поля и их порядок — как в CLAUDE.md 8; null-поля пишутся явно.
 * ts — ISO-8601 UTC с миллисекундами.
 */
public record AuditEvent(
        String ts,
        String sessionId,
        String traceId,
        AuditType type,
        String requestId,
        String method,
        String endpoint,
        Integer httpStatus,
        Long latencyMs,
        String draftId,
        String draftHash,
        Map<String, Object> details) {}
