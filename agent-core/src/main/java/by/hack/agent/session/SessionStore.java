package by.hack.agent.session;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Сессии в памяти процесса. Создаются только сообщением в чат; confirm / reject работают с существующей
 * сессией (find). Неактивные дольше session.ttl-minutes удаляются, если у них нет черновика, ждущего
 * подтверждения (его сначала переведёт в EXPIRED ConfirmationService).
 */
@Component
public class SessionStore {

    private static final Logger log = LoggerFactory.getLogger(SessionStore.class);

    private final Map<String, Session> sessions = new ConcurrentHashMap<>();
    private final Clock clock;
    private final Duration ttl;

    public SessionStore(Clock clock, @Value("${session.ttl-minutes:30}") long ttlMinutes) {
        this.clock = clock;
        this.ttl = Duration.ofMinutes(ttlMinutes);
    }

    public Session getOrCreate(String sessionId) {
        Session session = sessions.computeIfAbsent(sessionId, id -> new Session(id, clock.instant()));
        session.touch(clock.instant());
        return session;
    }

    public Optional<Session> find(String sessionId) {
        Optional<Session> session = Optional.ofNullable(sessions.get(sessionId));
        session.ifPresent(s -> s.touch(clock.instant()));
        return session;
    }

    public Collection<Session> all() {
        return sessions.values();
    }

    @Scheduled(fixedDelay = 60_000)
    public void evictIdle() {
        Instant threshold = clock.instant().minus(ttl);
        int before = sessions.size();
        sessions.values().removeIf(s -> {
            synchronized (s.lock()) {
                return s.lastActivity().isBefore(threshold) && s.activeDraft() == null;
            }
        });
        if (sessions.size() < before) {
            log.info("Удалено неактивных сессий: {}", before - sessions.size());
        }
    }
}
