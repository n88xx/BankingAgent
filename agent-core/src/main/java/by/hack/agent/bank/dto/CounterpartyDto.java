package by.hack.agent.bank.dto;

import com.fasterxml.jackson.annotation.JsonProperty;

/** Элемент массива GET /api/v1/clients/{id}/counterparties. Внимание: counterparty_id в snake_case по спецификации. */
public record CounterpartyDto(
        @JsonProperty("counterparty_id") String counterpartyId,
        String name,
        String unp,
        String account,
        String bank,
        String bic) {}
