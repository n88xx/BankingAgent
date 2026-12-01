package by.hack.agent.bank.dto;

/** Статус документа. ID статусов — CLAUDE.md 6.5 и data/statuses.json. */
public record StatusDto(int id, String name, String businessDescription, String iconName, String statusColor) {}
