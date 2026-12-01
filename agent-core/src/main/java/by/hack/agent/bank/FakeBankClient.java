package by.hack.agent.bank;

import by.hack.agent.bank.dto.AttributeDto;
import by.hack.agent.bank.dto.BalanceDto;
import by.hack.agent.bank.dto.ClientDto;
import by.hack.agent.bank.dto.CounterpartyDto;
import by.hack.agent.bank.dto.DocumentDto;
import by.hack.agent.bank.dto.StatusDto;
import by.hack.agent.draft.PaymentDraft;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Банк в памяти из data/ (bank.mode=fake). Нужен, чтобы ядро агента разрабатывалось и тестировалось без mock-bank.
 *
 * Поведение повторяет контракт A (CLAUDE.md 6): те же фильтры, коды ошибок (404/409/400) и переходы статусов
 * (6.5). Поэтому код агента, работающий на fake, без изменений работает на http.
 *
 * Изменения (create/patch/sign) живут только в памяти процесса; файлы в data/ не перезаписываются.
 * Бин создаёт BankConfig (bank.mode=fake) и оборачивает в AuditingBankClient.
 */
public class FakeBankClient implements BankClient {

    private static final Logger log = LoggerFactory.getLogger(FakeBankClient.class);

    static final int STATUS_DRAFT = 17001;
    static final int STATUS_READY_TO_SIGN = 17010;
    static final int STATUS_ACCEPTED = 17020;

    private static final DateTimeFormatter DOC_DATE = DateTimeFormatter.ofPattern("dd.MM.yyyy");
    private static final DateTimeFormatter DATE_TIME = DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm:ss");
    private static final ZoneId MINSK = ZoneId.of("Europe/Minsk");
    private static final int DEFAULT_LIMIT = 20;
    private static final int MAX_LIMIT = 100;

    private final Map<Long, ClientDto> clients = new ConcurrentHashMap<>();
    private final Map<Long, List<CounterpartyDto>> counterparties = new ConcurrentHashMap<>();
    private final Map<String, BalanceDto> balances = new ConcurrentHashMap<>();
    private final Map<Integer, StatusDto> statuses = new ConcurrentHashMap<>();
    /** clientId → документы в порядке файла. Изменения под общим локом (см. synchronized методы). */
    private final Map<Long, List<DocumentDto>> documents = new ConcurrentHashMap<>();
    private final Clock clock;

    public FakeBankClient(ObjectMapper mapper, Path dataDir) {
        this(mapper, dataDir, Clock.systemUTC());
    }

    /** clock — для COMMON_COLUMNS_DATE_RECEIVED при sign (детерминированные тесты). */
    public FakeBankClient(ObjectMapper mapper, Path dataDir, Clock clock) {
        this.clock = clock;
        load(mapper, dataDir);
    }

    // ---------------------------------------------------------------- загрузка

    private void load(ObjectMapper mapper, Path dir) {
        readList(mapper, dir.resolve("clients.json"), new TypeReference<List<ClientDto>>() {})
                .forEach(c -> clients.put(c.id(), c));
        readList(mapper, dir.resolve("balances.json"), new TypeReference<List<BalanceDto>>() {})
                .forEach(b -> balances.put(b.accountNumber(), b));
        readList(mapper, dir.resolve("statuses.json"), new TypeReference<List<StatusDto>>() {})
                .forEach(s -> statuses.put(s.id(), s));
        forEachClientFile(dir.resolve("counterparties"), (clientId, file) ->
                counterparties.put(clientId, readList(mapper, file, new TypeReference<List<CounterpartyDto>>() {})));
        forEachClientFile(dir.resolve("documents"), (clientId, file) ->
                documents.put(clientId, new ArrayList<>(readList(mapper, file, new TypeReference<List<DocumentDto>>() {}))));
        log.info("FakeBankClient: data.dir={}, клиентов={}, счетов={}, контрагентов у {} кл., документов у {} кл.",
                dir.toAbsolutePath().normalize(), clients.size(), balances.size(),
                counterparties.size(), documents.size());
    }

