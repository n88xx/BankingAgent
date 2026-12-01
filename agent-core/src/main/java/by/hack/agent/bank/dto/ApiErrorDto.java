package by.hack.agent.bank.dto;

/** Единый формат ошибки банка для всех кодов >= 400 (CLAUDE.md 6.3). */
public record ApiErrorDto(String timestamp, int status, String error, String message, String path) {}
