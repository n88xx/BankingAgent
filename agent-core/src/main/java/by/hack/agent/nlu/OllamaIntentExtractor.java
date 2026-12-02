package by.hack.agent.nlu;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Разбор запроса локальной моделью через Ollama (контракт E, CLAUDE.md 9.1; DAY2 J1.12). Прямой HTTP через RestClient,
 * запрос один в один как в ml/README.md: model, stream=false, think=false, keep_alive="30m", format = nlu_schema.json,
 * options {temperature: 0, num_ctx: 4096}, messages = [system (nlu_system.txt, {{today}} = дата по Минску), user].
 *
 * LLM только разбирает текст. Выключена, недоступна, не уложилась в llm.timeout-seconds, вернула не JSON или JSON
 * не по схеме → FallbackParser; причина — в результате (для INTENT_PARSED.details.fallbackReason). Значения слотов
 * модель не проверяет — это делает SlotValidator, как и для регулярок. Внешних сервисов нет: только llm.base-url.
 */
@Component
public class OllamaIntentExtractor {

    private static final Logger log = LoggerFactory.getLogger(OllamaIntentExtractor.class);
    private static final ZoneId MINSK = ZoneId.of("Europe/Minsk");
    static final List<String> FIELDS = List.of("intent", "counterparty", "amount", "purpose", "dateFrom", "dateTo", "documentRef");
    private static final Set<String> INTENTS = Set.of("REPEAT_PAYMENT", "CREATE_PAYMENT", "FIND_PAYMENT", "FORECAST",
            "BALANCE", "STATUS_CHECK", "EXPLAIN", "CONFIRM", "REJECT", "UNKNOWN");

    /** Итог разбора: запрос, кто разобрал (llm | fallback) и почему откатились на регулярки (или null). */
    public record Result(ParsedRequest request, String parser, String fallbackReason) {}

    private final FallbackParser fallback;
    private final ObjectMapper mapper;
    private final Clock clock;
    private final boolean enabled;
    private final String model;
    private final RestClient http;
    private final String systemPrompt;
    private final JsonNode schema;

    public OllamaIntentExtractor(FallbackParser fallback, ObjectMapper mapper, Clock clock, RestClient.Builder builder,
                                 @Value("${llm.enabled:false}") boolean enabled,
                                 @Value("${llm.base-url:http://localhost:11434}") String baseUrl,
                                 @Value("${llm.model:qwen3:4b}") String model,
                                 @Value("${llm.prompts-dir:../ml/prompts}") String promptsDir,
                                 @Value("${llm.timeout-seconds:5}") int timeoutSeconds) {
        this.fallback = fallback;
        this.mapper = mapper;
        this.clock = clock;
        this.model = model;
        String prompt = null;
        JsonNode format = null;
        if (enabled) {
            try {
                prompt = Files.readString(Path.of(promptsDir, "nlu_system.txt"), StandardCharsets.UTF_8);
                format = mapper.readTree(Files.readString(Path.of(promptsDir, "nlu_schema.json"), StandardCharsets.UTF_8));
            } catch (IOException e) {
                log.warn("llm.enabled=true, но промпт или схема не прочитаны из {} ({}): разбор только регулярками",
                        promptsDir, e.getMessage());
            }
        }
        this.systemPrompt = prompt;
        this.schema = format;
        this.enabled = enabled && prompt != null && format != null;
        Duration timeout = Duration.ofSeconds(timeoutSeconds);
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(
                HttpClient.newBuilder().connectTimeout(timeout).build());
        factory.setReadTimeout(timeout);
        this.http = builder.clone().baseUrl(baseUrl).requestFactory(factory).build();
        log.info("Разбор запросов: {}", this.enabled ? "LLM " + model + " (" + baseUrl + "), откат на регулярки" : "только регулярки");
    }

    public boolean enabled() {
        return enabled;
    }

    public Result parse(String text) {
        if (!enabled) {
            return new Result(fallback.parse(text), "fallback", "disabled");
        }
        if (text == null || text.isBlank()) {
            return new Result(fallback.parse(text), "fallback", "error");
        }
        String reason;
        try {
            return new Result(callModel(text), "llm", null);
        } catch (ResourceAccessException e) {
            reason = isTimeout(e) ? "timeout" : "http_error";
        } catch (RestClientException e) {
            reason = "http_error";
        } catch (InvalidJson e) {
            reason = "invalid_json";
        } catch (SchemaMismatch e) {
            reason = "schema_mismatch";
        } catch (RuntimeException e) {
            reason = "error";
        }
        log.info("LLM не дала разбор ({}), использую регулярки", reason);
        return new Result(fallback.parse(text), "fallback", reason);
    }

    /** Тело запроса — один в один как эталонный curl в ml/README.md. */
    Map<String, Object> requestBody(String text) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", model);
        body.put("stream", false);
        body.put("think", false);
        body.put("keep_alive", "30m");
        body.put("options", Map.of("temperature", 0, "num_ctx", 4096));
        body.put("format", schema);
        body.put("messages", List.of(
                Map.of("role", "system", "content", systemPrompt.replace("{{today}}", LocalDate.now(clock.withZone(MINSK)).toString())),
                Map.of("role", "user", "content", text)));
        return body;
    }

    private ParsedRequest callModel(String text) {
        JsonNode response = http.post().uri("/api/chat").body(requestBody(text)).retrieve().body(JsonNode.class);
        if (response == null || !response.path("message").path("content").isTextual()) {
            throw new InvalidJson();
        }
        JsonNode content;
        try {
            content = mapper.readTree(response.path("message").path("content").asText());
        } catch (JsonProcessingException e) {
            throw new InvalidJson();
        }
        return toRequest(content);
    }

    /** Проверка по nlu_schema.json: объект ровно с семью полями, intent из списка, остальные — строка или null. */
    static ParsedRequest toRequest(JsonNode content) {
        if (content == null || !content.isObject() || content.size() != FIELDS.size()) {
            throw new SchemaMismatch();
        }
        for (String field : FIELDS) {
            JsonNode v = content.get(field);
            if (v == null || !(v.isTextual() || (v.isNull() && !"intent".equals(field)))) {
                throw new SchemaMismatch();
            }
        }
        if (!INTENTS.contains(content.get("intent").asText())) {
            throw new SchemaMismatch();
        }
        return new ParsedRequest(Intent.from(content.get("intent").asText()), text(content, "counterparty"),
                text(content, "amount"), text(content, "purpose"), text(content, "dateFrom"), text(content, "dateTo"),
                text(content, "documentRef"));
    }

    private static String text(JsonNode node, String field) {
        JsonNode v = node.get(field);
        if (v == null || v.isNull()) {
            return null;
        }
        String s = v.asText().strip();
        return s.isEmpty() || "null".equalsIgnoreCase(s) ? null : s;
    }

    private static boolean isTimeout(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof HttpTimeoutException || t instanceof java.net.SocketTimeoutException) {
                return true;
            }
        }
        return false;
    }

    static final class InvalidJson extends RuntimeException {
    }

    static final class SchemaMismatch extends RuntimeException {
    }
}
