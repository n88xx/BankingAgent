package by.hack.mockbank.api;

import by.hack.mockbank.error.ApiErrors;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

/** X-Request-ID обязателен для /api/** (CLAUDE.md 6.2): нет или не UUID → 400 в формате ошибки банка. */
@Component
public class RequestIdInterceptor implements HandlerInterceptor {

    private static final Logger log = LoggerFactory.getLogger(RequestIdInterceptor.class);
    public static final String HEADER = "X-Request-ID";

    private final ObjectMapper mapper;

    public RequestIdInterceptor(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    @Override
    public boolean preHandle(HttpServletRequest req, HttpServletResponse res, Object handler) throws Exception {
        String id = req.getHeader(HEADER);
        String problem = null;
        if (id == null || id.isBlank()) {
            problem = "Не передан обязательный заголовок " + HEADER;
        } else {
            try {
                UUID.fromString(id.strip());
            } catch (IllegalArgumentException e) {
                problem = "Заголовок " + HEADER + " должен быть UUID";
            }
        }
        if (problem != null) {
            var body = ApiErrors.body(400, problem, req.getRequestURI()).getBody();
            res.setStatus(400);
            res.setContentType("application/json");
            res.setCharacterEncoding(StandardCharsets.UTF_8.name());
            res.getWriter().write(mapper.writeValueAsString(body));
            log.info("{} {} → 400 ({})", req.getMethod(), req.getRequestURI(), problem);
            return false;
        }
        res.setHeader(HEADER, id.strip());
        log.info("{} {}{} [{}]", req.getMethod(), req.getRequestURI(),
                req.getQueryString() == null ? "" : "?" + req.getQueryString(), id.strip());
        return true;
    }
}
