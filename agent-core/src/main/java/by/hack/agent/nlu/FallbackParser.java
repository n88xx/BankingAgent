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
     */
    private static final Pattern CONFIRM = Pattern.compile(
            "^(да|подтверждаю|подтверждаю отправку|подписываю|отправляй|ок|ok)[\\s.!]*$", FLAGS);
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
            return new ParsedRequest(Intent.REPEAT_PAYMENT, counterparty(t), null, null, null, null, null);
        }
        if (EXPLAIN.matcher(t).find()) {
            return ParsedRequest.of(Intent.EXPLAIN);
        }
        return ParsedRequest.of(Intent.UNKNOWN);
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
