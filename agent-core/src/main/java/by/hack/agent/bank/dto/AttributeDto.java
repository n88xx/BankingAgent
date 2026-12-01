package by.hack.agent.bank.dto;

/** Реквизит документа (EAV): enumName — код реквизита (CLAUDE.md 6.4), value — строка или null. */
public record AttributeDto(String enumName, String value) {}
