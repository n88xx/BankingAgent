package by.hack.agent.bank;

import by.hack.agent.bank.BankClient.DocumentFilter;
import by.hack.agent.bank.dto.AttributeDto;
import by.hack.agent.bank.dto.DocumentDto;
import by.hack.agent.draft.DraftField;
import by.hack.agent.draft.FieldSource;
import by.hack.agent.draft.PaymentDraft;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Данные от ML ещё нет — минимальный набор (2 документа) пишется во временный data/. */
class FakeBankClientTest {

    private static final long CLIENT = 2000000020L;
    private static final String PAYER_ACCOUNT = "BY13NBRB36000000000000000000";

    @TempDir
    Path dataDir;

    /** Тот же конфиг Jackson, что у Spring Boot (в т.ч. FAIL_ON_UNKNOWN_PROPERTIES=false). */
    private final ObjectMapper mapper = Jackson2ObjectMapperBuilder.json().build();

    private FakeBankClient bank;

    @BeforeEach
    void setUp() throws IOException {
        write("clients.json", """
                [ { "id": 2000000020, "name": "ИП Тестов Т.Т.", "unp": "190000001",
                    "accounts": ["%s"] } ]
                """.formatted(PAYER_ACCOUNT));
        write("balances.json", """
                [ { "accountNumber": "%s", "clientId": 2000000020,
                    "currency": { "code": "933", "alphaCode": "BYN" }, "balance": "24950.00" } ]
                """.formatted(PAYER_ACCOUNT));
        write("statuses.json", """
                [ { "id": 17001, "name": "Черновик" }, { "id": 17010, "name": "Готов к подписанию" },
                  { "id": 17020, "name": "Принят банком" }, { "id": 17041, "name": "Исполнен" } ]
                """);
        write("counterparties/2000000020.json", """
                [ { "counterparty_id": "cp-1", "name": "ООО \\"АСТРА\\"", "unp": "191111111",
                    "account": "BY20BPSB30120000000000000000", "bank": "ОАО \\"БПС-Сбербанк\\"", "bic": "BPSBBY2X" },
                  { "counterparty_id": "cp-2", "name": "УП Белтехсервис", "unp": "192222222",
                    "account": "BY30BPSB30120000000000000001", "bank": "ОАО \\"БПС-Сбербанк\\"", "bic": "BPSBBY2X" } ]
                """);
        write("documents/2000000020.json", """
                [ { "id": 20095190, "docType": "PAYDOCBY", "isFavorite": false,
                    "status": { "id": 17041, "name": "Исполнен" },
                    "attributes": [ { "enumName": "COMMON_COLUMNS_DOC_DATE", "value": "01.10.2026" },
                                    { "enumName": "COMMON_COLUMNS_AMOUNT", "value": "3000.00" },
                                    { "enumName": "COMMON_COLUMNS_CONTRAGENT", "value": "ООО \\"АСТРА\\"" } ] },
                  { "id": 20095191, "docType": "PAYDOCBY", "isFavorite": true,
                    "status": { "id": 17041, "name": "Исполнен" },
                    "attributes": [ { "enumName": "COMMON_COLUMNS_DOC_DATE", "value": "10.11.2026" },
                                    { "enumName": "COMMON_COLUMNS_AMOUNT", "value": "5000.00" },
                                    { "enumName": "COMMON_COLUMNS_CONTRAGENT", "value": "ООО \\"АСТРА\\"" } ] } ]
                """);
        bank = new FakeBankClient(mapper, dataDir);
    }

    private void write(String relative, String json) throws IOException {
        Path file = dataDir.resolve(relative);
        Files.createDirectories(file.getParent());
        Files.writeString(file, json, StandardCharsets.UTF_8);
    }

    @Test
    void readsClientAndBalance() {
        assertThat(bank.getClient(CLIENT).accounts()).containsExactly(PAYER_ACCOUNT);
        assertThat(bank.getBalance(PAYER_ACCOUNT).balance()).isEqualTo("24950.00");
        assertThat(bank.getBalance(PAYER_ACCOUNT).currency().alphaCode()).isEqualTo("BYN");
    }

    @Test
    void unknownClientAndAccountAre404() {
        assertThatThrownBy(() -> bank.getClient(1L))
                .isInstanceOf(BankApiException.class)
                .hasMessage("Клиент с id=1 не найден")
                .extracting(e -> ((BankApiException) e).status()).isEqualTo(404);
        assertThatThrownBy(() -> bank.getBalance("BY00XXXX"))
                .extracting(e -> ((BankApiException) e).status()).isEqualTo(404);
    }

    @Test
    void counterpartiesFilterByUnpExactAndNamePartialIgnoringCase() {
        assertThat(bank.getCounterparties(CLIENT, null, null)).hasSize(2);
        assertThat(bank.getCounterparties(CLIENT, "191111111", null))
                .singleElement().extracting(c -> c.counterpartyId()).isEqualTo("cp-1");
        assertThat(bank.getCounterparties(CLIENT, "19111111", null)).isEmpty(); // unp — только точное совпадение
        assertThat(bank.getCounterparties(CLIENT, null, "астра"))
                .singleElement().extracting(c -> c.name()).isEqualTo("ООО \"АСТРА\"");
        assertThat(bank.getCounterparties(CLIENT, null, "ромашка")).isEmpty();
    }

