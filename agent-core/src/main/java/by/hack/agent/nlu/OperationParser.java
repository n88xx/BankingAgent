package by.hack.agent.nlu;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Разбор регулярками интентов, кроме повтора / подтверждения / отказа / «почему» (их разбирает FallbackParser):
 * CREATE_PAYMENT, FIND_PAYMENT, BALANCE, FORECAST, STATUS_CHECK, и продолжение уточнения без интента
 * («5000 астре, оплата по договору»). Слоты по контракту E: counterparty как в тексте, amount строкой
 * с точкой и минусом, purpose, dateFrom/dateTo (YYYY-MM-DD от today по Минску), documentRef.
 *
 * Значения не проверяются (это делает SlotValidator): «-500» остаётся «-500», «1500, 500» — строкой с двумя числами.
 * Найденные части фразы заменяются пробелами в рабочей копии, остаток — получатель.
 */
final class OperationParser {

    private static final int FLAGS = Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE | Pattern.UNICODE_CHARACTER_CLASS;

    private static Pattern words(String regex) {
        return Pattern.compile("(?<!\\w)(?:" + regex + ")(?!\\w)", FLAGS);
    }

    // ------------------------------------------------------------------ интенты (порядок проверки важен)

    /** Прогноз: «хватит ли денег», «до конца месяца», «прогноз», «уйду ли в минус». */
    static final Pattern FORECAST = words("хватит|хватает|хватит\\s+ли|не\\s+хватит|прогноз\\w*|спрогнозир\\w*"
            + "|до\\s+конца\\s+(?:месяца|недели)|уйд[уём]\\w*\\s+(?:ли\\s+)?в\\s+минус|в\\s+минус");
    /** Статус: «что с платежом», «статус», «прошёл ли», «исполнен ли», «дошёл ли». */
    static final Pattern STATUS = words("что\\s+с\\s+(?:моим\\s+|нашим\\s+|этим\\s+|последним\\s+)?(?:платеж\\w*|платёж\\w*|документ\\w*|переводом)"
            + "|статус\\w*|прош[её]л\\s+ли|дош[её]л\\s+ли|исполнен\\s+ли|принят\\s+ли|где\\s+(?:мой\\s+)?(?:платеж|платёж)");
    /** Новый платёж: повелительные формы, а не «переводили» / «заплатил» (это поиск). */
    static final Pattern CREATE = words("переведи|переведите|перевести|перекинь|перекиньте|перечисли|перечислите|перечислить"
            + "|оплати|оплатите|оплатить|заплати|заплатите|заплатить|отправь|отправьте|отправить"
            + "|(?:сделай|сделайте|создай|создайте|подготовь|подготовьте|оформи|оформите|составь|составьте|сформируй|сформируйте)"
            + "(?:\\s+(?:нов\\w*|черновик\\w*|платёжн\\w*|платежн\\w*))*\\s+(?:платеж\\w*|платёж\\w*|платежк\\w*|платёжк\\w*|перевод\\w*|поручени\\w*|черновик\\w*)"
            + "|черновик\\w*\\s+(?:(?:нов\\w*|платёжн\\w*|платежн\\w*)\\s+)*(?:платеж\\w*|платёж\\w*|платежк\\w*|платёжк\\w*|перевод\\w*|поручени\\w*)"
            + "|нов(?:ый|ую|ое)\\s+(?:платеж|платёж|платежк\\w*|платёжк\\w*|перевод|поручение)");
    /** Поиск: «найди», «покажи платёж», «когда платили», «последний платёж X», «история платежей». */
    static final Pattern FIND = words("найди|найти|поищи|покажи|показать|когда\\s+(?:мы\\s+|я\\s+)?(?:платил\\w*|оплачивал\\w*|переводил\\w*)"
            + "|история\\s+платеж\\w*|последний\\s+(?:платеж|платёж)|платежи|сколько\\s+(?:мы\\s+|я\\s+)?(?:платил\\w*|заплатил\\w*)");
    /** Остаток: «остаток», «баланс», «сколько денег», «сколько на счету». */
    static final Pattern BALANCE = words("остат\\w*|баланс\\w*|сколько\\s+(?:у\\s+меня\\s+|у\\s+нас\\s+)?(?:денег|средств)"
            + "|сколько\\s+на\\s+сч[её]т\\w*|что\\s+на\\s+сч[её]т\\w*");

