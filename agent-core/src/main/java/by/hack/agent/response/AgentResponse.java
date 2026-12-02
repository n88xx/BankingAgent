package by.hack.agent.response;

import by.hack.agent.draft.DraftField;
import by.hack.agent.execution.StepView;

import java.util.List;

/** Ответ UI (контракт B, CLAUDE.md 7). Списки никогда не null; draft — null, если черновика нет. */
public record AgentResponse(
        String reply,
        Kind kind,
        List<StepView> plan,
        DraftView draft,
        List<FactView> facts,
        List<String> assumptions,
        List<String> gaps,
        List<String> suggestions) {

    public enum Kind { ANSWER, CLARIFICATION, DRAFT, RESULT, ERROR }

    /** expiresAt — ISO-8601 UTC или null. */
    public record DraftView(String id, String hash, String state, String expiresAt, List<DraftField> fields) {}

    public record FactView(String text, String source) {}

    public static AgentResponse simple(Kind kind, String reply, List<String> suggestions) {
        return new AgentResponse(reply, kind, List.of(), null, List.of(), List.of(), List.of(), List.copyOf(suggestions));
    }
}
