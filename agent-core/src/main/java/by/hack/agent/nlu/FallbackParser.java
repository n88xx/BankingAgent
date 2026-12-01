package by.hack.agent.nlu;

import org.springframework.stereotype.Component;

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

    private static final Pattern REJECT = Pattern.compile(
            "^(нет|отмена|отмени|отменить|не надо|стоп)\\b", FLAGS);
    private static final Pattern CONFIRM = Pattern.compile(
            "^(да|подтверждаю|подтвердить|ок|ok|давай|отправляй)\\b", FLAGS);
    private static final Pattern REPEAT = Pattern.compile("\\bповтор\\w*", FLAGS);
    /** «почему?», «объясни», «откуда сумма» → объяснение из трассы (DoD п.3). */
    private static final Pattern EXPLAIN = Pattern.compile("^(почему|зачем|объясни\\w*|откуда)\\b", FLAGS);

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

    public ParsedRequest parse(String text) {
        if (text == null || text.isBlank()) {
            return ParsedRequest.of(Intent.UNKNOWN);
        }
        String t = text.strip();
        if (REJECT.matcher(t).find()) {
            return ParsedRequest.of(Intent.REJECT);
        }
        if (CONFIRM.matcher(t).find()) {
            return ParsedRequest.of(Intent.CONFIRM);
        }
        if (EXPLAIN.matcher(t).find()) {
            return ParsedRequest.of(Intent.EXPLAIN);
        }
        if (REPEAT.matcher(t).find()) {
            return new ParsedRequest(Intent.REPEAT_PAYMENT, counterparty(t), null, null, null, null, null);
        }
        return ParsedRequest.of(Intent.UNKNOWN);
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
