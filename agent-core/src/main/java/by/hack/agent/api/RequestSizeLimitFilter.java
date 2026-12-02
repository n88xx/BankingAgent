package by.hack.agent.api;

import by.hack.agent.response.ResponseComposer;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;

/**
 * Ограничение размера тела запросов к /api/** (MAX_BYTES = 16 КБ; самое большое легальное тело — сообщение
 * в чат до 1000 символов). Content-Length больше лимита → 413 с AgentResponse (kind=ERROR) без чтения тела.
 * Тело без Content-Length (chunked) читается через обёртку: попытка прочитать больше лимита бросает
 * {@link PayloadTooLargeException}, её AgentController превращает в 413.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
public class RequestSizeLimitFilter extends OncePerRequestFilter {

    static final int MAX_BYTES = 16 * 1024;
    static final String TOO_LARGE_MESSAGE = "Запрос слишком большой: максимум 16 КБ. Запрос не обработан, "
            + "в банк ничего не отправлено. Сократите сообщение и повторите.";

    /** Тело запроса превысило лимит при чтении. IOException — чтобы пройти через конвертер сообщений Spring. */
    public static class PayloadTooLargeException extends IOException {
        public PayloadTooLargeException() {
            super("Тело запроса больше " + MAX_BYTES + " байт");
        }
    }

    private final ObjectMapper mapper;
    private final ResponseComposer composer;

    public RequestSizeLimitFilter(ObjectMapper mapper, ResponseComposer composer) {
        this.mapper = mapper;
        this.composer = composer;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI().substring(request.getContextPath().length());
        return !path.startsWith("/api/");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (request.getContentLengthLong() > MAX_BYTES) {
            response.setStatus(HttpServletResponse.SC_REQUEST_ENTITY_TOO_LARGE);
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);
            response.setCharacterEncoding(StandardCharsets.UTF_8.name());
            mapper.writeValue(response.getOutputStream(), composer.badRequest(TOO_LARGE_MESSAGE));
            return;
        }
        chain.doFilter(new LimitedRequest(request), response);
    }

    /** Запрос, тело которого нельзя прочитать дальше MAX_BYTES. */
    private static final class LimitedRequest extends HttpServletRequestWrapper {

        private ServletInputStream stream;

        LimitedRequest(HttpServletRequest request) {
            super(request);
        }

        @Override
        public synchronized ServletInputStream getInputStream() throws IOException {
            if (stream == null) {
                stream = new LimitedInputStream(super.getInputStream());
            }
            return stream;
        }

        @Override
        public BufferedReader getReader() throws IOException {
            String enc = getCharacterEncoding();
            Charset charset = enc == null ? StandardCharsets.UTF_8 : Charset.forName(enc);
            return new BufferedReader(new InputStreamReader(getInputStream(), charset));
        }
    }

    private static final class LimitedInputStream extends ServletInputStream {

        private final ServletInputStream delegate;
        private long read;

        LimitedInputStream(ServletInputStream delegate) {
            this.delegate = delegate;
        }

        @Override
        public int read() throws IOException {
            int b = delegate.read();
            if (b >= 0) {
                count(1);
            }
            return b;
        }

        @Override
        public int read(byte[] buf, int off, int len) throws IOException {
            int n = delegate.read(buf, off, len);
            if (n > 0) {
                count(n);
            }
            return n;
        }

        private void count(int n) throws PayloadTooLargeException {
            read += n;
            if (read > MAX_BYTES) {
                throw new PayloadTooLargeException();
            }
        }

        @Override
        public boolean isFinished() {
            return delegate.isFinished();
        }

        @Override
        public boolean isReady() {
            return delegate.isReady();
        }

        @Override
        public void setReadListener(ReadListener listener) {
            delegate.setReadListener(listener);
        }
    }
}
