package by.hack.agent.nlu;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Разбор запроса регулярками (DAY1 J1.2). Работает всегда: и при llm.enabled=false, и когда LLM
 * недоступна или вернула мусор. Поэтому демо не зависит от модели.
 *
 * Возвращает ту же форму, что LLM (контракт E): контрагент — как написал пользователь, без нормализации.
 */
@Component
public class FallbackParser {

    private static final int FLAGS = Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE | Pattern.UNICODE_CHARACTER_CLASS;
    /** Часовой пояс, в котором пользователь называет даты («10 ноября»). */
    private static final ZoneId DISPLAY_ZONE = ZoneId.of("Europe/Minsk");

    /**
     * Отказ: в начале фразы, в том числе после «да/ну» («да нет, не надо»). Отказ безопасен (в банк ничего
     * не уходит), поэтому проверяется раньше подтверждения и может быть шире.
     */
    private static final Pattern REJECT = Pattern.compile(
            "^(?:(?:да|ну|ой)[\\s,!.]+)?(нет|неа|отмена|отмени|отменить|не надо|не отправляй|не нужно|стоп)\\b", FLAGS);
    /**
     * Подтверждение: ВСЁ сообщение — короткое явное согласие. «Давай повторим платёж Ромашке»,
     * «Да, только сумму поставь 300», «Ок, а почему такая сумма?» подтверждением НЕ являются:
     * по ним подписался бы висящий черновик, которого пользователь в этот момент не подтверждал.
     * «ок» тоже нет: его часто пишут в смысле «понял», а не «отправляй».
     */
    private static final Pattern CONFIRM = Pattern.compile(
            "^(да|подтверждаю|подтверждаю отправку|подписываю|отправляй)[\\s.!]*$", FLAGS);
    private static final Pattern REPEAT = Pattern.compile("\\bповтор\\w*", FLAGS);
    /** «почему?», «объясни», «ок, а почему такая сумма?» → объяснение из трассы (DoD п.3). */
    private static final Pattern EXPLAIN = Pattern.compile("(?<!\\w)(почему|зачем|объясни\\w*|откуда)(?!\\w)", FLAGS);

    /**
     * Контрагент = текст после ПОСЛЕДНЕГО из слов «платёж/платеж/оплату/поставщику»
     * («повтори оплату поставщику Астра» → «Астра»). Жадное «.*» в начале выбирает последнее вхождение.
     */
    private static final Pattern COUNTERPARTY_AFTER = Pattern.compile(
            ".*\\b(?:платёж|платеж|оплату|поставщику)\\s+(.+)$", FLAGS);
    /** Служебные слова перед названием: «платёж для Астры», «платёж в адрес Астры». */
    private static final Pattern LEADING_FILLER = Pattern.compile(
            "^(?:(?:для|в адрес|контрагенту)\\s+)+", FLAGS);
    private static final Pattern TRAILING_PUNCT = Pattern.compile("[\\s.!?,;:]+$");
    private static final Pattern SPACE_BEFORE_PUNCT = Pattern.compile("\\s+([,.!?;:])");
    private static final Pattern SPACES = Pattern.compile("\\s+");

