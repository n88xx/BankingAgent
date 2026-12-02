package by.hack.agent.trace;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Трасса обработки одного запроса (красная линия 3): факты с источником, допущения, пробелы и журнал шагов.
 * Из неё собираются facts/assumptions/gaps ответа и ответ на вопрос «почему?».
 *
 * Потокобезопасность не нужна: один запрос обрабатывается одним потоком.
 */
public class Trace {

    /** Факт: text — утверждение, source — откуда (эндпоинт + поле или «агент: …»). */
    public record Fact(String text, String source) {}

    /** Запись о выполненном шаге: статус и короткое пояснение (может быть null). */
    public record TraceStep(String title, String status, String detail) {}

    private final List<Fact> facts = new ArrayList<>();
    private final List<String> assumptions = new ArrayList<>();
    private final List<String> gaps = new ArrayList<>();
    private final List<TraceStep> steps = new ArrayList<>();
    /** Почему агент задал уточняющий вопрос: чего не хватало и почему без этого нельзя (для «почему спросил?»). */
    private String clarificationReason;
    /** Почему операция не выполнена: какой вызов, код, что не сделано (для «почему не получилось?»). */
    private String failureReason;

    public Trace clarification(String reason) {
        this.clarificationReason = reason;
        return this;
    }

    public String clarificationReason() {
        return clarificationReason;
    }

    public Trace failure(String reason) {
        this.failureReason = reason;
        return this;
    }

    public String failureReason() {
        return failureReason;
    }

    public Trace fact(String text, String source) {
        facts.add(new Fact(text, source));
        return this;
    }

    public Trace assumption(String text) {
        assumptions.add(text);
        return this;
    }

    public Trace gap(String text) {
        gaps.add(text);
        return this;
    }

    public void step(String title, String status, String detail) {
        steps.add(new TraceStep(title, status, detail));
    }

    public List<Fact> facts() {
        return Collections.unmodifiableList(facts);
    }

    public List<String> assumptions() {
        return Collections.unmodifiableList(assumptions);
    }

    public List<String> gaps() {
        return Collections.unmodifiableList(gaps);
    }

    public List<TraceStep> steps() {
        return Collections.unmodifiableList(steps);
    }
}
