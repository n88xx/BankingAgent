package by.hack.mockbank.dto;

/** POST /api/v1/clients/{id}/documents/{documentId}/sign. signType = "GOS_ECP". */
public record SignRequest(
        Long signerId,
        Long postClientSignerId,
        String signType,
        String signature,
        String certificateSerial) {}