    /** Разделители тысяч: пробел, неразрывный, узкий неразрывный (U+202F) и тонкий (U+2009) пробелы. */
    private static final String THOUSANDS_SEP = "[ \\u00A0\\u202F\\u2009]";
    /**
     * Число как в тексте: со знаком, запятой или точкой. Разделитель тысяч допустим только в правильной
     * группировке: первая группа 1–3 цифры, дальше группы ровно по 3 («1 500», «300 500» = 300500).
     * «1500 500» и «300 50» — это два отдельных числа.
     */
    private static final String NUMBER = "(-?(?:\\d{1,3}(?:" + THOUSANDS_SEP + "\\d{3})+|\\d+)(?:[.,]\\d+)?)";
    private static final String CURRENCY = "(?:byn|руб\\w*|бел\\w*\\s+руб\\w*)(?!\\w)";
    /** Множитель после числа: «на 2 тысячи». Сумма тогда остаётся текстом («2 тысячи»), считать её не берёмся. */
    private static final String MULTIPLIER = "(тыс\\w*\\.?|млн\\.?|миллион\\w*)(?!\\w)";
    /** Сумма после «на» / «на сумму» / «сумма(у)»: «на 300», «на сумму 1 500,50 руб.». */
    private static final Pattern AMOUNT_PREFIXED = Pattern.compile(
            "(?<!\\w)(?:на\\s+(?:сумму\\s+)?|сумм[аеуы]\\s+)" + NUMBER
                    + "(?:\\s*" + MULTIPLIER + ")?(?:\\s*" + CURRENCY + ")?", FLAGS);
    /** Сумма с валютой после числа: «300 рублей», «300 BYN». */
    private static final Pattern AMOUNT_WITH_CURRENCY = Pattern.compile(
            "(?<![\\w\\-.,])" + NUMBER + "\\s*(?:" + MULTIPLIER + "\\s*)?" + CURRENCY, FLAGS);
    /** Число с множителем без «на» и валюты: «астре 2 тысячи» → «2 тысячи». */
    private static final Pattern AMOUNT_WITH_MULTIPLIER = Pattern.compile(
            "(?<![\\w\\-.,])" + NUMBER + "\\s*" + MULTIPLIER, FLAGS);
    /**
     * Число с символом-дробью и прочими числовыми символами Unicode (\p{No}): «½», «1½», «²». Это не цифры
     * (\d их не видит), поэтому без отдельного правила «астре ½» терялось бы молча. Сумма остаётся текстом.
     */
    private static final Pattern OTHER_NUMBER = Pattern.compile(
            "(?<![\\w\\-.,])(-?(?:\\d+\\u2044\\d+|\\d*\\p{No}+))(?![\\w\\-])", FLAGS);
    /** Отдельно стоящее число: не внутри слова, не через дефис («Астра-500», «астре2»). */
    private static final Pattern BARE_NUMBER = Pattern.compile("(?<![\\w\\-.,])" + NUMBER + "(?![\\w\\-])", FLAGS);

    /** Числительные словами: «триста», «две тысячи», «полторы тысячи», «ноль». */
    private static final String NUMWORD = "(?:ноль|нул\\w*|один|одна|одну|одного|одной|два|две|двух|три|тр[её]х|четыре|четыр[её]х"
            + "|пять|пяти|шесть|шести|семь|семи|восемь|восьми|девять|девяти|десять|десяти|\\w{2,}надцат[ьи]"
            + "|двадцат[ьи]|тридцат[ьи]|сорока?|пятьдесят|пятидесяти|шестьдесят|шестидесяти|семьдесят|семидесяти"
            + "|восемьдесят|восьмидесяти|девяност[оа]|сто|ста|двести|двухсот|триста|тр[её]хсот|четыреста"
            + "|четыр[её]хсот|пятьсот|пятисот|шестьсот|шестисот|семьсот|семисот|восемьсот|восьмисот|девятьсот"
            + "|девятисот|тысяч[аиу]?|миллион(?:а|ов)?|полтора|полторы)(?!\\w)";
    private static final String NUMWORDS = NUMWORD + "(?:\\s+" + NUMWORD + ")*";
    /**
     * Сумма словами или просьба её изменить. Группа с непустым значением — текст суммы для слота amount:
     * «на триста» → «триста», «на две тысячи рублей», «на другую сумму» → «другую сумму», «в два раза больше»,
     * «половину», любое упоминание «сумм*», числительные в конце фразы («астре триста»).
     */
    private static final Pattern WORD_AMOUNT = Pattern.compile("(?<!\\w)(?:"
            + "на\\s+(?:сумму\\s+)?(" + NUMWORDS + "(?:\\s+" + CURRENCY + ")?)"
            + "|(" + NUMWORDS + "\\s+" + CURRENCY + ")"
            + "|(?:(?:на|с|со)\\s+)?((?:другую|другой|иную|иной|новую|новой|большую|большей|меньшую|меньшей)\\s+сумм\\w*)"
            + "|(?:на\\s+)?((?:в\\s+\\S+\\s+раза?\\s+)?(?:больше|меньше)|половин\\w*)"
            + "|(сумм\\w*)"
            + "|(" + NUMWORDS + ")(?=[\\s.!?]*$)"
            + ")(?!\\w)", FLAGS);
    /**
     * «на ту же сумму», «с прежней суммой», «сумма та же», «сумму не меняй», «без изменения суммы» — подтверждают
     * прежнюю сумму, а не меняют её. Но с отрицанием перед ними («но не на ту же сумму») — это просьба сменить
     * сумму, см. NEGATION_BEFORE.
     */
    private static final Pattern SAME_AMOUNT = Pattern.compile("(?<!\\w)(?:"
            + "(?:(?:на|с|со)\\s+)?(?:ту\\s+же|той\\s+же|такую\\s+же|такой\\s+же|ту\\s+самую|прежн\\w+|старую|старой)\\s+сумм\\w*"
            + "|сумм\\w*\\s+(?<neg>не\\s+)?(?:та\\s+же|такая\\s+же|прежняя|старая)"
            + "|сумм\\w*\\s+не\\s+(?:меня|измен|трога)\\w*"
            + "|не\\s+(?:меня|измен|трога)\\w*\\s+сумм\\w*"
            + "|без\\s+изменени\\w*\\s+сумм\\w*"
            + ")(?!\\w)", FLAGS);
    /** Отрицание прямо перед «той же суммой»: «не на ту же сумму», «но не с прежней суммой», «ни на ту же сумму». */
    private static final Pattern NEGATION_BEFORE = Pattern.compile("(?<!\\w)(?:не|ни)\\s+$", FLAGS);

