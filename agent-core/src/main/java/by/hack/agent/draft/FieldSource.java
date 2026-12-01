package by.hack.agent.draft;

/** Откуда значение поля черновика (контракт B, fields[].source): API — из банка, AGENT — предложил агент, MISSING — нужно заполнить. */
public enum FieldSource {
    API, AGENT, MISSING
}