    @Test
    void documentsFilterByDateFavoriteAndPaging() {
        assertThat(bank.getDocuments(CLIENT, DocumentFilter.payments())).hasSize(2);
        assertThat(bank.getDocuments(CLIENT, new DocumentFilter(
                null, null, LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 30), null, null, null)))
                .singleElement().extracting(DocumentDto::id).isEqualTo(20095191L);
        assertThat(bank.getDocuments(CLIENT, new DocumentFilter(null, null, null, null, true, null, null)))
                .singleElement().extracting(DocumentDto::isFavorite).isEqualTo(true);
        assertThat(bank.getDocuments(CLIENT, new DocumentFilter(null, null, null, null, null, 1, 1)))
                .singleElement().extracting(DocumentDto::id).isEqualTo(20095191L);
        assertThatThrownBy(() -> bank.getDocuments(CLIENT, new DocumentFilter(null, null, null, null, null, 101, 0)))
                .extracting(e -> ((BankApiException) e).status()).isEqualTo(400);
    }

    private static PaymentDraft draft(boolean confirmed, AttributeDto... attrs) {
        PaymentDraft d = new PaymentDraft("d-test", Arrays.stream(attrs)
                .map(a -> new DraftField(a.enumName(), a.enumName(), a.value(), FieldSource.API, null)).toList(),
                30700047L);
        if (confirmed) {
            d.confirm();
        }
        return d;
    }

    @Test
    void createPatchSignFollowStatusTransitions() {
        PaymentDraft first = draft(true,
                new AttributeDto("COMMON_COLUMNS_AMOUNT", "5000.00"), new AttributeDto("PAYMENT_PURPOSE", "Оплата"));
        long id = bank.createDocument(CLIENT, first);
        assertThat(id).isEqualTo(20095192L);
        assertThat(bank.documentCount(CLIENT)).isEqualTo(3);

        // sign из «Черновик» запрещён
        assertThatThrownBy(() -> bank.sign(CLIENT, id, first))
                .extracting(e -> ((BankApiException) e).status()).isEqualTo(409);

        DocumentDto patched = bank.patchDocument(CLIENT, id, first);
        assertThat(patched.status().id()).isEqualTo(17010);
        assertThat(patched.customerCreatorId()).isEqualTo(30700047L);
        // слияние по enumName: повторный PATCH заменяет значение, а не дублирует
        PaymentDraft second = draft(true, new AttributeDto("COMMON_COLUMNS_AMOUNT", "4000.00"));
        patched = bank.patchDocument(CLIENT, id, second);
        assertThat(patched.attributes()).hasSize(2)
                .contains(new AttributeDto("COMMON_COLUMNS_AMOUNT", "4000.00"));

        DocumentDto signed = bank.sign(CLIENT, id, second);
        assertThat(signed.status().name()).isEqualTo("Принят банком");
        assertThat(signed.attributes()).anyMatch(a -> a.enumName().equals("COMMON_COLUMNS_DATE_RECEIVED")
                && a.value().matches("\\d{2}\\.\\d{2}\\.\\d{4} \\d{2}:\\d{2}:\\d{2}"));

        // после подписания редактировать нельзя
        assertThatThrownBy(() -> bank.patchDocument(CLIENT, id, second))
                .hasMessageContaining("Принят банком")
                .extracting(e -> ((BankApiException) e).status()).isEqualTo(409);
        // новый документ сразу виден в списке
        assertThat(bank.getDocuments(CLIENT, DocumentFilter.payments())).extracting(DocumentDto::id).contains(id);
    }

    /** Красная линия 2: без CONFIRMED-черновика запись невозможна, состояние банка не меняется. */
    @Test
    void writesWithoutConfirmedDraftAreRefused() {
        PaymentDraft awaiting = draft(false, new AttributeDto("COMMON_COLUMNS_AMOUNT", "5000.00"));
        assertThatThrownBy(() -> bank.createDocument(CLIENT, awaiting)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> bank.createDocument(CLIENT, null)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> bank.patchDocument(CLIENT, 20095191L, awaiting)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> bank.sign(CLIENT, 20095191L, awaiting)).isInstanceOf(IllegalStateException.class);
        PaymentDraft rejected = draft(false);
        rejected.reject();
        assertThatThrownBy(() -> bank.createDocument(CLIENT, rejected)).isInstanceOf(IllegalStateException.class);
        assertThat(bank.documentCount(CLIENT)).isEqualTo(2);
    }

    @Test
    void missingDataDirMeansEmptyBankNotCrash() {
        FakeBankClient empty = new FakeBankClient(mapper, dataDir.resolve("nope"));
        assertThatThrownBy(() -> empty.getClient(CLIENT))
                .extracting(e -> ((BankApiException) e).status()).isEqualTo(404);
    }
}