    private static final String MONTH = "(январ\\w*|феврал\\w*|март\\w*|апрел\\w*|ма[йяе]|июн\\w*|июл\\w*|август\\w*"
            + "|сентябр\\w*|октябр\\w*|ноябр\\w*|декабр\\w*)";
    /** Дата словами: «(от) 10 ноября (2026 года)». Число перед месяцем — это день, а не сумма. */
    private static final Pattern DATE_WORDS = Pattern.compile("(?<![\\w\\-.,])(?:(?:от|за)\\s+)?(\\d{1,2})\\s+" + MONTH
            + "(?:\\s+(\\d{4})(?:\\s*(?:года|год|г\\.?)(?!\\w))?)?(?!\\w)", FLAGS);
    /** Дата цифрами только с годом: «(от) 10.11.2026». Без года «10.11» неотличимо от суммы 10.11. */
    private static final Pattern DATE_NUMERIC = Pattern.compile(
            "(?<![\\w\\-.,])(?:(?:от|за)\\s+)?(\\d{1,2})\\.(\\d{1,2})\\.(\\d{4}|\\d{2})(?![\\w.,])", FLAGS);
    /**
     * Номер документа явно: «№ 2026111», «номер 15», «платёж N 15», «N.15». У латинской N обязателен пробел или
     * точка перед цифрами: «N1 Group», «N2 Logistic» — это названия, а не номера.
     */
    private static final Pattern DOC_REF = Pattern.compile(
            "(?<!\\w)(?:(?:№|номер\\w*)\\s*(\\d+)|n(?:\\s+|\\.\\s*)(\\d+))(?![\\w\\-])", FLAGS);
    /** 9 цифр (после удаления разделителей) — это УНП получателя, а не сумма. */
    private static final Pattern UNP_LIKE = Pattern.compile("\\d{9}");
    /** 7 и больше цифр подряд без разделителей и дробной части (кроме УНП) — номер документа, а не сумма. */
    private static final Pattern DOC_NUMBER_LIKE = Pattern.compile("\\d{7,}");

    private final Clock clock;
    private final OperationParser operations;

    public FallbackParser() {
        this(Clock.systemUTC());
    }

    @Autowired
    public FallbackParser(Clock clock) {
        this.clock = clock;
        this.operations = new OperationParser(this::today);
    }

    public ParsedRequest parse(String text) {
        if (text == null || text.isBlank()) {
            return ParsedRequest.of(Intent.UNKNOWN);
        }
        String t = text.strip();
        if (REJECT.matcher(t).find()) {
            return ParsedRequest.of(Intent.REJECT);
        }
        if (isExplicitConfirmation(t)) {
            return ParsedRequest.of(Intent.CONFIRM);
        }
        if (REPEAT.matcher(t).lookingAt() || (REPEAT.matcher(t).find() && !EXPLAIN.matcher(t).find())) {
            return parseRepeat(t);
        }
        if (EXPLAIN.matcher(t).find()) {
            return ParsedRequest.of(Intent.EXPLAIN);
        }
        Intent operation = OperationParser.detect(t);
        if (operation != null) {
            return operations.parse(operation, t);
        }
        return ParsedRequest.of(Intent.UNKNOWN);
    }

