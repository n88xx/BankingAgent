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
        boolean isFavorite) {

    /** Значение реквизита по enumName или null (метод с параметром, в JSON не попадает). */
    public String attribute(String enumName) {
        if (attributes == null) {
            return null;
        }
        return attributes.stream()
                .filter(a -> enumName.equals(a.enumName()))
                .map(AttributeDto::value)
                .findFirst().orElse(null);
    }
}