    // ------------------------------------------------------------------ слоты

    private static final String THOUSANDS_SEP = "[ \\u00A0\\u202F\\u2009]";
    private static final String NUMBER = "((?:-|−|минус\\s*)?(?:\\d{1,3}(?:" + THOUSANDS_SEP + "\\d{3})+|\\d+)(?:[.,]\\d+)?)";
    private static final String CURRENCY = "(?:byn|руб\\w*|р\\.|бел\\w*\\s+руб\\w*)(?!\\w)";
    private static final String MULTIPLIER = "(тыс\\w*\\.?|т\\.|млн\\.?|миллион\\w*)";
    /** Сумма: «на (сумму) 5 000,50 руб», «-500», «2 тыс.», «сумма 300». */
    private static final Pattern AMOUNT = Pattern.compile("(?<![\\w\\-.,№])(?:на\\s+(?:сумму\\s+)?|сумм[аеуы]\\s+)?"
            + NUMBER + "(?:\\s*" + MULTIPLIER + "(?!\\w))?(?:\\s*" + CURRENCY + ")?(?![\\w\\-])", FLAGS);
    private static final Pattern UNP_LIKE = Pattern.compile("\\d{9}");
    private static final Pattern DOC_REF = Pattern.compile(
            "(?<!\\w)(?:(?:№|номер\\w*)\\s*(\\d+)|n(?:\\s+|\\.\\s*)(\\d+))(?![\\w\\-])", FLAGS);
    private static final Pattern LONG_NUMBER = Pattern.compile("(?<![\\w\\-.,])(\\d{7,})(?![\\w\\-.,])");

    /** Назначение явно: «назначение: …», «с назначением …». */
    private static final Pattern PURPOSE_EXPLICIT = Pattern.compile(
            "(?<!\\w)(?:с\\s+назначением|назначени[ея])\\s*[:\\-—]?\\s*(.+)$", FLAGS);
    /** Назначение по типичному началу: «оплата …», «за услуги», «по договору № 5», «в счёт …», «аренда …». */
    private static final Pattern PURPOSE_START = Pattern.compile("(?<!\\w)((?:"
            + "(?:оплата|предоплата|аванс|аренда|возврат|в\\s+сч[её]т)(?!\\w)"
            + "|за\\s+(?!вс[её]\\s+время|прошл|последн|этот|текущ|\\d)(?!(?:январ|феврал|март|апрел|ма[йяе]|июн|июл|август"
            + "|сентябр|октябр|ноябр|декабр))"
            + "|по\\s+(?:договор\\w*|сч[её]т\\w*|сч\\.|акт\\w*|накладн\\w*|контракт\\w*|инвойс\\w*)(?!\\w))"
            + ".*)$", FLAGS);

