package by.hack.agent;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;

/**
 * Контекст на реальном Tomcat с настройками из application.yml (data.dir=../data, audit.file=../logs/...).
 * Ловит ошибки, которых не видно в MockMvc: например, @Value типа Path с «../» в веб-контексте.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "audit.file=target/test-audit.jsonl")
class AgentCoreApplicationTests {

    @Test
    void contextLoads() {
    }
}
