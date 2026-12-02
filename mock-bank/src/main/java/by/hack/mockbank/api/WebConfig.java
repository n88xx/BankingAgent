package by.hack.mockbank.api;

import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@Configuration
public class WebConfig implements WebMvcConfigurer {

    private final RequestIdInterceptor requestId;

    public WebConfig(RequestIdInterceptor requestId) {
        this.requestId = requestId;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(requestId).addPathPatterns("/api/**");
    }

    /** Демо-панель сбоев в UI (agent-core, порт 8080) ходит в /admin/** напрямую. */
    @Override
    public void addCorsMappings(CorsRegistry registry) {
        registry.addMapping("/admin/**")
                .allowedOrigins("http://localhost:8080", "http://127.0.0.1:8080")
                .allowedMethods("GET", "POST");
    }
}
