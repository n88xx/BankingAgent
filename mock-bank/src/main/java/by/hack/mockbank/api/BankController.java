package by.hack.mockbank.api;

import by.hack.mockbank.dto.BalanceDto;
import by.hack.mockbank.dto.ClientDto;
import by.hack.mockbank.dto.CounterpartyDto;
import by.hack.mockbank.dto.CreateDocumentRequest;
import by.hack.mockbank.dto.CreateDocumentResponse;
import by.hack.mockbank.dto.DocumentDto;
import by.hack.mockbank.dto.PatchDocumentRequest;
import by.hack.mockbank.dto.SignRequest;
import by.hack.mockbank.error.BankException;
import by.hack.mockbank.fault.FaultRegistry;
import by.hack.mockbank.store.BankStore;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigInteger;
import java.net.URI;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Locale;

/** Семь эндпоинтов API банка (CLAUDE.md 6.1). Пути, поля и коды — по спецификации. */
@RestController
@RequestMapping("/api/v1")
public class BankController {

    private static final String FAULT = "X-Mock-Fault";
    private static final int DEFAULT_LIMIT = 20;
    private static final int MAX_LIMIT = 100;

    private final BankStore store;
    private final FaultRegistry faults;
    private final boolean strictIban;

    public BankController(BankStore store, FaultRegistry faults, @Value("${mock.strict-iban:false}") boolean strictIban) {
        this.store = store;
        this.faults = faults;
        this.strictIban = strictIban;
    }

    // 1
    @GetMapping("/clients/{id}")
    public ClientDto client(@PathVariable long id, @RequestHeader(value = FAULT, required = false) String fault) {
        if (faults.apply("client", fault)) {
            throw BankException.notFound("Клиент с id=" + id + " не найден (имитация empty)");
        }
        return store.client(id);
    }

    // 2
    @GetMapping("/clients/{id}/counterparties")
    public List<CounterpartyDto> counterparties(@PathVariable long id,
                                                @RequestParam(required = false) String unp,
                                                @RequestParam(required = false) String name,
                                                @RequestHeader(value = FAULT, required = false) String fault) {
        if (faults.apply("counterparties", fault)) {
            store.client(id);
            return List.of();
        }
        if (unp != null && !unp.isBlank() && !unp.strip().matches("\\d{9}")) {
            throw BankException.badRequest("Параметр unp должен состоять из 9 цифр");
        }
        return store.counterparties(id, unp, name);
    }

    // 3
    @GetMapping("/accounts/{accountNumber}/balance")
    public BalanceDto balance(@PathVariable String accountNumber,
                              @RequestHeader(value = FAULT, required = false) String fault) {
        if (faults.apply("balance", fault)) {
            throw BankException.notFound("Счёт " + accountNumber + " не найден (имитация empty)");
        }
        String acc = accountNumber.strip().toUpperCase(Locale.ROOT);
        if (!acc.matches("BY\\d{2}[A-Z0-9]{4}\\d{4}[A-Z0-9]{16}")) {
            throw BankException.badRequest("Некорректный формат номера счёта (IBAN BY, 28 символов): " + accountNumber);
        }
        if (strictIban && !ibanValid(acc)) {
            throw BankException.badRequest("Неверная контрольная сумма IBAN: " + accountNumber);
        }
        return store.balance(acc);
    }