    private static final String MONTH = "(январ\\w*|феврал\\w*|март\\w*|апрел\\w*|ма[йяе]|июн\\w*|июл\\w*|август\\w*"
            + "|сентябр\\w*|октябр\\w*|ноябр\\w*|декабр\\w*)";
    private static final Pattern ALL_TIME = words("за\\s+вс[её]\\s+время|за\\s+всю\\s+историю");
    private static final Pattern THIS_MONTH = words("(?:за|в)\\s+(?:этот|этом|текущий|текущем|нынешний)\\s+месяц\\w*");
    private static final Pattern LAST_MONTH = words("(?:за|в)\\s+(?:прошл|предыдущ)\\w+\\s+месяц\\w*");
    private static final Pattern THIS_YEAR = words("(?:с\\s+начала|за\\s+этот|в\\s+этом|за\\s+текущий)\\s+год\\w*");
    private static final Pattern THIS_MONTH_START = words("с\\s+начала\\s+месяца");
    private static final Pattern LAST_N = words("за\\s+(?:последн\\w+\\s+)?(\\d+|один|одну|два|две|три|четыре|пять|шесть|полгода)?\\s*"
            + "(месяц\\w*|недел\\w*|дн\\w*|день|год\\w*|полгода)");
    private static final Pattern MONTH_NAME = Pattern.compile("(?<!\\w)(?:(?:за|в)\\s+)?" + MONTH
            + "(?:\\s+(\\d{4})(?:\\s*(?:года|год|г\\.?)(?!\\w))?)?(?!\\w)", FLAGS);
    private static final Pattern END_OF_MONTH = words("(?:до|к)\\s+конц[ау]\\s+месяца");
    private static final Pattern END_OF_WEEK = words("(?:до|к)\\s+конц[ау]\\s+недели");
    private static final Pattern DATE_WORDS = Pattern.compile("(?<![\\w\\-.,])(?:(с|по|до|от|за|на)\\s+)?(\\d{1,2})\\s+" + MONTH
            + "(?:\\s+(\\d{4})(?:\\s*(?:года|год|г\\.?)(?!\\w))?)?(?!\\w)", FLAGS);
    private static final Pattern DATE_NUMERIC = Pattern.compile(
            "(?<![\\w\\-.,])(?:(с|по|до|от|за|на)\\s+)?(\\d{1,2})\\.(\\d{1,2})\\.(\\d{4})(?![\\w.,])", FLAGS);

    /** Слова, которые не являются получателем. */
    private static final Pattern FILLER = words("пожалуйста|плиз|срочно|сейчас|сегодня|мне|нам|мой|моим|мои|моих|мою|моего"
            + "|наш|нашим|наши|деньги|денег|денежки|средства|средств|сумму|сумма|на\\s+сч[её]т|в\\s+адрес|для|контрагенту|получателю"
            + "|поставщику|последний|последние|последнего|последнюю|все|всё|ли|был|была|были|ещё|еще|пусть|какой|какие|когда|мы|я"
            + "|платеж\\w*|платёж\\w*|платежк\\w*|платёжк\\w*|платёжн\\w*|платежн\\w*|поручени\\w*|черновик\\w*"
            + "|оплат[уы]|перевод\\w*|документ\\w*|и|а|ну|давай|давайте|можно|можешь|надо|нужно|хочу|бы");

    private final Supplier<LocalDate> today;

    OperationParser(Supplier<LocalDate> today) {
        this.today = today;
    }

    /** Интент по ключевым словам или null, если ни одно правило не сработало. */
    static Intent detect(String t) {
        if (FORECAST.matcher(t).find()) {
            return Intent.FORECAST;
        }
        if (STATUS.matcher(t).find()) {
            return Intent.STATUS_CHECK;
        }
        if (CREATE.matcher(t).find()) {
            return Intent.CREATE_PAYMENT;
        }
        // остаток раньше поиска: «покажи остаток» — это не поиск платежа
        if (BALANCE.matcher(t).find()) {
            return Intent.BALANCE;
        }
        if (FIND.matcher(t).find()) {
            return Intent.FIND_PAYMENT;
        }
        return null;
    }

    ParsedRequest parse(Intent intent, String t) {
        Work w = new Work(t);
        return switch (intent) {
            case CREATE_PAYMENT -> payment(intent, w, CREATE);
            case FIND_PAYMENT, STATUS_CHECK -> search(intent, w);
            case FORECAST -> forecast(w);
            case BALANCE -> ParsedRequest.of(Intent.BALANCE);
            default -> ParsedRequest.of(intent);
        };
    }

    /**
     * Продолжение уточнения без интента («5000 астре, оплата по договору», «астре», «с 10 по 20 ноября»):
     * те же слоты, что у платежа, плюс даты и номер документа; intent = UNKNOWN. null-слоты — не названо.
     */
    ParsedRequest continuation(String t) {
        Work w = new Work(t);
        Period p = period(w, false);
        String ref = docRef(w);
        ParsedRequest r = payment(Intent.UNKNOWN, w, null);
        return new ParsedRequest(Intent.UNKNOWN, r.counterparty(), r.amount(), r.purpose(), p.from, p.to, ref);
    }

