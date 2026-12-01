package by.hack.agent.bank.dto;

import java.util.List;

/** GET /api/v1/clients/{id}. Поля строго по спецификации «API Клиенты». */
public record ClientDto(
        long id,
        String name,
        BranchDto branch,
        String unp,
        ClientTypeDto type,
        LawAddressDto lawAddress,
        ContactsDto contacts,
        List<String> accounts) {

    public record BranchDto(int id, String bic, String nameBic) {}

    public record ClientTypeDto(int id, String nameShort, String description) {}

    public record LawAddressDto(String address, String country, String region, String zip) {}

    public record ContactsDto(String chiefName, String chiefPhone) {}
}
