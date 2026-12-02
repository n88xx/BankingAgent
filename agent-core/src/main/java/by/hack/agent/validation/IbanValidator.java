package by.hack.agent.validation;

import java.math.BigInteger;
import java.util.Locale;
import java.util.regex.Pattern;

/** Проверка IBAN по ISO 13616 (mod 97 == 1). Для BY длина 28 символов. */
public final class IbanValidator {

    private static final Pattern SHAPE = Pattern.compile("[A-Z]{2}\\d{2}[A-Z0-9]{11,30}");
    private static final int BY_LENGTH = 28;
    private static final BigInteger NINETY_SEVEN = BigInteger.valueOf(97);

    private IbanValidator() {
    }

    /** Пробелы, в том числе Unicode (NBSP, узкий NBSP), и невидимые разделители. */
    private static final Pattern SPACES = Pattern.compile("[\\s\\p{Z}\\u200B-\\u200D\\uFEFF]+");

    /** Без пробелов (включая неразрывные), в верхнем регистре. */
    public static String normalize(String iban) {
        return iban == null ? "" : SPACES.matcher(iban).replaceAll("").toUpperCase(Locale.ROOT);
    }

    public static boolean isValid(String iban) {
        String s = normalize(iban);
        if (!SHAPE.matcher(s).matches() || (s.startsWith("BY") && s.length() != BY_LENGTH)) {
            return false;
        }
        String rearranged = s.substring(4) + s.substring(0, 4);
        StringBuilder digits = new StringBuilder(rearranged.length() * 2);
        for (char c : rearranged.toCharArray()) {
            digits.append(Character.isDigit(c) ? String.valueOf(c) : String.valueOf(c - 'A' + 10));
        }
        return new BigInteger(digits.toString()).mod(NINETY_SEVEN).intValue() == 1;
    }
}
