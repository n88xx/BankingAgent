package by.hack.agent.bank.dto;

/** GET /api/v1/accounts/{accountNumber}/balance. balance — строка с двумя знаками ("15420.50"). */
public record BalanceDto(String accountNumber, long clientId, CurrencyDto currency, String balance) {

    /** code — ISO 4217 цифровой ("933"), alphaCode — буквенный ("BYN"). */
    public record CurrencyDto(String code, String alphaCode) {}
}
