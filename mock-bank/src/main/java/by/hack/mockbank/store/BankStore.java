package by.hack.mockbank.store;

import by.hack.mockbank.dto.AttributeDto;
import by.hack.mockbank.dto.BalanceDto;
import by.hack.mockbank.dto.ClientDto;
import by.hack.mockbank.dto.CounterpartyDto;
import by.hack.mockbank.dto.DocumentDto;
import by.hack.mockbank.dto.StatusDto;
import by.hack.mockbank.error.BankException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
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
 * Данные банка в памяти, загружаются из data/ (тот же формат, что у FakeBankClient в agent-core).
 * Переходы статусов (CLAUDE.md 6.5): create → Черновик; PATCH из Черновик / Готов к подписанию → Готов к подписанию;
 * sign из Готов к подписанию → Принят банком; иначе 409.
 */
@Component
public class BankStore {

    private static final Logger log = LoggerFactory.getLogger(BankStore.class);

    public static final int STATUS_DRAFT = 17001;
    public static final int STATUS_READY_TO_SIGN = 17010;
    public static final int STATUS_ACCEPTED = 17020;
    private static final DateTimeFormatter DOC_DATE = DateTimeFormatter.ofPattern("dd.MM.yyyy");
    private static final DateTimeFormatter DATE_TIME = DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm:ss");
    private static final ZoneId MINSK = ZoneId.of("Europe/Minsk");

    private final ObjectMapper mapper;
    private final Path dir;

    private final Map<Long, ClientDto> clients = new ConcurrentHashMap<>();
    private final Map<String, BalanceDto> balances = new ConcurrentHashMap<>();
    private final Map<Integer, StatusDto> statuses = new ConcurrentHashMap<>();
    private final Map<Long, List<CounterpartyDto>> counterparties = new ConcurrentHashMap<>();
    private final Map<Long, List<DocumentDto>> documents = new ConcurrentHashMap<>();

    public BankStore(ObjectMapper mapper, @Value("${data.dir:../data}") String dataDir) {
        this.mapper = mapper;
        this.dir = Path.of(dataDir);
        reload();
    }

    /** Перечитать data/ (POST /admin/reset): созданные документы пропадают. */
    public synchronized void reload() {
        clients.clear();
        balances.clear();
        statuses.clear();
        counterparties.clear();
        documents.clear();
        read(dir.resolve("clients.json"), new TypeReference<List<ClientDto>>() {}).forEach(c -> clients.put(c.id(), c));
        read(dir.resolve("balances.json"), new TypeReference<List<BalanceDto>>() {})
                .forEach(b -> {
                    if (balances.putIfAbsent(b.accountNumber(), b) != null) {
                        log.warn("mock-bank: счёт {} встречается в balances.json несколько раз, беру первый", b.accountNumber());
                    }
                });
        read(dir.resolve("statuses.json"), new TypeReference<List<StatusDto>>() {}).forEach(s -> statuses.put(s.id(), s));
        perClient(dir.resolve("counterparties"), (id, f) ->
                counterparties.put(id, read(f, new TypeReference<List<CounterpartyDto>>() {})));
        perClient(dir.resolve("documents"), (id, f) ->
                documents.put(id, new ArrayList<>(read(f, new TypeReference<List<DocumentDto>>() {}))));
        log.info("mock-bank: data.dir={}, клиентов={}, счетов={}, документов={}", dir.toAbsolutePath().normalize(),
                clients.size(), balances.size(), documents.values().stream().mapToInt(List::size).sum());
    }

    private <T> List<T> read(Path file, TypeReference<List<T>> type) {
        if (!Files.exists(file)) {
            log.warn("mock-bank: нет файла {}, считаю пустым", file);
            return List.of();
        }
        try {
            List<T> list = mapper.readValue(file.toFile(), type);
            return list == null ? List.of() : list;
        } catch (IOException e) {
            throw new IllegalStateException("Не удалось прочитать " + file + ": " + e.getMessage(), e);
        }
    }

    private void perClient(Path d, java.util.function.BiConsumer<Long, Path> action) {
        if (!Files.isDirectory(d)) {
            return;
        }
        try (var files = Files.list(d)) {
            files.filter(f -> f.getFileName().toString().matches("\\d+\\.json"))
                    .forEach(f -> action.accept(Long.parseLong(f.getFileName().toString().replace(".json", "")), f));
        } catch (IOException e) {
            throw new IllegalStateException("Не удалось прочитать каталог " + d, e);
        }
    }

    // ------------------------------------------------------------------ чтение

    public ClientDto client(long id) {
        ClientDto c = clients.get(id);
        if (c == null) {
            throw BankException.notFound("Клиент с id=" + id + " не найден");
        }
        return c;
    }

    public List<CounterpartyDto> counterparties(long clientId, String unp, String name) {
        client(clientId);
        String n = name == null || name.isBlank() ? null : name.toLowerCase(Locale.ROOT);
        String u = unp == null || unp.isBlank() ? null : unp.strip();
        return counterparties.getOrDefault(clientId, List.of()).stream()
                .filter(c -> u == null || u.equals(c.unp()))
                .filter(c -> n == null || (c.name() != null && c.name().toLowerCase(Locale.ROOT).contains(n)))
                .toList();
    }

