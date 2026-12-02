package by.hack.agent.draft;

import by.hack.agent.bank.dto.AttributeDto;
import by.hack.agent.bank.dto.DocumentDto;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.LocalDate;
import java.util.List;

import static by.hack.agent.bank.PaydocAttr.*;
import static org.assertj.core.api.Assertions.assertThat;

class DraftBuilderTest {

    private static DocumentDto doc(String amount) {
        return new DocumentDto(1L, "PAYDOCBY", List.of(new AttributeDto(AMOUNT, amount)), null, 30700047L, null,
                "MOBILE_CLIENT", false);
    }

    @ParameterizedTest
    @CsvSource({"5000,5000.00", "5000.5,5000.50", "5000.00,5000.00", "0.01,0.01", "' 12 ',12.00"})
    void validAmountIsNormalizedToTwoDecimals(String raw, String expected) {
        assertThat(DraftBuilder.normalizeAmount(raw)).isEqualTo(expected);
    }

    @ParameterizedTest
    @CsvSource({"-500", "'5000,00'", "abc", "5000.001", "1000000000000"})
    void invalidAmountIsLeftAsIs(String raw) {
        assertThat(DraftBuilder.normalizeAmount(raw)).isEqualTo(raw);
    }

    @Test
    void hashCoversNormalizedAmount() {
        PaymentDraft draft = new DraftBuilder().fromDocument(doc("5000"), LocalDate.of(2026, 12, 1), "1");
        assertThat(draft.value(AMOUNT)).isEqualTo("5000.00");
        assertThat(draft.field(AMOUNT).source()).isEqualTo(FieldSource.API);
        assertThat(draft.hash()).isEqualTo(DraftHasher.hash(draft.fields()));
        assertThat(draft.toAttributes()).contains(new AttributeDto(AMOUNT, "5000.00"));
    }
}
