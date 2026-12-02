package by.hack.agent.nlu;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;
import org.springframework.web.client.RestClient;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/** Разбор через Ollama (задача 9) на локальной заглушке: нормальный ответ, мусор, не по схеме, таймаут, выключено. */
public class OllamaIntentExtractorTest {

    static final String SYSTEM = "Ты разбираешь запросы. Сегодня {{today}}. Верни JSON.";
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-01T22:30:00Z"), ZoneOffset.UTC); // в Минске уже 02.12

    @TempDir
    Path prompts;

    private final ObjectMapper mapper = Jackson2ObjectMapperBuilder.json().build();
    private HttpServer server;
    private final AtomicReference<String> lastBody = new AtomicReference<>();
    private volatile String reply;
    private volatile int status = 200;
    private volatile long delayMs;

    @BeforeEach
    void setUp() throws IOException {
        writePrompts(prompts);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/chat", ex -> {
            lastBody.set(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            try {
                Thread.sleep(delayMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            byte[] out = reply.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(status, out.length);
            ex.getResponseBody().write(out);
            ex.close();
        });
        server.start();
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    public static void writePrompts(Path dir) throws IOException {
        Files.writeString(dir.resolve("nlu_system.txt"), SYSTEM, StandardCharsets.UTF_8);
        Path schema = Path.of("../ml/prompts/nlu_schema.json");
        Files.writeString(dir.resolve("nlu_schema.json"), Files.exists(schema) ? Files.readString(schema)
                : "{\"type\":\"object\"}", StandardCharsets.UTF_8);
    }

    private OllamaIntentExtractor extractor(boolean enabled, int timeoutSeconds) {
        return new OllamaIntentExtractor(new FallbackParser(CLOCK), mapper, CLOCK, RestClient.builder(), enabled,
                "http://127.0.0.1:" + server.getAddress().getPort(), "qwen3:4b", prompts.toString(), timeoutSeconds);
    }

    /** Ответ Ollama /api/chat: content — строка JSON. */
    private String ollama(String content) throws Exception {
        return mapper.writeValueAsString(mapper.createObjectNode().put("model", "qwen3:4b").put("done", true)
                .set("message", mapper.createObjectNode().put("role", "assistant").put("content", content)));
    }

    @Test
    void validAnswerIsUsedAndRequestMatchesReferenceCurl() throws Exception {
        reply = ollama("{\"intent\":\"CREATE_PAYMENT\",\"counterparty\":\"астре\",\"amount\":\"-500\",\"purpose\":null,"
                + "\"dateFrom\":null,\"dateTo\":null,\"documentRef\":null}");
        OllamaIntentExtractor.Result r = extractor(true, 5).parse("переведи -500 астре");

        assertThat(r.parser()).isEqualTo("llm");
        assertThat(r.fallbackReason()).isNull();
        assertThat(r.request()).isEqualTo(new ParsedRequest(Intent.CREATE_PAYMENT, "астре", "-500", null, null, null, null));

        JsonNode body = mapper.readTree(lastBody.get());
        assertThat(body.get("model").asText()).isEqualTo("qwen3:4b");
        assertThat(body.get("stream").asBoolean()).isFalse();
        assertThat(body.get("think").asBoolean()).isFalse();
        assertThat(body.get("keep_alive").asText()).isEqualTo("30m");
        assertThat(body.get("options").get("temperature").asInt()).isZero();
        assertThat(body.get("options").get("num_ctx").asInt()).isEqualTo(4096);
        assertThat(body.get("format")).isEqualTo(mapper.readTree(Files.readString(prompts.resolve("nlu_schema.json"))));
        assertThat(body.get("messages").get(0).get("role").asText()).isEqualTo("system");
        assertThat(body.get("messages").get(0).get("content").asText()).isEqualTo(SYSTEM.replace("{{today}}", "2026-12-02"));
        assertThat(body.get("messages").get(1).get("role").asText()).isEqualTo("user");
        assertThat(body.get("messages").get(1).get("content").asText()).isEqualTo("переведи -500 астре");
    }

    @Test
    void garbageFallsBackToRegex() throws Exception {
        reply = ollama("Конечно! Вот ваш JSON: intent=REPEAT");
        OllamaIntentExtractor.Result r = extractor(true, 5).parse("повтори последний платёж астре");
        assertThat(r.parser()).isEqualTo("fallback");
        assertThat(r.fallbackReason()).isEqualTo("invalid_json");
        assertThat(r.request().intent()).isEqualTo(Intent.REPEAT_PAYMENT);
        assertThat(r.request().counterparty()).isEqualTo("астре");
    }

    @Test
    void answerNotMatchingSchemaFallsBack() throws Exception {
        reply = ollama("{\"intent\":\"TRANSFER\",\"counterparty\":\"астре\",\"amount\":null,\"purpose\":null,"
                + "\"dateFrom\":null,\"dateTo\":null,\"documentRef\":null}");
        assertThat(extractor(true, 5).parse("переведи 300 астре").fallbackReason()).isEqualTo("schema_mismatch");

        reply = ollama("{\"intent\":\"BALANCE\"}");
        assertThat(extractor(true, 5).parse("баланс").fallbackReason()).isEqualTo("schema_mismatch");

        reply = ollama("{\"intent\":\"BALANCE\",\"counterparty\":5,\"amount\":null,\"purpose\":null,"
                + "\"dateFrom\":null,\"dateTo\":null,\"documentRef\":null}");
        assertThat(extractor(true, 5).parse("баланс").fallbackReason()).isEqualTo("schema_mismatch");

        reply = "{\"error\":\"model not found\"}";
        assertThat(extractor(true, 5).parse("баланс").fallbackReason()).isEqualTo("invalid_json");
    }

    @Test
    void timeoutFallsBack() throws Exception {
        delayMs = 2500;
        reply = ollama("{\"intent\":\"BALANCE\",\"counterparty\":null,\"amount\":null,\"purpose\":null,"
                + "\"dateFrom\":null,\"dateTo\":null,\"documentRef\":null}");
        long start = System.nanoTime();
        OllamaIntentExtractor.Result r = extractor(true, 1).parse("какой у меня остаток?");
        assertThat((System.nanoTime() - start) / 1_000_000).isLessThan(2400);
        assertThat(r.parser()).isEqualTo("fallback");
        assertThat(r.fallbackReason()).isEqualTo("timeout");
        assertThat(r.request().intent()).isEqualTo(Intent.BALANCE);
    }

    @Test
    void httpErrorAndRefusedConnectionFallBack() throws Exception {
        status = 500;
        reply = "{\"error\":\"out of memory\"}";
        assertThat(extractor(true, 5).parse("баланс").fallbackReason()).isEqualTo("http_error");

        server.stop(0);
        OllamaIntentExtractor.Result r = extractor(true, 1).parse("баланс");
        assertThat(r.fallbackReason()).isIn("http_error", "timeout");
        assertThat(r.request().intent()).isEqualTo(Intent.BALANCE);
    }

    @Test
    void disabledNeverCallsModel() throws Exception {
        reply = ollama("{}");
        OllamaIntentExtractor.Result r = extractor(false, 5).parse("баланс");
        assertThat(r.parser()).isEqualTo("fallback");
        assertThat(r.fallbackReason()).isEqualTo("disabled");
        assertThat(lastBody.get()).isNull();
    }

    @Test
    void missingPromptsDisableLlm() throws Exception {
        Files.delete(prompts.resolve("nlu_system.txt"));
        reply = ollama("{}");
        OllamaIntentExtractor e = extractor(true, 5);
        assertThat(e.enabled()).isFalse();
        assertThat(e.parse("баланс").fallbackReason()).isEqualTo("disabled");
        assertThat(lastBody.get()).isNull();
    }
}
