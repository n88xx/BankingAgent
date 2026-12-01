package by.hack.agent.audit;

import by.hack.agent.draft.PaymentDraft;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Clock;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Журнал аудита (контракт C, красная линия 6): строка JSON на событие в audit.file + копия в памяти
 * для GET /api/audit. Это журнал операций (вызовы банка, решения о подтверждении), а не транскрипт диалога.
 *
 * Сбой записи файла не роняет обработку (событие остаётся в памяти), но пишется в лог приложения.
 */
@Component
public class AuditLogger {

    private static final Logger log = LoggerFactory.getLogger(AuditLogger.class);
    private static final DateTimeFormatter TS =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC);
    private static final int MAX_IN_MEMORY = 10_000;

    private final ObjectMapper mapper;
    private final Path file;
    private final Clock clock;
    private final List<AuditEvent> events = new ArrayList<>();

    /** Путь строкой: @Value типа Path в веб-контексте Spring резолвит как ресурс сервлета и падает на «../». */
    @Autowired
    public AuditLogger(ObjectMapper mapper, @Value("${audit.file:../logs/audit.jsonl}") String file, Clock clock) {
        this(mapper, Path.of(file), clock);
    }

    public AuditLogger(ObjectMapper mapper, Path file, Clock clock) {
        this.mapper = mapper;
        this.file = file;
        this.clock = clock;
    }

    /** Событие агента (не вызов банка) в текущем AuditContext. draft может быть null. */
    public AuditEvent event(AuditType type, PaymentDraft draft, Map<String, Object> details) {
        return write(new AuditEvent(now(), AuditContext.sessionId(), AuditContext.traceId(), type,
                null, null, null, null, null,
                draft == null ? null : draft.id(), draft == null ? null : draft.hash(), details));
    }

    /** Вызов банка (пишет AuditingBankClient). */
    public AuditEvent apiCall(AuditType type, String requestId, String method, String endpoint, Integer httpStatus,
                              long latencyMs, PaymentDraft draft, Map<String, Object> details) {
        return write(new AuditEvent(now(), AuditContext.sessionId(), AuditContext.traceId(), type,
                requestId, method, endpoint, httpStatus, latencyMs,
                draft == null ? null : draft.id(), draft == null ? null : draft.hash(), details));
    }

    public synchronized List<AuditEvent> forSession(String sessionId) {
        return events.stream().filter(e -> Objects.equals(e.sessionId(), sessionId)).toList();
    }

    private String now() {
        return TS.format(clock.instant());
    }

    private synchronized AuditEvent write(AuditEvent event) {
        events.add(event);
        if (events.size() > MAX_IN_MEMORY) {
            events.remove(0);
        }
        try {
            String line = mapper.writeValueAsString(event) + "\n";
            Path parent = file.toAbsolutePath().getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.writeString(file, line, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (JsonProcessingException e) {
            log.error("Аудит: не удалось сериализовать событие {}", event.type(), e);
        } catch (IOException e) {
            log.error("Аудит: не удалось записать в {}: {}", file, e.getMessage());
        }
        return event;
    }
}
