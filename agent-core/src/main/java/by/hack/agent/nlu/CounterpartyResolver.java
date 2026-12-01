package by.hack.agent.nlu;

import by.hack.agent.bank.dto.CounterpartyDto;
import org.springframework.stereotype.Component;

import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Поиск контрагента в справочнике клиента по названию «как написал пользователь» (DAY1 J1.2).
 *
 * Алгоритм детерминированный и объяснимый:
 * 1. Запрос из 9 цифр — точное совпадение по УНП.
 * 2. Нормализация: нижний регистр, ё→е, без кавычек и пунктуации, без ООО/УП/ОАО/ЧУП/ИП и т.п.
 * 3. У слов длиннее 4 букв отрезается падежное окончание (1–2 буквы): «астре» → «астр», «Белтехсервису» → «белтехсервис».
 * 4. Совпадение по словам (равны или префикс от 4 букв), а не по подстроке — см. wordsMatch.
 * 5. Совпало несколько, но ровно одно совпало полностью — берём его; иначе Ambiguous.
 */
@Component
public class CounterpartyResolver {

    private static final Set<String> LEGAL_FORMS =
            Set.of("ооо", "уп", "оао", "чуп", "ип", "зао", "одо", "ао", "чп", "чтуп");
    /** Падежные окончания; двухбуквенные проверяются раньше однобуквенных. */
    private static final List<String> ENDINGS = List.of(
            "ой", "ей", "ом", "ем", "ам", "ям", "ах", "ях", "ую", "юю", "ая", "яя", "ые", "ым", "ов", "ев", "ии", "ия",
            "а", "я", "у", "ю", "е", "ы", "и", "о", "ь", "й");
    private static final Pattern NON_WORD = Pattern.compile("[^\\p{L}\\p{Nd}]+");
    private static final Pattern UNP = Pattern.compile("\\d{9}");
    private static final int MIN_QUERY_LENGTH = 3;
    private static final int MIN_STEM_LENGTH = 3;
    private static final int MAX_CANDIDATES = 5;
    private static final int MIN_PREFIX = 4;

    public CounterpartyMatch resolve(String query, List<CounterpartyDto> directory) {
        List<CounterpartyDto> all = directory == null ? List.of() : directory;
        String q = query == null ? "" : query.strip();

        if (UNP.matcher(q).matches()) {
            return byCount(q, all.stream().filter(c -> q.equals(c.unp())).toList(), all);
        }

        String nq = normalize(q);
        if (nq.length() < MIN_QUERY_LENGTH) {
            return new CounterpartyMatch.NotFound(q, candidates(nq, all));
        }
        List<CounterpartyDto> matched = all.stream()
                .filter(c -> wordsMatch(nq, normalize(c.name())))
                .toList();
        if (matched.size() > 1) {
            List<CounterpartyDto> exact = matched.stream().filter(c -> normalize(c.name()).equals(nq)).toList();
            if (exact.size() == 1) {
                return new CounterpartyMatch.Found(exact.get(0));
            }
        }
        return byCount(q, matched, all);
    }

    /**
     * Совпадение по словам, а не по подстроке: все слова запроса находятся среди слов названия или наоборот.
     * Слова совпадают, если равны или одно — начало другого длиной от {@value MIN_PREFIX} букв
     * («белтех» → «белтехсервис»). Поэтому «астр» не совпадает с «пиастр», а короткое имя («ли») — только точно.
     */
    static boolean wordsMatch(String normalizedQuery, String normalizedName) {
        List<String> q = words(normalizedQuery);
        List<String> n = words(normalizedName);
        if (q.isEmpty() || n.isEmpty()) {
            return false;
        }
        return allCovered(q, n) || allCovered(n, q);
    }

    private static boolean allCovered(List<String> what, List<String> by) {
        return what.stream().allMatch(w -> by.stream().anyMatch(b -> wordMatch(w, b)));
    }

    private static boolean wordMatch(String a, String b) {
        return a.equals(b)
                || (a.length() >= MIN_PREFIX && b.startsWith(a))
                || (b.length() >= MIN_PREFIX && a.startsWith(b));
    }

    private static List<String> words(String normalized) {
        return Arrays.stream(normalized.split(" ")).filter(w -> !w.isEmpty()).toList();
    }

    private static CounterpartyMatch byCount(String q, List<CounterpartyDto> matched, List<CounterpartyDto> all) {
        return switch (matched.size()) {
            case 0 -> new CounterpartyMatch.NotFound(q, candidates(normalize(q), all));
            case 1 -> new CounterpartyMatch.Found(matched.get(0));
            default -> new CounterpartyMatch.Ambiguous(q, matched);
        };
    }

    /** Нормализованное название: стеммированные слова через пробел. */
    public static String normalize(String s) {
        if (s == null) {
            return "";
        }
        String lower = s.toLowerCase(Locale.ROOT).replace('ё', 'е');
        return Arrays.stream(NON_WORD.split(lower))
                .filter(w -> !w.isEmpty() && !LEGAL_FORMS.contains(w))
                .map(CounterpartyResolver::stem)
                .collect(Collectors.joining(" "));
    }

    static String stem(String word) {
        if (word.length() <= 4 || !word.chars().allMatch(Character::isLetter)) {
            return word;
        }
        for (String ending : ENDINGS) {
            if (word.endsWith(ending) && word.length() - ending.length() >= MIN_STEM_LENGTH) {
                return word.substring(0, word.length() - ending.length());
            }
        }
        return word;
    }

    /** Подсказки для NotFound: сначала с наибольшим общим префиксом, затем по алфавиту. */
    private static List<CounterpartyDto> candidates(String nq, List<CounterpartyDto> all) {
        return all.stream()
                .sorted(Comparator.comparingInt((CounterpartyDto c) -> -commonPrefix(nq, normalize(c.name())))
                        .thenComparing(c -> c.name() == null ? "" : c.name()))
                .limit(MAX_CANDIDATES)
                .toList();
    }

    private static int commonPrefix(String a, String b) {
        int n = Math.min(a.length(), b.length());
        int i = 0;
        while (i < n && a.charAt(i) == b.charAt(i)) {
            i++;
        }
        return i;
    }
}
