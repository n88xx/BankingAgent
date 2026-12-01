package by.hack.agent.session;

import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/** Сессии в памяти процесса (прототип: без вытеснения и персистентности). */
@Component
public class SessionStore {

    private final Map<String, Session> sessions = new ConcurrentHashMap<>();

    public Session getOrCreate(String sessionId) {
        return sessions.computeIfAbsent(sessionId, Session::new);
    }

    public Optional<Session> find(String sessionId) {
        return Optional.ofNullable(sessions.get(sessionId));
    }

    public Collection<Session> all() {
        return sessions.values();
    }
}
