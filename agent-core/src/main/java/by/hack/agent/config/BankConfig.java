package by.hack.agent.config;

import by.hack.agent.audit.AuditLogger;
import by.hack.agent.audit.AuditingBankClient;
import by.hack.agent.bank.BankClient;
import by.hack.agent.bank.FakeBankClient;
import by.hack.agent.bank.HttpBankClient;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.client.RestClient;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;

/**
 * Выбор клиента банка по bank.mode (fake | http). Единственный бин BankClient — уже обёрнутый в
 * AuditingBankClient, поэтому любой вызов банка из агента попадает в журнал.
 */
@Configuration
public class BankConfig {

    private static final Logger log = LoggerFactory.getLogger(BankConfig.class);

    @Bean
    public Clock clock() {
        return Clock.systemUTC();
    }

    @Bean
    public BankClient bankClient(@Value("${bank.mode:fake}") String mode,
                                 @Value("${bank.url:http://localhost:5000}") String url,
                                 @Value("${bank.timeout-seconds:5}") int timeoutSeconds,
                                 @Value("${data.dir:../data}") String dataDir,
                                 ObjectMapper mapper,
                                 RestClient.Builder restClientBuilder,
                                 AuditLogger audit,
                                 Clock clock) {
        BankClient raw = switch (mode.trim().toLowerCase()) {
            case "http" -> new HttpBankClient(restClientBuilder, mapper, url, timeoutSeconds);
            case "fake" -> new FakeBankClient(mapper, requireDataDir(dataDir), clock);
            default -> throw new IllegalStateException("bank.mode должен быть fake или http, а не " + mode);
        };
        log.info("Клиент банка: bank.mode={}{}", mode, "http".equalsIgnoreCase(mode.trim()) ? " (" + url + ")" : "");
        return new AuditingBankClient(raw, audit);
    }

    /**
     * Пути относительные (../data): запуск не из agent-core/ раньше давал банк без данных и только warn.
     * Нет каталога — падаем при старте с понятным текстом. Отдельные файлы внутри могут отсутствовать
     * (данные от ML появляются постепенно), это предупреждение FakeBankClient.
     */
    private static Path requireDataDir(String dataDir) {
        Path dir = Path.of(dataDir);
        if (!Files.isDirectory(dir)) {
            throw new IllegalStateException("Каталог данных data.dir=" + dataDir + " не найден ("
                    + dir.toAbsolutePath().normalize() + "). Запускайте agent-core из папки agent-core/ "
                    + "или задайте --data.dir=<путь к data/>.");
        }
        return dir;
    }
}
