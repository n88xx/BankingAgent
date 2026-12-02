package by.hack.agent.audit;

import by.hack.agent.TestBankData;
import by.hack.agent.bank.BankApiException;
import by.hack.agent.bank.BankClient.DocumentFilter;
import by.hack.agent.bank.FakeBankClient;
import by.hack.agent.draft.DraftField;
import by.hack.agent.draft.FieldSource;
import by.hack.agent.draft.PaymentDraft;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.List;

import static by.hack.agent.TestBankData.CLIENT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AuditingBankClientTest {

    @TempDir
    Path tmp;

    private final ObjectMapper mapper = Jackson2ObjectMapperBuilder.json().build();
    private Path auditFile;
    private AuditLogger audit;
    private AuditingBankClient bank;

    @BeforeEach
    void setUp() {
        TestBankData.write(tmp.resolve("data"), "24950.00");
        auditFile = tmp.resolve("logs/audit.jsonl");
        audit = new AuditLogger(mapper, auditFile, Clock.systemUTC());
        bank = new AuditingBankClient(new FakeBankClient(mapper, tmp.resolve("data")), audit);
    }

    private List<JsonNode> lines() throws Exception {
        return Files.readAllLines(auditFile, StandardCharsets.UTF_8).stream().map(l -> {
            try {
                return mapper.readTree(l);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }).toList();
    }

    @Test
    void successfulCallIsLoggedWithRequestIdAndSession() throws Exception {
        try (var scope = AuditContext.open("s-1", "t-1")) {
            bank.getDocuments(CLIENT, DocumentFilter.payments());
        }
        List<JsonNode> lines = lines();
        assertThat(lines).hasSize(1);
        JsonNode e = lines.get(0);
        assertThat(e.get("type").asText()).isEqualTo("API_CALL");
        assertThat(e.get("sessionId").asText()).isEqualTo("s-1");
        assertThat(e.get("traceId").asText()).isEqualTo("t-1");
        assertThat(e.get("requestId").asText()).matches("[0-9a-f-]{36}");
        assertThat(e.get("method").asText()).isEqualTo("GET");
        assertThat(e.get("endpoint").asText()).isEqualTo("/api/v1/clients/2000000020/documents");
        assertThat(e.get("httpStatus").asInt()).isEqualTo(200);
        assertThat(e.get("ts").asText()).matches("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}\\.\\d{3}Z");
        assertThat(e.get("details").get("count").asInt()).isEqualTo(3);
        // поля контракта C присутствуют даже при null
        assertThat(e.has("draftId")).isTrue();
        assertThat(e.get("draftId").isNull()).isTrue();
        assertThat(audit.forSession("s-1")).hasSize(1);
        assertThat(audit.forSession("other")).isEmpty();
    }

    @Test
    void bankErrorIsLoggedAsApiError() throws Exception {
        assertThatThrownBy(() -> bank.getBalance("BY00NOPE")).isInstanceOf(BankApiException.class);
        JsonNode e = lines().get(0);
        assertThat(e.get("type").asText()).isEqualTo("API_ERROR");
        assertThat(e.get("httpStatus").asInt()).isEqualTo(404);
        assertThat(e.get("details").get("message").asText()).contains("не найден");
    }

    @Test
    void writeWithoutConfirmationIsBlockedAndLogged() throws Exception {
        PaymentDraft awaiting = new PaymentDraft("d-1",
                List.of(new DraftField("COMMON_COLUMNS_AMOUNT", "Сумма", "5000.00", FieldSource.API, null)));
        assertThatThrownBy(() -> bank.createDocument(CLIENT, awaiting)).isInstanceOf(IllegalStateException.class);
        JsonNode e = lines().get(0);
        assertThat(e.get("type").asText()).isEqualTo("API_ERROR");
        assertThat(e.get("details").get("blocked").asBoolean()).isTrue();
        assertThat(e.get("draftHash").asText()).isEqualTo(awaiting.hash());
        assertThat(((FakeBankClient) bank.delegate()).getDocuments(CLIENT, DocumentFilter.payments())).hasSize(3);
    }

    @Test
    void confirmedWriteCarriesDraftIdAndHash() throws Exception {
        PaymentDraft draft = new PaymentDraft("d-2",
                List.of(new DraftField("COMMON_COLUMNS_AMOUNT", "Сумма", "5000.00", FieldSource.API, null)));
        draft.confirm();
        long id = bank.createDocument(CLIENT, draft);
        List<JsonNode> lines = lines();
        assertThat(lines).hasSize(2);

        // ревью, п.7: след в журнале ДО вызова банка, с тем же requestId
        JsonNode before = lines.get(0);
        assertThat(before.get("type").asText()).isEqualTo("API_CALL");
        assertThat(before.get("details").get("phase").asText()).isEqualTo("request");
        assertThat(before.get("httpStatus").isNull()).isTrue();

        JsonNode e = lines.get(1);
        assertThat(e.get("type").asText()).isEqualTo("API_CALL");
        assertThat(e.get("details").get("phase").asText()).isEqualTo("response");
        assertThat(e.get("requestId").asText()).isEqualTo(before.get("requestId").asText());
        assertThat(e.get("method").asText()).isEqualTo("POST");
        assertThat(e.get("httpStatus").asInt()).isEqualTo(201);
        assertThat(e.get("draftId").asText()).isEqualTo("d-2");
        assertThat(e.get("draftHash").asText()).isEqualTo(draft.hash());
        assertThat(e.get("details").get("documentId").asLong()).isEqualTo(id);
    }

    /** Ревью, п.7: журнал не пишется → изменяющий вызов не выполняется (fail closed). GET при этом работает. */
    @Test
    void writeIsRefusedWhenAuditFileIsUnavailable() throws Exception {
        Path notAFile = tmp.resolve("audit-is-a-directory");
        Files.createDirectories(notAFile);
        AuditLogger broken = new AuditLogger(mapper, notAFile, Clock.systemUTC());
        FakeBankClient fake = new FakeBankClient(mapper, tmp.resolve("data"));
        AuditingBankClient guarded = new AuditingBankClient(fake, broken);
        PaymentDraft draft = new PaymentDraft("d-3",
                List.of(new DraftField("COMMON_COLUMNS_AMOUNT", "Сумма", "5000.00", FieldSource.API, null)));
        draft.confirm();

        assertThat(guarded.getDocuments(CLIENT, DocumentFilter.payments())).hasSize(3);
        assertThatThrownBy(() -> guarded.createDocument(CLIENT, draft)).isInstanceOf(AuditUnavailableException.class);
        assertThat(fake.getDocuments(CLIENT, DocumentFilter.payments())).hasSize(3);
        // попытка записи, не попавшая в файл, не видна и в памяти (GET /api/audit не покажет несостоявшийся вызов)
        assertThat(broken.forSession(null)).extracting(e -> e.method()).containsOnly("GET");
    }
}
