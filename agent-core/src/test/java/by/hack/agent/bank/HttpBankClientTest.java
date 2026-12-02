package by.hack.agent.bank;

import by.hack.agent.bank.BankClient.DocumentFilter;
import by.hack.agent.bank.dto.DocumentDto;
import by.hack.agent.draft.DraftField;
import by.hack.agent.draft.FieldSource;
import by.hack.agent.draft.PaymentDraft;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;
import org.springframework.web.client.RestClient;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** HttpBankClient против настоящего HTTP-сервера (JDK HttpServer), без mock-bank. */
class HttpBankClientTest {

    record Received(String method, String uri, String requestId, String authorization, String body) {}

    private static final String DOC_JSON = """
            { "id": 777, "docType": "PAYDOCBY", "isFavorite": false,
              "status": { "id": %d, "name": "%s" },
              "attributes": [ { "enumName": "COMMON_COLUMNS_AMOUNT", "value": "5000.00" } ] }
            """;

    private final ObjectMapper mapper = Jackson2ObjectMapperBuilder.json().build();
    private final List<Received> received = new CopyOnWriteArrayList<>();
    private final Map<String, String[]> routes = new ConcurrentHashMap<>(); // "METHOD path" → {status, body}
    private HttpServer server;
    private HttpBankClient client;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::handle);
        server.start();
        client = new HttpBankClient(RestClient.builder(), mapper,
                "http://127.0.0.1:" + server.getAddress().getPort(), 1);
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private void handle(HttpExchange ex) throws IOException {
        String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        String uri = URLDecoder.decode(ex.getRequestURI().toString(), StandardCharsets.UTF_8);
        received.add(new Received(ex.getRequestMethod(), uri,
                ex.getRequestHeaders().getFirst("X-Request-ID"), ex.getRequestHeaders().getFirst("Authorization"), body));
        String path = ex.getRequestURI().getPath();
        if (path.endsWith("/slow/balance")) {
            try {
                Thread.sleep(2500);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }
        String[] route = routes.getOrDefault(ex.getRequestMethod() + " " + path, new String[]{"404",
                "{\"timestamp\":\"2026-12-01T00:00:00Z\",\"status\":404,\"error\":\"Not Found\","
                        + "\"message\":\"Счёт не найден\",\"path\":\"" + path + "\"}"});
        byte[] bytes = route[1].getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json");
        if (route.length > 2) {
            ex.getResponseHeaders().add("Location", route[2]);
        }
        ex.sendResponseHeaders(Integer.parseInt(route[0]), bytes.length);
        ex.getResponseBody().write(bytes);
        ex.close();
    }

    private static PaymentDraft confirmedDraft() {
        PaymentDraft d = new PaymentDraft("d-1", List.of(
                new DraftField("COMMON_COLUMNS_AMOUNT", "Сумма", "5000.00", FieldSource.API, null),
                new DraftField("PAYMENT_PURPOSE", "Назначение", null, FieldSource.MISSING, "Нужно заполнить")),
                30700047L);
        d.confirm();
        return d;
    }

    @Test
    void getRequestsSendHeadersAndQuery() {
        routes.put("GET /api/v1/clients/2000000020/counterparties", new String[]{"200", """
                [ { "counterparty_id": "cp-1", "name": "ООО АСТРА", "unp": "191111111",
                    "account": "BY20", "bank": "Банк", "bic": "BPSBBY2X" } ]"""});
        routes.put("GET /api/v1/clients/2000000020/documents", new String[]{"200", "[]"});

        RequestIdHolder.set("rid-123");
        try {
            assertThat(client.getCounterparties(2000000020L, null, "астра"))
                    .singleElement().extracting(c -> c.counterpartyId()).isEqualTo("cp-1");
        } finally {
            RequestIdHolder.clear();
        }
        assertThat(client.getDocuments(2000000020L, new DocumentFilter("PAYDOCBY", null,
                LocalDate.of(2026, 11, 1), null, null, 100, 0))).isEmpty();

        Received first = received.get(0);
        assertThat(first.uri()).isEqualTo("/api/v1/clients/2000000020/counterparties?name=астра");
        assertThat(first.requestId()).isEqualTo("rid-123");
        assertThat(first.authorization()).isEqualTo("Bearer demo-token");
        assertThat(received.get(1).uri())
                .isEqualTo("/api/v1/clients/2000000020/documents?docType=PAYDOCBY&dateFrom=2026-11-01&limit=100&offset=0");
        assertThat(received.get(1).requestId()).isNotBlank(); // без декоратора — свой UUID
    }

    @Test
    void errorBodyBecomesBankApiException() {
        assertThatThrownBy(() -> client.getBalance("BY00NOPE"))
                .isInstanceOf(BankApiException.class)
                .hasMessage("Счёт не найден")
                .extracting(e -> ((BankApiException) e).status()).isEqualTo(404);
    }

    @Test
    void timeoutBecomesStatusZero() {
        assertThatThrownBy(() -> client.getBalance("slow"))
                .isInstanceOf(BankApiException.class)
                .hasMessageContaining("не ответил")
                .extracting(e -> ((BankApiException) e).status()).isEqualTo(0);
    }

    @Test
    void createPatchSignSendContractBodies() throws Exception {
        routes.put("POST /api/v1/clients/2000000020/documents",
                new String[]{"201", "{\"id\":777}", "/api/v1/clients/2000000020/documents/777"});
        routes.put("PATCH /api/v1/clients/2000000020/documents/777", new String[]{"200", DOC_JSON.formatted(17010, "Готов к подписанию")});
        routes.put("POST /api/v1/clients/2000000020/documents/777/sign", new String[]{"200", DOC_JSON.formatted(17020, "Принят банком")});
        PaymentDraft draft = confirmedDraft();

        assertThat(client.createDocument(2000000020L, draft)).isEqualTo(777L);
        assertThat(client.patchDocument(2000000020L, 777L, draft).status().id()).isEqualTo(17010);
        DocumentDto signed = client.sign(2000000020L, 777L, draft);
        assertThat(signed.status().name()).isEqualTo("Принят банком");

        JsonNode create = mapper.readTree(received.get(0).body());
        assertThat(create.get("docType").asText()).isEqualTo("PAYDOCBY");
        assertThat(create.get("serviceType").asText()).isEqualTo("MOBILE_CLIENT");
        assertThat(create.get("customerCreatorId").asLong()).isEqualTo(30700047L);

        assertThat(received.get(1).method()).isEqualTo("PATCH");
        JsonNode patch = mapper.readTree(received.get(1).body());
        assertThat(patch.get("attributes")).hasSize(1); // поле без значения не отправляется
        assertThat(patch.get("attributes").get(0).get("enumName").asText()).isEqualTo("COMMON_COLUMNS_AMOUNT");

        JsonNode sign = mapper.readTree(received.get(2).body());
        assertThat(sign.get("signType").asText()).isEqualTo("GOS_ECP");
        assertThat(sign.get("signature").asText()).isEqualTo(draft.hash());
    }

    private static final String CREATE = "POST /api/v1/clients/2000000020/documents";

    private void assertCreateUnknown() {
        assertThatThrownBy(() -> client.createDocument(2000000020L, confirmedDraft()))
                .isInstanceOf(BankApiException.class)
                .extracting(e -> ((BankApiException) e).status()).isEqualTo(0);
    }

    @Test
    void createWithUnparsableLocationIsUnknownResult() {
        routes.put(CREATE, new String[]{"201", "{}", "/api/v1/clients/2000000020/documents/abc"});
        assertCreateUnknown();
    }

    @Test
    void createWithoutIdAndLocationIsUnknownResult() {
        routes.put(CREATE, new String[]{"201", "{}"});
        assertCreateUnknown();
    }

    @Test
    void createWithZeroBodyIdFallsBackToLocation() {
        routes.put(CREATE, new String[]{"201", "{\"id\":0}", "/api/v1/clients/2000000020/documents/777"});
        assertThat(client.createDocument(2000000020L, confirmedDraft())).isEqualTo(777L);
    }

    @Test
    void createWithZeroIdEverywhereIsUnknownResult() {
        routes.put(CREATE, new String[]{"201", "{\"id\":0}", "/api/v1/clients/2000000020/documents/0"});
        assertCreateUnknown();
    }

    @Test
    void nonJsonErrorBodyBecomesGenericMessage() {
        routes.put(CREATE, new String[]{"500", "oops"});
        assertThatThrownBy(() -> client.createDocument(2000000020L, confirmedDraft()))
                .isInstanceOf(BankApiException.class)
                .hasMessage("HTTP 500")
                .extracting(e -> ((BankApiException) e).status()).isEqualTo(500);
    }

    @Test
    void writesWithoutConfirmationNeverReachServer() {
        PaymentDraft awaiting = new PaymentDraft("d-2", List.of(
                new DraftField("COMMON_COLUMNS_AMOUNT", "Сумма", "5000.00", FieldSource.API, null)));
        assertThatThrownBy(() -> client.createDocument(2000000020L, awaiting)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> client.patchDocument(2000000020L, 777L, awaiting)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> client.sign(2000000020L, 777L, awaiting)).isInstanceOf(IllegalStateException.class);
        assertThat(received).isEmpty();
    }
}
