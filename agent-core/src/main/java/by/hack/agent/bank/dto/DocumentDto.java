package by.hack.agent.bank.dto;

import java.util.List;

/** Документ (GET / PATCH / sign). Поля строго по спецификации «API Документы». */
public record DocumentDto(
        long id,
        String docType,
        List<AttributeDto> attributes,
        StatusDto status,
        Long customerCreatorId,
        Long postClientCreatorId,
        String serviceType,
        boolean isFavorite) {}