    // ------------------------------------------------------------------ по интентам

    private ParsedRequest payment(Intent intent, Work w, Pattern verb) {
        if (verb != null) {
            w.blankAll(verb);
        }
        String purpose = purpose(w);
        String amount = amounts(w);
        String cp = counterparty(w.rest(), false);
        return new ParsedRequest(intent, cp, amount, purpose, null, null, null);
    }

    private ParsedRequest search(Intent intent, Work w) {
        w.blankAll(intent == Intent.STATUS_CHECK ? STATUS : FIND);
        Period p = period(w, false);
        String ref = docRef(w);
        String cp = counterparty(w.rest(), true);
        return new ParsedRequest(intent, cp, null, null, p.from, p.to, ref);
    }

    private ParsedRequest forecast(Work w) {
        Period p = period(w, true);
        return new ParsedRequest(Intent.FORECAST, null, null, null, p.from, p.to, null);
    }

    // ------------------------------------------------------------------ слоты

    private static String purpose(Work w) {
        for (Pattern p : List.of(PURPOSE_EXPLICIT, PURPOSE_START)) {
            Matcher m = p.matcher(w.text());
            if (m.find()) {
                String value = clean(w.original.substring(m.start(1), m.end(1)));
                w.blank(m.start(), m.end());
                return value.isEmpty() ? null : value;
            }
        }
        return null;
    }

    private static String amounts(Work w) {
        List<String> found = new ArrayList<>();
        Matcher m = AMOUNT.matcher(w.text());
        while (m.find()) {
            String raw = m.group(1);
            String compact = raw.replaceAll(THOUSANDS_SEP, "");
            if (UNP_LIKE.matcher(compact).matches()) {
                continue; // УНП получателя, остаётся в тексте как получатель
            }
            w.blank(m.start(), m.end());
            found.add(normalizeAmount(raw, m.group(2)));
        }
        return found.isEmpty() ? null : String.join(", ", found);
    }

    /** «−500», «минус 500» → «-500»; «1 500,50» → «1500.50»; «2 тыс» → «2000»; «1,5 млн» → «1500000». */
    static String normalizeAmount(String raw, String multiplier) {
        String s = raw.replaceAll(THOUSANDS_SEP, "").replace('−', '-').replace(',', '.');
        s = s.replaceFirst("(?iu)^минус\\s*", "-");
        if (multiplier == null) {
            return s;
        }
        String mult = multiplier.toLowerCase(Locale.ROOT);
        try {
            java.math.BigDecimal value = new java.math.BigDecimal(s);
            java.math.BigDecimal factor = mult.startsWith("млн") || mult.startsWith("миллион")
                    ? java.math.BigDecimal.valueOf(1_000_000) : java.math.BigDecimal.valueOf(1_000);
            return value.multiply(factor).stripTrailingZeros().toPlainString();
        } catch (NumberFormatException e) {
            return s + " " + multiplier;
        }
    }

    private static String docRef(Work w) {
        Matcher m = DOC_REF.matcher(w.text());
        if (m.find()) {
            w.blank(m.start(), m.end());
            return m.group(1) != null ? m.group(1) : m.group(2);
        }
        Matcher l = LONG_NUMBER.matcher(w.text());
        while (l.find()) {
            if (!UNP_LIKE.matcher(l.group(1)).matches()) {
                w.blank(l.start(), l.end());
                return l.group(1);
            }
        }
        return null;
    }

    /**
     * Получатель — то, что осталось после вырезания интента, суммы, назначения, дат и служебных слов.
     * afterKeyword — для поиска и статуса: «найди последний платёж астра» → берём текст после «платёж».
     */
    private static String counterparty(String rest, boolean afterKeyword) {
        String r = rest;
        if (afterKeyword) {
            Matcher m = Pattern.compile(".*(?<!\\w)(?:платеж\\w*|платёж\\w*|платил\\w*|оплачивал\\w*|переводил\\w*|оплату|документ\\w*)(?!\\w)(.*)$",
                    FLAGS).matcher(r);
            if (m.matches()) {
                r = m.group(1);
            }
        }
        r = FILLER.matcher(r).replaceAll(" ");
        r = clean(r);
        r = r.replaceAll("^(?:(?:на|в|к|у|по|с|от|за|до)\\s+)+", "").replaceAll("(?:\\s+(?:на|в|к|у|по|с|от|за|до))+$", "");
        r = clean(r);
        return r.isEmpty() ? null : r;
    }

