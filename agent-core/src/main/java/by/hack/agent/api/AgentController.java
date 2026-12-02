package by.hack.agent.api;

import by.hack.agent.audit.AuditEvent;
import by.hack.agent.audit.AuditLogger;
import by.hack.agent.response.AgentResponse;
import by.hack.agent.response.ResponseComposer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.TypeMismatchException;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.ErrorResponse;

import java.util.List;
import java.util.regex.Pattern;

/**
 * REST для UI, контракт B (CLAUDE.md 7). Все POST возвращают AgentResponse.
 * 400 — битый запрос (sessionId не UUID, hash не 64 hex, draftId не «d-» + 8 hex), 413 — тело больше 16 КБ
 * (RequestSizeLimitFilter), 404 — нет такого черновика, 409 — хеш не совпал или черновик
 * не ждёт подтверждения. Ошибки самого агента — HTTP 200 и kind=ERROR, без стектрейса.
 */
@RestController
@RequestMapping("/api")
public class AgentController {

    private static final Logger log = LoggerFactory.getLogger(AgentController.class);
    /** sessionId — UUID из crypto.randomUUID() в UI; произвольные строки не принимаем. */
    private static final Pattern UUID_FORMAT =
            Pattern.compile("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");
    /** hash черновика — SHA-256 hex (контракт D). */
    private static final Pattern HASH_FORMAT = Pattern.compile("[0-9a-fA-F]{64}");
    /** id черновика в формате DraftBuilder: «d-» + 8 hex. */
    private static final Pattern DRAFT_ID_FORMAT = Pattern.compile("d-[0-9a-f]{8}");
    static final int MAX_TEXT_LENGTH = 1000;

    public record ChatRequest(String sessionId, String text) {}

    public record ConfirmRequest(String sessionId, String hash) {}

    public record RejectRequest(String sessionId) {}

    private final AgentService agent;
    private final AuditLogger audit;
    private final ResponseComposer composer;

    public AgentController(AgentService agent, AuditLogger audit, ResponseComposer composer) {
        this.agent = agent;
        this.audit = audit;
        this.composer = composer;
    }

    @PostMapping("/chat")
    public ResponseEntity<AgentResponse> chat(@RequestBody ChatRequest request) {
        if (!isUuid(request.sessionId())) {
            return badRequest("sessionId должен быть UUID.");
        }
        if (request.text() != null && request.text().length() > MAX_TEXT_LENGTH) {
            return badRequest(request.sessionId(), "Сообщение слишком длинное: максимум " + MAX_TEXT_LENGTH
                    + " символов. Запрос не обработан.");
        }
        return toEntity(agent.chat(request.sessionId(), request.text() == null ? "" : request.text()));
    }

    @PostMapping("/drafts/{draftId}/confirm")
    public ResponseEntity<AgentResponse> confirm(@PathVariable String draftId, @RequestBody ConfirmRequest request) {
        if (!isDraftId(draftId)) {
            return badRequest(request.sessionId(), "Некорректный id черновика.");
        }
        if (!isUuid(request.sessionId()) || !matches(HASH_FORMAT, request.hash())) {
            return badRequest(request.sessionId(),
                    "Для подтверждения нужны sessionId (UUID) и hash черновика (64 шестнадцатеричных символа).");
        }
        return toEntity(agent.confirm(request.sessionId(), draftId, request.hash()));
    }

    @PostMapping("/drafts/{draftId}/reject")
    public ResponseEntity<AgentResponse> reject(@PathVariable String draftId, @RequestBody RejectRequest request) {
        if (!isDraftId(draftId)) {
            return badRequest(request.sessionId(), "Некорректный id черновика.");
        }
        if (!isUuid(request.sessionId())) {
            return badRequest("sessionId должен быть UUID.");
        }
        return toEntity(agent.reject(request.sessionId(), draftId));
    }

    @GetMapping("/audit")
    public ResponseEntity<List<AuditEvent>> audit(@RequestParam String sessionId) {
        if (!isUuid(sessionId)) {
            return ResponseEntity.badRequest().build();
        }
        return ResponseEntity.ok(audit.forSession(sessionId));
    }

    @ExceptionHandler({HttpMessageNotReadableException.class, MissingServletRequestParameterException.class})
    public ResponseEntity<AgentResponse> malformed(Exception e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof RequestSizeLimitFilter.PayloadTooLargeException) {
                return ResponseEntity.status(413).body(composer.badRequest(RequestSizeLimitFilter.TOO_LARGE_MESSAGE));
            }
        }
        return badRequest("Некорректный запрос: " + (e instanceof MissingServletRequestParameterException m
                ? "нет параметра " + m.getParameterName() : "тело не является корректным JSON") + ".");
    }

    /**
     * Ошибки разбора запроса Spring (неверный Content-Type, метод, типы параметров) — это битый запрос от UI,
     * у них свой 4xx-код (контракт B). HTTP 200 + kind=ERROR — только для ошибок самого агента.
     */
    @ExceptionHandler(Exception.class)
    public ResponseEntity<AgentResponse> unexpected(Exception e) {
        if (e instanceof ErrorResponse er && er.getStatusCode().is4xxClientError()) {
            return ResponseEntity.status(er.getStatusCode()).body(composer.badRequest("Некорректный запрос."));
        }
        if (e instanceof TypeMismatchException) {
            return badRequest("Некорректный запрос: неверный тип параметра.");
        }
        log.error("Необработанная ошибка API", e);
        // сессия и момент сбоя здесь неизвестны: ошибка могла случиться и после записи в банк (например, при
        // сериализации ответа или Error, обёрнутый Spring) — поэтому не утверждаем «в банк ничего не отправлено»
        return ResponseEntity.ok(composer.internalErrorUnknownState());
    }

    private static boolean isUuid(String s) {
        return s != null && UUID_FORMAT.matcher(s).matches();
    }

    private ResponseEntity<AgentResponse> toEntity(AgentService.Reply reply) {
        return ResponseEntity.status(reply.httpStatus()).body(reply.body());
    }

    private ResponseEntity<AgentResponse> badRequest(String message) {
        return ResponseEntity.badRequest().body(composer.badRequest(message));
    }

    /**
     * 400 при известном и валидном sessionId: ответ несёт висящий черновик сессии (если он есть), иначе UI
     * по последнему ответу уберёт карточку и кнопку подтверждения (R3).
     */
    private ResponseEntity<AgentResponse> badRequest(String sessionId, String message) {
        if (!isUuid(sessionId)) {
            return badRequest(message);
        }
        return toEntity(agent.badRequest(sessionId, message));
    }

    private static boolean isDraftId(String s) {
        return matches(DRAFT_ID_FORMAT, s);
    }

    private static boolean matches(Pattern p, String s) {
        return s != null && p.matcher(s).matches();
    }
}