    /**
     * Слоты сообщения, которое продолжает уточнение без явного интента («5000 астре, оплата по договору»):
     * intent = UNKNOWN, слоты по контракту E. Вызывает AgentService, когда в сессии ждёт уточнение.
     */
    public ParsedRequest parseContinuation(String text) {
        if (text == null || text.isBlank()) {
            return ParsedRequest.of(Intent.UNKNOWN);
        }
        return operations.continuation(text.strip());
    }

    /**
     * Является ли сообщение целиком явным подтверждением. Это проверка ИСХОДНОГО текста, её вызывает
     * AgentService перед подтверждением в чате независимо от того, кто разбирал запрос (регулярки или LLM):
     * интент CONFIRM от модели сам по себе запись в банк не запускает.
     */
    public static boolean isExplicitConfirmation(String text) {
        if (text == null) {
            return false;
        }
        String t = text.strip();
        return !REJECT.matcher(t).find() && CONFIRM.matcher(t).matches();
    }

    /**
     * Разбор повтора платежа (R2). Главное правило: ни одно указание на сумму не теряется молча. Иначе получатель
     * («астре 300», «астре на триста») находился бы по словам, и черновик собирался бы со старой суммой — допущение
     * «прежняя сумма» выдавалось бы за желание пользователя (красная линия 3). Всё, что похоже на сумму, уходит в
     * amount, и SlotValidator отвечает уточнением «повторить могу только с прежней суммой».
     *
     * Порядок: из текста по очереди вырезаются (заменяются пробелами, чтобы не сдвигать позиции):
     * 1. «на ту же сумму», «сумма та же» — подтверждение прежней суммы, слота не даёт;
     * 2. даты («10 ноября», «от 10.11.2026») → dateFrom/dateTo; число перед месяцем — день, а не сумма;
     * 3. явный номер документа («№ 2026111») → documentRef;
     * 4. сумма с «на»/«сумма»/валютой («на 300», «300 руб») и сумма словами или просьба её изменить
     *    («на триста», «на другую сумму», «в два раза больше»);
     * 5. любое отдельно стоящее число в ЛЮБОМ месте фразы («300 повтори платёж астре», «повтори 300 платёж астре»,
     *    «астре 300 пожалуйста»): 9 цифр — УНП (остаётся получателем), 7+ цифр без разделителей — номер
     *    документа (documentRef), остальное — сумма.
     * Остаток текста после последнего «платёж/оплату/поставщику» — получатель.
     *
     * Пограничные случаи:
     * - несколько сумм («астре 1500 500», «на 300 … на 500») → amount = все через запятую («1500, 500»): это не число,
     *   SlotValidator всё равно ответит уточнением и покажет, что именно мы увидели;
     * - «300 500» — правильная группировка тысяч, это одно число 300500 (как «1 500»); «1500 500» и «300 50» — нет;
     * - цифры внутри слова, через дефис или внутри кавычек («Астра-500», «астре2», «"Альфа 2000"») — часть названия;
     * - число в названии без кавычек («повтори платёж Альфа 2000») считается суммой: для повтора безопаснее
     *   переспросить, чем молча отбросить число, которое могло быть новой суммой. Чтобы повторить платёж такому
     *   получателю, достаточно взять название в кавычки или назвать УНП. То же для числительных в конце фразы;
     * - дата без года — ближайшая прошедшая (не позже сегодняшнего дня по Минску); несуществующая дата («31 ноября»)
     *   попадает в dateFrom как текст, и SlotValidator ответит «дата не распознана».
     */
    private ParsedRequest parseRepeat(String t) {
        char[] work = t.toCharArray();
        boolean[] quoted = quotedMask(t);
        List<String> amounts = new ArrayList<>();
        List<String> dates = new ArrayList<>();
        String documentRef = null;

        for (Matcher m = SAME_AMOUNT.matcher(t); m.find(); ) {
            Matcher neg = NEGATION_BEFORE.matcher(t.substring(0, m.start()));
            boolean negBefore = neg.find();
            if (negBefore || m.group("neg") != null) {
                // «но не на ту же сумму», «сумма не та же» — просьба сменить сумму: в amount текстом,
                // SlotValidator переспросит
                int start = negBefore ? neg.start() : m.start();
                if (blankIfFree(work, quoted, start, m.end())) {
                    amounts.add(SPACES.matcher(t.substring(start, m.end())).replaceAll(" "));
                }
            } else {
                blankIfFree(work, quoted, m.start(), m.end());
            }
        }
        for (Pattern p : List.of(DATE_WORDS, DATE_NUMERIC)) {
            Matcher m = p.matcher(new String(work));
            while (m.find()) {
                if (blankIfFree(work, quoted, m.start(), m.end())) {
                    dates.add(p == DATE_WORDS ? wordDate(m) : numericDate(m));
                }
            }
        }
        Matcher ref = DOC_REF.matcher(new String(work));
        while (ref.find()) {
            if (documentRef == null && blankIfFree(work, quoted, ref.start(), ref.end())) {
                documentRef = ref.group(1) != null ? ref.group(1) : ref.group(2);
            }
        }
        // дроби «½», «1½» — раньше цифровых правил, иначе «на 1½» распалось бы на «1» и «½»
        Matcher other = OTHER_NUMBER.matcher(new String(work));
        while (other.find()) {
            if (blankIfFree(work, quoted, other.start(), other.end())) {
                amounts.add(other.group(1));
            }
        }
        for (Pattern p : List.of(AMOUNT_PREFIXED, AMOUNT_WITH_CURRENCY, AMOUNT_WITH_MULTIPLIER)) {
            Matcher m = p.matcher(new String(work));
            while (m.find()) {
                if (blankIfFree(work, quoted, m.start(), m.end())) {
                    String number = normalizeAmount(m.group(1));
                    // точка сокращения «тыс.» — не часть текста суммы: «2 тыс. руб» → «2 тыс»
                    amounts.add(m.group(2) == null ? number : number + " " + m.group(2).replaceFirst("\\.$", ""));
                }
            }
        }
        Matcher words = WORD_AMOUNT.matcher(new String(work));
        while (words.find()) {
            if (blankIfFree(work, quoted, words.start(), words.end())) {
                amounts.add(SPACES.matcher(firstGroup(words)).replaceAll(" "));
            }
        }
        Matcher bare = BARE_NUMBER.matcher(new String(work));
        while (bare.find()) {
            String raw = bare.group(1);
            String compact = normalizeAmount(raw);
            if (quoted[bare.start()] || UNP_LIKE.matcher(compact).matches()) {
                continue; // часть названия в кавычках или УНП получателя
            }
            blankIfFree(work, quoted, bare.start(), bare.end());
            if (DOC_NUMBER_LIKE.matcher(raw).matches() && documentRef == null) {
                documentRef = raw;
            } else {
                amounts.add(compact);
            }
        }

        String rest = SPACES.matcher(new String(work)).replaceAll(" ").strip();
        rest = SPACE_BEFORE_PUNCT.matcher(rest).replaceAll("$1");
        String amount = amounts.isEmpty() ? null : String.join(", ", amounts);
        String dateFrom = dates.isEmpty() ? null : dates.get(0);
        String dateTo = dates.isEmpty() ? null : dates.get(dates.size() - 1);
        return new ParsedRequest(Intent.REPEAT_PAYMENT, counterparty(rest), amount, null, dateFrom, dateTo, documentRef);
    }

