package by.hack.agent.bank;

import by.hack.agent.bank.dto.ApiErrorDto;
import by.hack.agent.bank.dto.BalanceDto;
import by.hack.agent.bank.dto.ClientDto;
import by.hack.agent.bank.dto.CounterpartyDto;
import by.hack.agent.bank.dto.CreateDocumentRequest;
import by.hack.agent.bank.dto.CreateDocumentResponse;
import by.hack.agent.bank.dto.DocumentDto;
import by.hack.agent.bank.dto.PatchDocumentRequest;
import by.hack.agent.bank.dto.SignRequest;
import by.hack.agent.draft.PaymentDraft;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * Клиент mock-bank / API банка (bank.mode=http) на RestClient. Контракт A, CLAUDE.md 6.
 *
 * - X-Request-ID на каждый вызов (из RequestIdHolder, его ставит AuditingBankClient), Authorization: Bearer demo-token.
 * - Ошибки ≥ 400 разбираются из ApiErrorDto → BankApiException(status, message).
 * - Таймаут / недоступность → BankApiException(0, …): статус 0 = «банк не ответил», HTTP-кода нет.
 * - Изменяющие методы сначала вызывают WriteGuard (красная линия 2).
 */
public class HttpBankClient implements BankClient {

    private static final ParameterizedTypeReference<List<CounterpartyDto>> COUNTERPARTIES = new ParameterizedTypeReference<>() {};
    private static final ParameterizedTypeReference<List<DocumentDto>> DOCUMENTS = new ParameterizedTypeReference<>() {};
    static final String DEMO_CERTIFICATE = "DEMO-CERT-0001";

    private final RestClient rest;
    private final ObjectMapper mapper;
    private final int timeoutSeconds;

    public HttpBankClient(RestClient.Builder builder, ObjectMapper mapper, String baseUrl, int timeoutSeconds) {
        this.mapper = mapper;
        this.timeoutSeconds = timeoutSeconds;
        Duration timeout = Duration.ofSeconds(timeoutSeconds);
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(
                HttpClient.newBuilder().connectTimeout(timeout).build());
        factory.setReadTimeout(timeout);
        this.rest = builder.clone()
                .baseUrl(baseUrl)
                .requestFactory(factory)
                .defaultHeader("Authorization", "Bearer demo-token")
                .defaultStatusHandler(HttpStatusCode::isError, (request, response) -> {
                    throw new BankApiException(response.getStatusCode().value(), errorMessage(response.getBody(),
                            response.getStatusCode().value()));
                })
                .build();
    }

    @Override
    public ClientDto getClient(long clientId) {
        return exec(() -> rest.get().uri("/api/v1/clients/{id}", clientId)
                .header("X-Request-ID", RequestIdHolder.currentOrNew())
                .retrieve().body(ClientDto.class));
    }

    @Override
    public List<CounterpartyDto> getCounterparties(long clientId, String unp, String name) {
        return exec(() -> rest.get().uri(b -> b.path("/api/v1/clients/{id}/counterparties")
                        .queryParamIfPresent("unp", Optional.ofNullable(unp))
                        .queryParamIfPresent("name", Optional.ofNullable(name))
                        .build(clientId))
                .header("X-Request-ID", RequestIdHolder.currentOrNew())
                .retrieve().body(COUNTERPARTIES));
    }

    @Override
    public BalanceDto getBalance(String accountNumber) {
        return exec(() -> rest.get().uri("/api/v1/accounts/{acc}/balance", accountNumber)
                .header("X-Request-ID", RequestIdHolder.currentOrNew())
                .retrieve().body(BalanceDto.class));
    }

