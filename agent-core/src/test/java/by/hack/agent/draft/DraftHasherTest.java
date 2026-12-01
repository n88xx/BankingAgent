package by.hack.agent.draft;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Контракт D (CLAUDE.md 9). */
class DraftHasherTest {

    private static final char ZWSP = 0x200B;
    private static final char BOM = 0xFEFF;
    private static final char NBSP = 0x00A0;

    private static DraftField f(String key, String value) {
        return new DraftField(key, key, value, FieldSource.API, null);
    }

    @Test
    void matchesContractFormatExactly() throws Exception {
        String expectedInput = "A=1\nB=\nC=x y\n";
        String expected = HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(expectedInput.getBytes(StandardCharsets.UTF_8)));
        // сортировка по key, null → "", схлопывание пробелов
        assertThat(DraftHasher.hash(List.of(f("C", "  x   y "), f("A", "1"), f("B", null)))).isEqualTo(expected);
        assertThat(expected).matches("[0-9a-f]{64}");
    }

    @Test
    void invisibleCharactersDoNotChangeHash() {
        String base = DraftHasher.hash(List.of(f("COMMON_COLUMNS_AMOUNT", "5000.00"), f("PAYMENT_PURPOSE", "Оплата по договору")));
        assertThat(DraftHasher.hash(List.of(
                f("PAYMENT_PURPOSE", "Оплата по" + ZWSP + " договору" + BOM),
                f("COMMON_COLUMNS_AMOUNT", NBSP + "5000.00 "))))
                .isEqualTo(base);
    }

    @Test
    void allUnicodeSpacesCollapse() {
        String narrowNbsp = String.valueOf((char) 0x202F);
        String thin = String.valueOf((char) 0x2009);
        assertThat(DraftHasher.normalize("Оплата" + narrowNbsp + thin + "по  договору" + NBSP)).isEqualTo("Оплата по договору");
    }

    @Test
    void unicodeIsNormalizedToNfc() {
        // «й» как одна кодовая точка и как «и» + комбинируемая бреве
        String composed = String.valueOf((char) 0x0439);
        String decomposed = String.valueOf((char) 0x0438) + (char) 0x0306;
        assertThat(composed).isNotEqualTo(decomposed);
        assertThat(DraftHasher.hash(List.of(f("X", composed))))
                .isEqualTo(DraftHasher.hash(List.of(f("X", decomposed))));
    }

    @Test
    void changedAmountChangesHash() {
        assertThat(DraftHasher.hash(List.of(f("COMMON_COLUMNS_AMOUNT", "5000.00"))))
                .isNotEqualTo(DraftHasher.hash(List.of(f("COMMON_COLUMNS_AMOUNT", "5000.01"))));
    }

    @Test
    void errorsAndSourceAreNotPartOfHash() {
        PaymentDraft d = new PaymentDraft("d-1", List.of(f("COMMON_COLUMNS_AMOUNT", "5000.00")));
        String before = d.hash();
        d.markError("COMMON_COLUMNS_AMOUNT", "Больше остатка");
        assertThat(d.hash()).isEqualTo(before)
                .isEqualTo(DraftHasher.hash(List.of(new DraftField("COMMON_COLUMNS_AMOUNT", "Сумма", "5000.00",
                        FieldSource.AGENT, "x"))));
    }
}