    /** Символы внутри кавычек «…», "…", “…”, „…“ (включая сами кавычки) — это название, его не режем. */
    private static boolean[] quotedMask(String t) {
        boolean[] mask = new boolean[t.length() + 1];
        boolean straight = false;
        int guillemets = 0;
        for (int i = 0; i < t.length(); i++) {
            char c = t.charAt(i);
            boolean opening = c == '«' || c == '“' || c == '„';
            boolean closing = c == '»' || c == '”';
            if (c == '"') {
                straight = !straight;
                mask[i] = true;
                continue;
            }
            if (opening) {
                guillemets++;
            }
            mask[i] = straight || guillemets > 0;
            if (closing && guillemets > 0) {
                guillemets--;
            }
        }
        return mask;
    }

    /** Заменяет участок пробелами, если он не задевает текст в кавычках и ещё не вырезан. */
    private static boolean blankIfFree(char[] work, boolean[] quoted, int start, int end) {
        for (int i = start; i < end; i++) {
            if (quoted[i]) {
                return false;
            }
        }
        for (int i = start; i < end; i++) {
            work[i] = ' ';
        }
        return true;
    }

    private static String firstGroup(Matcher m) {
        for (int g = 1; g <= m.groupCount(); g++) {
            if (m.group(g) != null) {
                return m.group(g);
            }
        }
        return m.group();
    }