    /** Отсутствующий файл не ошибка (данные от ML появляются постепенно); битый JSON — ошибка старта. */
    private static <T> List<T> readList(ObjectMapper mapper, Path file, TypeReference<List<T>> type) {
        if (!Files.isRegularFile(file)) {
            log.warn("FakeBankClient: нет файла {}, считаю пустым", file);
            return List.of();
        }
        try {
            List<T> list = mapper.readValue(file.toFile(), type);
            return list == null ? List.of() : list;
        } catch (IOException e) {
            throw new IllegalStateException("Не удалось прочитать " + file + ": " + e.getMessage(), e);
        }
    }

    private static void forEachClientFile(Path dir, java.util.function.BiConsumer<Long, Path> action) {
        if (!Files.isDirectory(dir)) {
            return;
        }
        try (var files = Files.list(dir)) {
            files.filter(f -> f.getFileName().toString().matches("\\d+\\.json"))
                    .forEach(f -> action.accept(
                            Long.parseLong(f.getFileName().toString().replace(".json", "")), f));
        } catch (IOException e) {
            throw new IllegalStateException("Не удалось прочитать каталог " + dir, e);
        }
    }

    // ---------------------------------------------------------------- чтение

    @Override
    public ClientDto getClient(long clientId) {
        ClientDto client = clients.get(clientId);
        if (client == null) {
            throw notFoundClient(clientId);
        }
        return client;
    }

    @Override
    public List<CounterpartyDto> getCounterparties(long clientId, String unp, String name) {
        requireClient(clientId);
        String nameLower = name == null ? null : name.toLowerCase(Locale.ROOT);
        return counterparties.getOrDefault(clientId, List.of()).stream()
                .filter(c -> unp == null || unp.equals(c.unp()))
                .filter(c -> nameLower == null
                        || (c.name() != null && c.name().toLowerCase(Locale.ROOT).contains(nameLower)))
                .toList();
    }

    @Override
    public BalanceDto getBalance(String accountNumber) {
        BalanceDto balance = balances.get(accountNumber);
        if (balance == null) {
            throw new BankApiException(404, "Счёт " + accountNumber + " не найден");
        }
        return balance;
    }

    @Override
    public synchronized List<DocumentDto> getDocuments(long clientId, DocumentFilter f) {
        requireClient(clientId);
        DocumentFilter filter = f == null ? new DocumentFilter(null, null, null, null, null, null, null) : f;
        int limit = filter.limit() == null ? DEFAULT_LIMIT : filter.limit();
        int offset = filter.offset() == null ? 0 : filter.offset();
        if (limit < 1 || limit > MAX_LIMIT) {
            throw new BankApiException(400, "Параметр limit должен быть от 1 до " + MAX_LIMIT);
        }
        if (offset < 0) {
            throw new BankApiException(400, "Параметр offset не может быть отрицательным");
        }
        return documents.getOrDefault(clientId, List.of()).stream()
                .filter(d -> filter.docType() == null || filter.docType().equals(d.docType()))
                .filter(d -> filter.statusId() == null
                        || (d.status() != null && d.status().id() == filter.statusId()))
                .filter(d -> filter.isFavorite() == null || filter.isFavorite() == d.isFavorite())
                .filter(d -> inDateRange(d, filter.dateFrom(), filter.dateTo()))
                .skip(offset)
                .limit(limit)
                .toList();
    }

    private static boolean inDateRange(DocumentDto d, LocalDate from, LocalDate to) {
        if (from == null && to == null) {
            return true;
        }
        LocalDate date = docDate(d);
        if (date == null) {
            return false; // без даты документ под фильтр по дате не попадает
        }
        return (from == null || !date.isBefore(from)) && (to == null || !date.isAfter(to));
    }

