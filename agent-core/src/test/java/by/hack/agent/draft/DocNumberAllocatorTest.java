package by.hack.agent.draft;

import by.hack.agent.bank.PaydocAttr;
import by.hack.agent.bank.dto.AttributeDto;
import by.hack.agent.bank.dto.DocumentDto;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class DocNumberAllocatorTest {

    private final DocNumberAllocator allocator = new DocNumberAllocator();

    private static List<DocumentDto> bankWithMax(String number) {
        return List.of(new DocumentDto(1L, "PAYDOCBY", List.of(new AttributeDto(PaydocAttr.DOC_NUMBER, number)),
                null, null, null, "MOBILE_CLIENT", false));
    }

    @Test
    void nextIsMaxOfBankAndIssuedPlusOne() {
        assertThat(allocator.next(1L, List.of())).isEqualTo("1");
        assertThat(allocator.next(1L, bankWithMax("100"))).isEqualTo("101");
        assertThat(allocator.next(1L, bankWithMax("100"))).isEqualTo("102"); // параллельный черновик — другой номер
        assertThat(allocator.next(1L, bankWithMax("200"))).isEqualTo("201"); // в банке появился номер больше
        assertThat(allocator.next(2L, bankWithMax("5"))).isEqualTo("6");     // у другого клиента своя нумерация
    }

    @Test
    void releasingLastIssuedNumberReusesIt() {
        String n = allocator.next(1L, bankWithMax("100"));
        allocator.release(1L, n);
        assertThat(allocator.next(1L, bankWithMax("100"))).isEqualTo(n);
    }

    @Test
    void releasingNonLastNumberDoesNothing() {
        String first = allocator.next(1L, bankWithMax("100"));  // 101
        String second = allocator.next(1L, bankWithMax("100")); // 102
        allocator.release(1L, first);
        assertThat(allocator.next(1L, bankWithMax("100"))).isEqualTo("103");
        assertThat(second).isEqualTo("102");
    }

    @Test
    void releasingGarbageOrForeignClientIsIgnored() {
        allocator.next(1L, bankWithMax("100"));
        allocator.release(1L, null);
        allocator.release(1L, "abc");
        allocator.release(2L, "101");
        assertThat(allocator.next(1L, bankWithMax("100"))).isEqualTo("102");
    }
}
