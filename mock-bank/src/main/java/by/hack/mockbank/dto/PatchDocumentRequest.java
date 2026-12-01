package by.hack.mockbank.dto;

import java.util.List;

/** PATCH /api/v1/clients/{id}/documents/{documentId}. Атрибуты сливаются по enumName. */
public record PatchDocumentRequest(Boolean isFavorite, List<AttributeDto> attributes) {}