    private static String clean(String s) {
        String r = s.replaceAll("[\\s\\u00A0]+", " ").strip();
        r = r.replaceAll("^[\\s,.;:!?\\-—]+", "").replaceAll("[\\s,.;:!?\\-—]+$", "");
        r = r.replaceAll("\\s+([,.!?;:])", "$1");
        return r.strip();
    }

    // ------------------------------------------------------------------ периоды

    private record Period(String from, String to) {
        static final Period NONE = new Period(null, null);
    }

    /**
     * Период от today (Минск). future=true — для прогноза: дата без года ближайшая будущая («до 15 декабря»),
     * иначе ближайшая прошедшая («за октябрь» в декабре → октябрь этого года, в январе — прошлого).
     */
    private Period period(Work w, boolean future) {
        LocalDate now = today.get();
        if (w.blankFirst(ALL_TIME) != null) {
            return Period.NONE;
        }
        if (w.blankFirst(END_OF_MONTH) != null) {
            return new Period(null, now.with(TemporalAdjusters.lastDayOfMonth()).toString());
        }
        if (w.blankFirst(END_OF_WEEK) != null) {
            return new Period(null, now.with(TemporalAdjusters.nextOrSame(DayOfWeek.SUNDAY)).toString());
        }
        if (w.blankFirst(THIS_MONTH) != null || w.blankFirst(THIS_MONTH_START) != null) {
            return new Period(now.withDayOfMonth(1).toString(), now.toString());
        }
        if (w.blankFirst(LAST_MONTH) != null) {
            LocalDate first = now.minusMonths(1).withDayOfMonth(1);
            return new Period(first.toString(), first.with(TemporalAdjusters.lastDayOfMonth()).toString());
        }
        if (w.blankFirst(THIS_YEAR) != null) {
            return new Period(now.withDayOfYear(1).toString(), now.toString());
        }
        Matcher n = w.blankFirst(LAST_N);
        if (n != null) {
            int count = count(n.group(1));
            String unit = n.group(2).toLowerCase(Locale.ROOT);
            LocalDate from = unit.startsWith("полгода") || "полгода".equals(n.group(1)) ? now.minusMonths(6)
                    : unit.startsWith("месяц") ? now.minusMonths(count)
                    : unit.startsWith("недел") ? now.minusWeeks(count)
                    : unit.startsWith("год") ? now.minusYears(count)
                    : now.minusDays(count);
            return new Period(from.toString(), now.toString());
        }
        // конкретные даты: «с 1 по 15 ноября», «10.11.2026», «до 15 декабря»
        List<String[]> dates = new ArrayList<>();
        for (Pattern p : List.of(DATE_WORDS, DATE_NUMERIC)) {
            Matcher m = p.matcher(w.text());
            while (m.find()) {
                String prep = m.group(1) == null ? "" : m.group(1).toLowerCase(Locale.ROOT);
                String iso = p == DATE_WORDS
                        ? isoDate(Integer.parseInt(m.group(2)), monthNumber(m.group(3)), m.group(4), m.group().strip(), future)
                        : isoDate(Integer.parseInt(m.group(2)), Integer.parseInt(m.group(3)), m.group(4), m.group().strip(), future);
                dates.add(new String[]{prep, iso, String.valueOf(m.start())});
                w.blank(m.start(), m.end());
            }
        }
        if (!dates.isEmpty()) {
            dates.sort((a, b) -> Integer.compare(Integer.parseInt(a[2]), Integer.parseInt(b[2])));
            if (dates.size() == 1) {
                String[] d = dates.get(0);
                Matcher open = Pattern.compile("(?<!\\w)с\\s+(\\d{1,2})\\s*$", FLAGS).matcher(w.text().substring(0, Integer.parseInt(d[2])));
                if (open.find() && d[1].matches("\\d{4}-\\d{2}-\\d{2}")) {
                    LocalDate end = LocalDate.parse(d[1]);
                    w.blank(open.start(), open.end());
                    try {
                        return new Period(end.withDayOfMonth(Integer.parseInt(open.group(1))).toString(), d[1]);
                    } catch (java.time.DateTimeException e) {
                        return new Period(open.group().strip(), d[1]);
                    }
                }
                return switch (d[0]) {
                    case "до", "по" -> new Period(null, d[1]);
                    case "с" -> new Period(d[1], null);
                    default -> new Period(d[1], d[1]);
                };
            }
            return new Period(dates.get(0)[1], dates.get(dates.size() - 1)[1]);
        }
        Matcher month = w.blankFirst(MONTH_NAME);
        if (month != null) {
            int mm = monthNumber(month.group(1));
            int year;
            if (month.group(2) != null) {
                year = Integer.parseInt(month.group(2));
            } else {
                year = now.getYear();
                if (!future && mm > now.getMonthValue()) {
                    year--;
                } else if (future && mm < now.getMonthValue()) {
                    year++;
                }
            }
            LocalDate first = LocalDate.of(year, mm, 1);
            return new Period(first.toString(), first.with(TemporalAdjusters.lastDayOfMonth()).toString());
        }
        return Period.NONE;
    }