    @Override
    public List<DocumentDto> getDocuments(long clientId, DocumentFilter f) {
        DocumentFilter filter = f == null ? new DocumentFilter(null, null, null, null, null, null, null) : f;
        List<DocumentDto> docs = exec(() -> rest.get().uri(b -> b.path("/api/v1/clients/{id}/documents")
                        .queryParamIfPresent("docType", Optional.ofNullable(filter.docType()))
                        .queryParamIfPresent("statusId", Optional.ofNullable(filter.statusId()))
                        .queryParamIfPresent("dateFrom", Optional.ofNullable(filter.dateFrom()))
                        .queryParamIfPresent("dateTo", Optional.ofNullable(filter.dateTo()))
                        .queryParamIfPresent("isFavorite", Optional.ofNullable(filter.isFavorite()))
                        .queryParamIfPresent("limit", Optional.ofNullable(filter.limit()))
                        .queryParamIfPresent("offset", Optional.ofNullable(filter.offset()))
                        .build(clientId))
                .header("X-Request-ID", RequestIdHolder.currentOrNew())
                .retrieve().body(DOCUMENTS));
        return docs == null ? List.of() : docs;
    }

    @Override
    public long createDocument(long clientId, PaymentDraft draft) {
        WriteGuard.requireConfirmed(draft);
        ResponseEntity<CreateDocumentResponse> response = exec(() -> rest.post()
                .uri("/api/v1/clients/{id}/documents", clientId)
                .header("X-Request-ID", RequestIdHolder.currentOrNew())
                .body(new CreateDocumentRequest("PAYDOCBY", "MOBILE_CLIENT", draft.customerCreatorId()))
                .retrieve().toEntity(CreateDocumentResponse.class));
        // id из тела верим, только если он > 0: «{}» десериализуется в id=0, и PATCH ушёл бы в чужой/несуществующий
        // документ. Иначе — Location; ничего не годится → статус 0 («результат неизвестен», документ мог быть создан)
        if (response.getBody() != null && response.getBody().id() > 0) {
            return response.getBody().id();
        }
        URI location = response.getHeaders().getLocation();
        String path = location == null ? null : location.getPath();
        if (path != null) {
            try {
                long id = Long.parseLong(path.substring(path.lastIndexOf('/') + 1));
                if (id > 0) {
                    return id;
                }
            } catch (NumberFormatException e) {
                // ниже общий «результат неизвестен»
            }
            throw new BankApiException(0, "Банк создал документ, но его id не удалось разобрать");
        }
        throw new BankApiException(0, "Банк создал документ, но не вернул его id");
    }

    @Override
    public DocumentDto patchDocument(long clientId, long documentId, PaymentDraft draft) {
        WriteGuard.requireConfirmed(draft);
        return exec(() -> rest.patch()
                .uri("/api/v1/clients/{id}/documents/{docId}", clientId, documentId)
                .header("X-Request-ID", RequestIdHolder.currentOrNew())
                .body(new PatchDocumentRequest(false, draft.toAttributes()))
                .retrieve().body(DocumentDto.class));
    }

    /** Демо-подпись: в signature кладётся хеш подтверждённого черновика (контракт D — аналог ЭЦП над хешем). */
    @Override
    public DocumentDto sign(long clientId, long documentId, PaymentDraft draft) {
        WriteGuard.requireConfirmed(draft);
        return exec(() -> rest.post()
                .uri("/api/v1/clients/{id}/documents/{docId}/sign", clientId, documentId)
                .header("X-Request-ID", RequestIdHolder.currentOrNew())
                .body(new SignRequest(draft.customerCreatorId(), null, "GOS_ECP", draft.hash(), DEMO_CERTIFICATE))
                .retrieve().body(DocumentDto.class));
    }

    // ------------------------------------------------------------------------

    private <T> T exec(Supplier<T> call) {
        try {
            return call.get();
        } catch (BankApiException e) {
            throw e;
        } catch (ResourceAccessException e) {
            throw new BankApiException(0, "Банк не ответил за " + timeoutSeconds + " с или недоступен");
        } catch (RestClientException e) {
            throw new BankApiException(0, "Некорректный ответ банка");
        }
    }

    private String errorMessage(java.io.InputStream body, int status) {
        try {
            ApiErrorDto error = mapper.readValue(body, ApiErrorDto.class);
            if (error != null && error.message() != null && !error.message().isBlank()) {
                return error.message();
            }
        } catch (IOException | RuntimeException ignored) {
            // тело не в формате ApiErrorDto — ниже общий текст
        }
        return "HTTP " + status;
    }
}
