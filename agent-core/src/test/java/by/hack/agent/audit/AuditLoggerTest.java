package by.hack.agent.audit;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AuditLoggerTest {

    @TempDir
    Path tmp;

    private final ObjectMapper mapper = Jackson2ObjectMapperBuilder.json().build();

    /** Путь, в который нельзя писать: это каталог, а не файл. */
    private AuditLogger brokenLogger() throws Exception {
        Path dir = tmp.resolve("audit-is-a-directory");
        Files.createDirectories(dir);
        return new AuditLogger(mapper, dir, Clock.systemUTC());
    }

    @Test
    void strictEventNotWrittenToFileIsNotInMemory() throws Exception {
        AuditLogger audit = brokenLogger();
        try (var scope = AuditContext.open("s-strict", "t-1")) {
            assertThatThrownBy(() -> audit.eventStrict(AuditType.CONFIRMATION_GRANTED, null, Map.of("channel", "button")))
                    .isInstanceOf(AuditUnavailableException.class);
            assertThatThrownBy(() -> audit.apiCallStrict(AuditType.API_CALL, "rid-1", "POST", "/api/v1/x", null,
                    Map.of("phase", "request")))
                    .isInstanceOf(AuditUnavailableException.class);
        }
        assertThat(audit.forSession("s-strict")).isEmpty();
    }

    @Test
    void nonStrictEventStaysInMemoryWhenFileFails() throws Exception {
        AuditLogger audit = brokenLogger();
        try (var scope = AuditContext.open("s-lenient", "t-1")) {
            audit.event(AuditType.USER_MESSAGE, null, Map.of("chars", 3));
        }
        assertThat(audit.forSession("s-lenient")).singleElement()
                .extracting(AuditEvent::type).isEqualTo(AuditType.USER_MESSAGE);
    }

    @Test
    void strictEventWrittenToFileIsInMemory() throws Exception {
        Path file = tmp.resolve("logs/audit.jsonl");
        AuditLogger audit = new AuditLogger(mapper, file, Clock.systemUTC());
        try (var scope = AuditContext.open("s-ok", "t-1")) {
            audit.eventStrict(AuditType.CONFIRMATION_GRANTED, null, Map.of("channel", "chat"));
        }
        assertThat(audit.forSession("s-ok")).hasSize(1);
        assertThat(Files.readString(file)).contains("CONFIRMATION_GRANTED").contains("s-ok");
    }
}