    public BalanceDto balance(String account) {
        BalanceDto b = balances.get(account);
        if (b == null) {
            throw BankException.notFound("Счёт " + account + " не найден");
        }
        return b;
    }

    public synchronized List<DocumentDto> documents(long clientId, String docType, Integer statusId, LocalDate from,
                                                    LocalDate to, Boolean favorite, int limit, int offset) {
        client(clientId);
        return documents.getOrDefault(clientId, List.of()).stream()
                .filter(d -> docType == null || docType.equals(d.docType()))
                .filter(d -> statusId == null || (d.status() != null && d.status().id() == statusId))
                .filter(d -> favorite == null || favorite == d.isFavorite())
                .filter(d -> inRange(d, from, to))
                .skip(offset)
                .limit(limit)
                .toList();
    }

    private static boolean inRange(DocumentDto d, LocalDate from, LocalDate to) {
        if (from == null && to == null) {
            return true;
        }
        String raw = attr(d.attributes(), "COMMON_COLUMNS_DOC_DATE");
        if (raw == null) {
            return false;
        }
        try {
            LocalDate date = LocalDate.parse(raw.strip(), DOC_DATE);
            return (from == null || !date.isBefore(from)) && (to == null || !date.isAfter(to));
        } catch (DateTimeParseException e) {
            return false;
        }
    }

    // ------------------------------------------------------------------ запись

    public synchronized long create(long clientId, Long customerCreatorId) {
        client(clientId);
        long id = documents.values().stream().flatMap(List::stream).mapToLong(DocumentDto::id).max().orElse(20_000_000L) + 1;
        documents.computeIfAbsent(clientId, k -> new ArrayList<>())
                .add(new DocumentDto(id, "PAYDOCBY", List.of(), status(STATUS_DRAFT), customerCreatorId, clientId,
                        "MOBILE_CLIENT", false));
        return id;
    }

    public synchronized DocumentDto patch(long clientId, long docId, Boolean favorite, List<AttributeDto> attributes) {
        DocumentDto doc = document(clientId, docId);
        int st = doc.status() == null ? STATUS_DRAFT : doc.status().id();
        if (st != STATUS_DRAFT && st != STATUS_READY_TO_SIGN) {
            throw BankException.conflict("Редактирование запрещено: документ id=" + docId + " находится в статусе '"
                    + doc.status().name() + "'");
        }
        Map<String, AttributeDto> merged = new LinkedHashMap<>();
        if (doc.attributes() != null) {
            doc.attributes().forEach(a -> merged.put(a.enumName(), a));
        }
        if (attributes != null) {
            attributes.forEach(a -> merged.put(a.enumName(), a));
        }
        return replace(clientId, doc, new ArrayList<>(merged.values()), status(STATUS_READY_TO_SIGN),
                favorite == null ? doc.isFavorite() : favorite);
    }

    public synchronized DocumentDto sign(long clientId, long docId) {
        DocumentDto doc = document(clientId, docId);
        int st = doc.status() == null ? STATUS_DRAFT : doc.status().id();
        if (st != STATUS_READY_TO_SIGN) {
            throw BankException.conflict("Подписание запрещено: документ id=" + docId + " находится в статусе '"
                    + (doc.status() == null ? "?" : doc.status().name()) + "'");
        }
        List<AttributeDto> attrs = new ArrayList<>(doc.attributes() == null ? List.of() : doc.attributes());
        attrs.removeIf(a -> "COMMON_COLUMNS_DATE_RECEIVED".equals(a.enumName()));
        attrs.add(new AttributeDto("COMMON_COLUMNS_DATE_RECEIVED", LocalDateTime.now(MINSK).format(DATE_TIME)));
        return replace(clientId, doc, attrs, status(STATUS_ACCEPTED), doc.isFavorite());
    }

    private DocumentDto replace(long clientId, DocumentDto old, List<AttributeDto> attrs, StatusDto status, boolean fav) {
        DocumentDto updated = new DocumentDto(old.id(), old.docType(), List.copyOf(attrs), status,
                old.customerCreatorId(), old.postClientCreatorId(), old.serviceType(), fav);
        List<DocumentDto> list = documents.get(clientId);
        list.replaceAll(d -> d.id() == old.id() ? updated : d);
        return updated;
    }

    private DocumentDto document(long clientId, long docId) {
        client(clientId);
        return documents.getOrDefault(clientId, List.of()).stream().filter(d -> d.id() == docId).findFirst()
                .orElseThrow(() -> BankException.notFound("Документ id=" + docId + " клиента id=" + clientId + " не найден"));
    }

    private StatusDto status(int id) {
        return statuses.getOrDefault(id, new StatusDto(id, String.valueOf(id), null, null, null));
    }

    private static String attr(List<AttributeDto> attrs, String name) {
        if (attrs == null) {
            return null;
        }
        return attrs.stream().filter(a -> name.equals(a.enumName())).map(AttributeDto::value).findFirst().orElse(null);
    }
}