    private String isoDate(int day, int month, String year, String raw, boolean future) {
        try {
            if (year != null) {
                return LocalDate.of(Integer.parseInt(year), month, day).toString();
            }
            LocalDate now = today.get();
            for (int i = 0; i <= 8; i++) {
                int y = future ? now.getYear() + i : now.getYear() - i;
                try {
                    LocalDate d = LocalDate.of(y, month, day);
                    if (future ? !d.isBefore(now) : !d.isAfter(now)) {
                        return d.toString();
                    }
                } catch (java.time.DateTimeException e) {
                    // 29 февраля не в високосный год — пробуем следующий
                }
            }
        } catch (java.time.DateTimeException e) {
            return raw;
        }
        return raw;
    }

    private static int count(String word) {
        if (word == null) {
            return 1;
        }
        return switch (word.toLowerCase(Locale.ROOT)) {
            case "один", "одну" -> 1;
            case "два", "две" -> 2;
            case "три" -> 3;
            case "четыре" -> 4;
            case "пять" -> 5;
            case "шесть", "полгода" -> 6;
            default -> {
                try {
                    yield Integer.parseInt(word);
                } catch (NumberFormatException e) {
                    yield 1;
                }
            }
        };
    }

    static int monthNumber(String word) {
        String w = word.toLowerCase(Locale.ROOT);
        String[] stems = {"янв", "фев", "мар", "апр", "ма", "июн", "июл", "авг", "сен", "окт", "ноя", "дек"};
        for (int i = 0; i < stems.length; i++) {
            if (w.startsWith(stems[i])) {
                return i + 1;
            }
        }
        return 1;
    }

    // ------------------------------------------------------------------ рабочая копия

    /** Текст, из которого вырезаются найденные части (заменяются пробелами, позиции не сдвигаются). */
    private static final class Work {
        final String original;
        final char[] chars;

        Work(String text) {
            this.original = text;
            this.chars = text.toCharArray();
        }

        String text() {
            return new String(chars);
        }

        void blank(int start, int end) {
            for (int i = start; i < end; i++) {
                chars[i] = ' ';
            }
        }

        void blankAll(Pattern p) {
            Matcher m = p.matcher(text());
            while (m.find()) {
                blank(m.start(), m.end());
            }
        }

        Matcher blankFirst(Pattern p) {
            Matcher m = p.matcher(text());
            if (m.find()) {
                blank(m.start(), m.end());
                return m;
            }
            return null;
        }

        String rest() {
            return text();
        }
    }
}