    private static LocalDate docDate(DocumentDto d) {
        String raw = attr(d, "COMMON_COLUMNS_DOC_DATE");
        if (raw == null) {
            return null;
        }
        try {
            return LocalDate.parse(raw.trim(), DOC_DATE);
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    private static String attr(DocumentDto d, String enumName) {
        if (d.attributes() == null) {
            return null;
        }
        return d.attributes().stream()
                .filter(a -> enumName.equals(a.enumName()))
                .map(AttributeDto::value)
                .findFirst().orElse(null);
    }

    // ---------------------------------------------------------------- запись (только после CONFIRMED, см. BankClient)

    @Override
    public synchronized long createDocument(long clientId, PaymentDraft draft) {
        WriteGuard.requireConfirmed(draft);
        requireClient(clientId);
        long id = documents.values().stream()
                .flatMap(List::stream)
                .mapToLong(DocumentDto::id)
                .max().orElse(20_000_000L) + 1;
        DocumentDto doc = new DocumentDto(id, "PAYDOCBY", List.of(), status(STATUS_DRAFT),
                draft.customerCreatorId(), clientId, "MOBILE_CLIENT", false);
        documents.computeIfAbsent(clientId, k -> new ArrayList<>()).add(doc);
        return id;
    }

    @Override
    public synchronized DocumentDto patchDocument(long clientId, long documentId, PaymentDraft draft) {
        WriteGuard.requireConfirmed(draft);
        List<AttributeDto> attributes = draft.toAttributes();
        DocumentDto doc = requireDocument(clientId, documentId);
        int statusId = doc.status() == null ? STATUS_DRAFT : doc.status().id();
        if (statusId != STATUS_DRAFT && statusId != STATUS_READY_TO_SIGN) {
            throw new BankApiException(409, "Редактирование запрещено: документ id=" + documentId
                    + " находится в статусе '" + doc.status().name() + "'");
        }
        Map<String, AttributeDto> merged = new LinkedHashMap<>();
        if (doc.attributes() != null) {
            doc.attributes().forEach(a -> merged.put(a.enumName(), a));
        }
        attributes.forEach(a -> merged.put(a.enumName(), a));
        return replace(clientId, doc, new ArrayList<>(merged.values()), status(STATUS_READY_TO_SIGN));
    }

    @Override
    public synchronized DocumentDto sign(long clientId, long documentId, PaymentDraft draft) {
        WriteGuard.requireConfirmed(draft);
        DocumentDto doc = requireDocument(clientId, documentId);
        int statusId = doc.status() == null ? STATUS_DRAFT : doc.status().id();
        if (statusId != STATUS_READY_TO_SIGN) {
            throw new BankApiException(409, "Подписание запрещено: документ id=" + documentId
                    + " находится в статусе '" + (doc.status() == null ? "?" : doc.status().name()) + "'");
        }
        List<AttributeDto> attrs = new ArrayList<>(doc.attributes() == null ? List.of() : doc.attributes());
        attrs.removeIf(a -> "COMMON_COLUMNS_DATE_RECEIVED".equals(a.enumName()));
        attrs.add(new AttributeDto("COMMON_COLUMNS_DATE_RECEIVED", LocalDateTime.now(clock.withZone(MINSK)).format(DATE_TIME)));
        return replace(clientId, doc, attrs, status(STATUS_ACCEPTED));
    }

    private DocumentDto replace(long clientId, DocumentDto old, List<AttributeDto> attrs, StatusDto status) {
        DocumentDto updated = new DocumentDto(old.id(), old.docType(), List.copyOf(attrs), status,
                old.customerCreatorId(), old.postClientCreatorId(), old.serviceType(), old.isFavorite());
        List<DocumentDto> list = documents.get(clientId);
        for (int i = 0; i < list.size(); i++) {
            if (list.get(i).id() == old.id()) {
                list.set(i, updated);
                break;
            }
        }
        return updated;
    }

    // ---------------------------------------------------------------- вспомогательное

    private StatusDto status(int id) {
        return statuses.getOrDefault(id, new StatusDto(id, String.valueOf(id), null, null, null));
    }

    private void requireClient(long clientId) {
        if (!clients.containsKey(clientId)) {
            throw notFoundClient(clientId);
        }
    }

    private DocumentDto requireDocument(long clientId, long documentId) {
        requireClient(clientId);
        return documents.getOrDefault(clientId, List.of()).stream()
                .filter(d -> d.id() == documentId)
                .findFirst()
                .orElseThrow(() -> new BankApiException(404,
                        "Документ id=" + documentId + " клиента id=" + clientId + " не найден"));
    }

    private static BankApiException notFoundClient(long clientId) {
        return new BankApiException(404, "Клиент с id=" + clientId + " не найден");
    }

    /** Для тестов: количество документов клиента без фильтров и пагинации. */
    synchronized int documentCount(long clientId) {
        return documents.getOrDefault(clientId, List.of()).size();
    }
}
