package by.hack.agent.draft;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.Normalizer;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Хеш черновика, контракт D (CLAUDE.md 9): SHA-256 (hex, lowercase) от строк {@code key=normalize(value)\n}
 * по полям, отсортированным по key. Ошибки предвалидации (error) и source в хеш не входят — только данные.
 */
public final class DraftHasher {

    private static final Pattern INVISIBLE = Pattern.compile("[\\u200B-\\u200D\\uFEFF]");
    /** Любые пробельные символы, включая Unicode-пробелы категории Z (U+00A0, U+202F, U+2009 и т.п.). */
    private static final Pattern SPACES = Pattern.compile("[\\s\\p{Z}]+");

    private DraftHasher() {
    }

    public static String hash(List<DraftField> fields) {
        StringBuilder sb = new StringBuilder();
        fields.stream()
                .sorted(Comparator.comparing(DraftField::key))
                .forEach(f -> sb.append(f.key()).append('=').append(normalize(f.value())).append('\n'));
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(sb.toString().getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 недоступен", e);
        }
    }

    /** null → ""; NFC; невидимые символы удаляются, неразрывный пробел → пробел; trim; повторные пробелы схлопываются. */
    public static String normalize(String value) {
        if (value == null) {
            return "";
        }
        String s = Normalizer.normalize(value, Normalizer.Form.NFC);
        s = INVISIBLE.matcher(s).replaceAll("");
        // сначала все пробелы (в т.ч. неразрывные) → один обычный, потом trim: strip() их не считает пробелами
        return SPACES.matcher(s).replaceAll(" ").strip();
    }
}