    private String wordDate(Matcher m) {
        int month = monthNumber(m.group(2));
        return isoDate(Integer.parseInt(m.group(1)), month, m.group(3), m.group().strip());
    }

    private String numericDate(Matcher m) {
        int day = Integer.parseInt(m.group(1));
        int month = Integer.parseInt(m.group(2));
        String raw = m.group().strip();
        if (m.group(3).length() == 4) {
            return isoDate(day, month, m.group(3), raw);
        }
        // двузначный год — текущий век; на век назад только если дата дальше года в будущем:
        // «10.11.99» → 1999 (а не 2099), но «10.12.26» при сегодня 02.12.2026 → 2026, а не 1926
        int yy = Integer.parseInt(m.group(3));
        LocalDate today = today();
        int year = today.getYear() / 100 * 100 + yy;
        try {
            LocalDate date = LocalDate.of(year, month, day);
            return (date.isAfter(today.plusYears(1)) ? LocalDate.of(year - 100, month, day) : date).toString();
        } catch (DateTimeException e) {
            return raw;
        }
    }

    /**
     * Дата YYYY-MM-DD (контракт E). Год не назван — ближайшая прошедшая существующая дата: повторяют уже
     * сделанный платёж («29 февраля» в 2026 → 2024-02-29). Несуществующая дата («31 ноября») возвращается
     * текстом как есть — её отклонит SlotValidator.
     */
    private String isoDate(int day, int month, String year, String raw) {
        try {
            if (year != null) {
                return LocalDate.of(Integer.parseInt(year), month, day).toString();
            }
        } catch (DateTimeException e) {
            return raw;
        }
        LocalDate today = today();
        // 8 лет назад гарантированно захватывают високосный год
        for (int y = today.getYear(); y >= today.getYear() - 8; y--) {
            try {
                LocalDate date = LocalDate.of(y, month, day);
                if (!date.isAfter(today)) {
                    return date.toString();
                }
            } catch (DateTimeException e) {
                // в этом году такой даты нет (29 февраля) — пробуем предыдущий
            }
        }
        return raw;
    }

    private LocalDate today() {
        return LocalDate.now(clock.withZone(DISPLAY_ZONE));
    }

    private static int monthNumber(String word) {
        String w = word.toLowerCase(Locale.ROOT);
        // «мар» стоит раньше «ма», поэтому «марта» не примется за май
        String[] stems = {"янв", "фев", "мар", "апр", "ма", "июн", "июл", "авг", "сен", "окт", "ноя", "дек"};
        for (int i = 0; i < stems.length; i++) {
            if (w.startsWith(stems[i])) {
                return i + 1;
            }
        }
        return 0;
    }

    /** Контракт E: сумма строкой «как в тексте, с точкой, включая минус», без разделителей тысяч. */
    private static String normalizeAmount(String raw) {
        return raw.replaceAll(THOUSANDS_SEP, "").replace(',', '.');
    }

    private static String counterparty(String text) {
        Matcher m = COUNTERPARTY_AFTER.matcher(text);
        if (!m.matches()) {
            return null;
        }
        String cp = LEADING_FILLER.matcher(m.group(1).strip()).replaceFirst("");
        cp = TRAILING_PUNCT.matcher(cp).replaceFirst("").strip();
        return cp.isEmpty() ? null : cp;
    }
}
