package by.hack.mockbank.error;

import by.hack.mockbank.dto.ApiErrorDto;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import java.time.Instant;
import java.time.temporal.ChronoUnit;

/** Единый формат ошибки для всех кодов >= 400 (CLAUDE.md 6.3). Стектрейс наружу не отдаётся. */
@RestControllerAdvice
public class ApiErrors {

    private static final Logger log = LoggerFactory.getLogger(ApiErrors.class);

    public static ResponseEntity<ApiErrorDto> body(int status, String message, String path) {
        HttpStatus http = HttpStatus.resolve(status);
        ApiErrorDto dto = new ApiErrorDto(Instant.now().truncatedTo(ChronoUnit.SECONDS).toString(), status,
                http == null ? "Error" : http.getReasonPhrase(), message, path);
        return ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON).body(dto);
    }

    @ExceptionHandler(BankException.class)
    ResponseEntity<ApiErrorDto> bank(BankException e, HttpServletRequest req) {
        return body(e.status(), e.getMessage(), req.getRequestURI());
    }

    @ExceptionHandler(MissingRequestHeaderException.class)
    ResponseEntity<ApiErrorDto> header(MissingRequestHeaderException e, HttpServletRequest req) {
        return body(400, "Не передан обязательный заголовок " + e.getHeaderName(), req.getRequestURI());
    }

    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    ResponseEntity<ApiErrorDto> type(MethodArgumentTypeMismatchException e, HttpServletRequest req) {
        return body(400, "Некорректное значение параметра " + e.getName() + ": " + e.getValue(), req.getRequestURI());
    }

    @ExceptionHandler({HttpMessageNotReadableException.class, HttpMediaTypeNotSupportedException.class})
    ResponseEntity<ApiErrorDto> unreadable(Exception e, HttpServletRequest req) {
        return body(400, "Некорректное тело запроса (ожидается JSON)", req.getRequestURI());
    }

    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    ResponseEntity<ApiErrorDto> method(HttpRequestMethodNotSupportedException e, HttpServletRequest req) {
        return body(405, "Метод " + e.getMethod() + " не поддерживается", req.getRequestURI());
    }

    @ExceptionHandler(NoResourceFoundException.class)
    ResponseEntity<ApiErrorDto> noResource(NoResourceFoundException e, HttpServletRequest req) {
        return body(404, "Ресурс не найден", req.getRequestURI());
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<ApiErrorDto> other(Exception e, HttpServletRequest req) {
        log.error("Внутренняя ошибка mock-bank на {}", req.getRequestURI(), e);
        return body(500, "Внутренняя ошибка АБС", req.getRequestURI());
    }
}