    // 4
    @GetMapping("/clients/{id}/documents")
    public List<DocumentDto> documents(@PathVariable long id,
                                       @RequestParam(required = false) String docType,
                                       @RequestParam(required = false) Integer statusId,
                                       @RequestParam(required = false) String dateFrom,
                                       @RequestParam(required = false) String dateTo,
                                       @RequestParam(required = false) Boolean isFavorite,
                                       @RequestParam(required = false) Integer limit,
                                       @RequestParam(required = false) Integer offset,
                                       @RequestHeader(value = FAULT, required = false) String fault) {
        int l = limit == null ? DEFAULT_LIMIT : limit;
        int o = offset == null ? 0 : offset;
        if (l < 1 || l > MAX_LIMIT) {
            throw BankException.badRequest("Параметр limit должен быть от 1 до " + MAX_LIMIT);
        }
        if (o < 0) {
            throw BankException.badRequest("Параметр offset не может быть отрицательным");
        }
        LocalDate from = date(dateFrom, "dateFrom");
        LocalDate to = date(dateTo, "dateTo");
        if (from != null && to != null && from.isAfter(to)) {
            throw BankException.badRequest("dateFrom позже dateTo");
        }
        if (faults.apply("documents", fault)) {
            store.client(id);
            return List.of();
        }
        return store.documents(id, docType, statusId, from, to, isFavorite, l, o);
    }

    // 5
    @PostMapping("/clients/{id}/documents")
    public ResponseEntity<CreateDocumentResponse> create(@PathVariable long id, @RequestBody CreateDocumentRequest body,
                                                         @RequestHeader(value = FAULT, required = false) String fault) {
        if (body == null || !"PAYDOCBY".equals(body.docType())) {
            throw BankException.badRequest("docType должен быть PAYDOCBY");
        }
        if (body.serviceType() != null && !"MOBILE_CLIENT".equals(body.serviceType())) {
            throw BankException.badRequest("serviceType должен быть MOBILE_CLIENT");
        }
        if (faults.apply("create", fault)) {
            throw new BankException(500, "Документ не создан (имитация empty)");
        }
        long docId = store.create(id, body.customerCreatorId());
        return ResponseEntity.created(URI.create("/api/v1/clients/" + id + "/documents/" + docId))
                .body(new CreateDocumentResponse(docId));
    }

    // 6
    @PatchMapping("/clients/{id}/documents/{documentId}")
    public DocumentDto patch(@PathVariable long id, @PathVariable long documentId, @RequestBody PatchDocumentRequest body,
                             @RequestHeader(value = FAULT, required = false) String fault) {
        if (body == null || body.attributes() == null) {
            throw BankException.badRequest("Нет списка attributes");
        }
        if (body.attributes().stream().anyMatch(a -> a == null || a.enumName() == null || a.enumName().isBlank())) {
            throw BankException.badRequest("У каждого атрибута должен быть enumName");
        }
        if (faults.apply("patch", fault)) {
            throw new BankException(500, "Документ не обновлён (имитация empty)");
        }
        return store.patch(id, documentId, body.isFavorite(), body.attributes());
    }

    // 7
    @PostMapping("/clients/{id}/documents/{documentId}/sign")
    public DocumentDto sign(@PathVariable long id, @PathVariable long documentId, @RequestBody SignRequest body,
                            @RequestHeader(value = FAULT, required = false) String fault) {
        if (body == null || !"GOS_ECP".equals(body.signType())) {
            throw BankException.badRequest("signType должен быть GOS_ECP");
        }
        if (body.signature() == null || body.signature().isBlank()
                || body.certificateSerial() == null || body.certificateSerial().isBlank()) {
            throw new BankException(422, "Ошибка ЭЦП: нет подписи или серийного номера сертификата");
        }
        if (faults.apply("sign", fault)) {
            throw new BankException(500, "Документ не подписан (имитация empty)");
        }
        return store.sign(id, documentId);
    }

    private static LocalDate date(String raw, String name) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return LocalDate.parse(raw.strip());
        } catch (DateTimeParseException e) {
            throw BankException.badRequest("Параметр " + name + " должен быть в формате YYYY-MM-DD: " + raw);
        }
    }

    static boolean ibanValid(String iban) {
        String s = iban.substring(4) + iban.substring(0, 4);
        StringBuilder digits = new StringBuilder();
        for (char c : s.toCharArray()) {
            digits.append(Character.getNumericValue(c));
        }
        return new BigInteger(digits.toString()).mod(BigInteger.valueOf(97)).intValue() == 1;
    }
}
