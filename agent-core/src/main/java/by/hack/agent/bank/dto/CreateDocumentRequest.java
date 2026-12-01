package by.hack.agent.bank.dto;

/** POST /api/v1/clients/{id}/documents. docType = "PAYDOCBY", serviceType = "MOBILE_CLIENT". */
public record CreateDocumentRequest(String docType, String serviceType, Long customerCreatorId) {}
