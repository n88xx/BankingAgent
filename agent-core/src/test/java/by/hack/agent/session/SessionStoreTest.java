package by.hack.agent.session;

import by.hack.agent.draft.PaymentDraft;
import by.hack.agent.execution.ExecutionContext;
import by.hack.agent.execution.ExecutionOutcome;
import by.hack.agent.execution.Executor;
import by.hack.agent.execution.Plan;
import by.hack.agent.execution.Step;
import by.hack.agent.execution.StepResult;
import by.hack.agent.nlu.Intent;
import by.hack.agent.nlu.ParsedRequest;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class SessionStoreTest {

    static class MutableClock extends Clock {
        private volatile Instant now = Instant.parse("2026-12-01T12:00:00Z");

        void advance(Duration d) {
            now = now.plus(d);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return Clock.fixed(now, zone);
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    private final MutableClock clock = new MutableClock();
    private final SessionStore store = new SessionStore(clock, 30);

    private static ExecutionContext waitingContext() {
        ExecutionContext ctx = new ExecutionContext(1L, ParsedRequest.of(Intent.REPEAT_PAYMENT), LocalDate.of(2026, 12, 1));
        Plan plan = new Plan(Intent.REPEAT_PAYMENT, List.of(
                new Step("draft", c -> {
                    c.setDraft(new PaymentDraft("d-00000001", List.of()));
                    return StepResult.ok();
                }),
                new Step("wait", c -> StepResult.waitConfirm()),
                new Step("write", c -> StepResult.ok())));
        assertThat(new Executor().run(plan, ctx)).isEqualTo(ExecutionOutcome.WAITING_CONFIRMATION);
        return ctx;
    }

    @Test
    void idleSessionIsEvictedAfterTtl() {
        store.getOrCreate("s-1");
        clock.advance(Duration.ofMinutes(29));
        store.evictIdle();
        assertThat(store.find("s-1")).isPresent(); // find продлевает активность

        clock.advance(Duration.ofMinutes(31));
        store.evictIdle();
        assertThat(store.find("s-1")).isEmpty();
    }

    @Test
    void sessionWithActiveDraftIsKept() {
        Session s = store.getOrCreate("s-2");
        s.setContext(waitingContext());
        assertThat(s.activeDraft()).isNotNull();

        clock.advance(Duration.ofHours(2));
        store.evictIdle();
        assertThat(store.all()).contains(s);
    }

    @Test
    void newSessionIsNotEvictedAtCreationInstant() {
        clock.advance(Duration.ofDays(365)); // далеко от EPOCH: lastActivity = EPOCH раньше бы удалил сессию
        Session s = new Session("s-3", clock.instant());
        assertThat(s.lastActivity()).isEqualTo(clock.instant());

        Session created = store.getOrCreate("s-3");
        store.evictIdle();
        assertThat(store.all()).contains(created);
    }
}
