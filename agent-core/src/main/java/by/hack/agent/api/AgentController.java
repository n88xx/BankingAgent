package by.hack.agent.api;

import by.hack.agent.audit.AuditEvent;
import by.hack.agent.audit.AuditLogger;
import by.hack.agent.response.AgentResponse;
import by.hack.agent.response.ResponseComposer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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

import java.util.List;

/**
 * REST для UI, контракт B (CLAUDE.md 7). Все POST возвращают AgentResponse.
 * 400 — битый запрос (нет sessionId / hash), 404 — нет такого черновика, 409 — хеш не совпал или черновик
 * не ждёт подтверждения. Ошибки самого агента — HTTP 200 и kind=ERROR, без стектрейса.
 */
@RestController
@RequestMapping("/api")
public class AgentController {

    private static final Logger log = LoggerFactory.getLogger(AgentController.class);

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
        if (isBlank(request.sessionId())) {
            return badRequest("Не передан sessionId.");
        }
        return toEntity(agent.chat(request.sessionId(), request.text() == null ? "" : request.text()));
    }

    @PostMapping("/drafts/{draftId}/confirm")
    public ResponseEntity<AgentResponse> confirm(@PathVariable String draftId, @RequestBody ConfirmRequest request) {
        if (isBlank(request.sessionId()) || isBlank(request.hash())) {
            return badRequest("Для подтверждения нужны sessionId и hash черновика.");
        }
        return toEntity(agent.confirm(request.sessionId(), draftId, request.hash()));
    }

    @PostMapping("/drafts/{draftId}/reject")
    public ResponseEntity<AgentResponse> reject(@PathVariable String draftId, @RequestBody RejectRequest request) {
        if (isBlank(request.sessionId())) {
            return badRequest("Не передан sessionId.");
        }
        return toEntity(agent.reject(request.sessionId(), draftId));
    }

    @GetMapping("/audit")
    public List<AuditEvent> audit(@RequestParam String sessionId) {
        return audit.forSession(sessionId);
    }

    @ExceptionHandler({HttpMessageNotReadableException.class, MissingServletRequestParameterException.class})
    public ResponseEntity<AgentResponse> malformed(Exception e) {
        return badRequest("Некорректный запрос: " + (e instanceof MissingServletRequestParameterException m
                ? "нет параметра " + m.getParameterName() : "тело не является корректным JSON") + ".");
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<AgentResponse> unexpected(Exception e) {
        log.error("Необработанная ошибка API", e);
        return ResponseEntity.ok(composer.internalError());
    }

    private ResponseEntity<AgentResponse> toEntity(AgentService.Reply reply) {
        return ResponseEntity.status(reply.httpStatus()).body(reply.body());
    }

    private ResponseEntity<AgentResponse> badRequest(String message) {
        return ResponseEntity.badRequest().body(composer.badRequest(message));
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }
}
