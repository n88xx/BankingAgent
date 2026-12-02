package by.hack.agent.response;

import by.hack.agent.draft.DraftField;
import by.hack.agent.draft.FieldSource;
import by.hack.agent.draft.PaymentDraft;
import by.hack.agent.execution.ExecutionContext;
import by.hack.agent.nlu.Intent;
import by.hack.agent.nlu.ParsedRequest;
import by.hack.agent.response.AgentResponse.Kind;
import by.hack.agent.validation.SlotValidator.SlotProblem;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** R3: ответы, не меняющие висящий черновик, несут его (draft + план), а без черновика — прежние simple-ответы. */
class ResponseComposerTest {

    private final ResponseComposer composer = new ResponseComposer();

    private static ExecutionContext pending() {
        ExecutionContext ctx = new ExecutionContext(1L, ParsedRequest.of(Intent.REPEAT_PAYMENT), LocalDate.of(2026, 12, 1));
        ctx.setDraft(new PaymentDraft("d-1", List.of(
                new DraftField("COMMON_COLUMNS_AMOUNT", "Сумма", "5000.00", FieldSource.API, null))));
        ctx.trace().fact("Сумма 5000.00 BYN", "GET /documents");
        return ctx;
    }

    private static void assertCarriesPending(AgentResponse r, ExecutionContext ctx) {
        assertThat(r.draft()).isNotNull();
        assertThat(r.draft().id()).isEqualTo("d-1");
        assertThat(r.draft().hash()).isEqualTo(ctx.draft().hash());
        assertThat(r.draft().state()).isEqualTo("AWAITING_CONFIRM");
        assertThat(r.facts()).extracting(AgentResponse.FactView::text).containsExactly("Сумма 5000.00 BYN");
        assertThat(r.reply()).contains("по-прежнему ждёт подтверждения").contains("ничего не отправлено");
        // подсказка «повтори …» заменила бы висящий черновик — не даём
        assertThat(r.suggestions()).isEmpty();
    }

    @Test
    void invalidSlotsWithPendingDraftKeepsItAndSaysNewDraftNotCreated() {
        ExecutionContext ctx = pending();
        AgentResponse r = composer.invalidSlots(Intent.REPEAT_PAYMENT,
                List.of(new SlotProblem("amount", "Сумму 300 при повторе я пока менять не умею.")), "астре", ctx);
        assertThat(r.kind()).isEqualTo(Kind.CLARIFICATION);
        assertCarriesPending(r, ctx);
        assertThat(r.reply()).contains("300").contains("Новый черновик не создан")
                .doesNotContain("Могу повторить последний платёж");
    }

    /** R4: ошибка слота у операции без плана — не обещаем выполнения после исправления, про черновик — только для платежей. */
    @Test
    void invalidSlotsForUnsupportedIntentSaysHonestly() {
        List<SlotProblem> date = List.of(new SlotProblem("dateFrom", "Дата «2026-13-01» не распознана."));
        for (Intent intent : List.of(Intent.BALANCE, Intent.FIND_PAYMENT, Intent.FORECAST, Intent.STATUS_CHECK)) {
            AgentResponse r = composer.invalidSlots(intent, date, null, null, false);
            assertThat(r.kind()).isEqualTo(Kind.CLARIFICATION);
            assertThat(r.reply()).as(intent.name()).contains("не распознана").contains("пока не умею")
                    .contains("в банк ничего не отправлено").doesNotContainIgnoringCase("черновик не создан");
            assertThat(r.suggestions()).containsExactly(ResponseComposer.EXAMPLE);
        }
        AgentResponse create = composer.invalidSlots(Intent.CREATE_PAYMENT,
                List.of(new SlotProblem("amount", "Сумма должна быть больше нуля, а указано -500.")), "астре", null, false);
        assertThat(create.reply()).contains("больше нуля").contains("пока не умею").contains("черновик не создан");
        assertThat(create.suggestions()).containsExactly(ResponseComposer.EXAMPLE);
    }

    @Test
    void invalidSlotsForUnsupportedIntentWithPendingDraftKeepsIt() {
        ExecutionContext ctx = pending();
        AgentResponse r = composer.invalidSlots(Intent.BALANCE,
                List.of(new SlotProblem("dateFrom", "Дата «2026-13-01» не распознана.")), null, ctx, false);
        assertThat(r.kind()).isEqualTo(Kind.CLARIFICATION);
        assertCarriesPending(r, ctx);
        assertThat(r.reply()).contains("не распознана").contains("пока не умею").doesNotContain("Новый черновик не создан");
    }

    @Test
    void unsupportedWithPendingDraftKeepsIt() {
        ExecutionContext ctx = pending();
        AgentResponse r = composer.unsupported(Intent.BALANCE, ctx);
        assertThat(r.kind()).isEqualTo(Kind.CLARIFICATION);
        assertCarriesPending(r, ctx);
        assertThat(r.reply()).contains("запрос не выполнен");
    }

    @Test
    void internalErrorWithPendingDraftKeepsIt() {
        ExecutionContext ctx = pending();
        AgentResponse r = composer.internalError(ctx);
        assertThat(r.kind()).isEqualTo(Kind.ERROR);
        assertCarriesPending(r, ctx);
        assertThat(r.reply()).contains("Внутренняя ошибка");
    }

    /** Доработка 4: прежняя запись с неизвестным результатом — без «ничего не отправлено» и без подсказки повтора. */
    @Test
    void internalErrorAfterEarlierUnknownWrite() {
        ExecutionContext ctx = pending();
        ctx.draft().confirm();
        ctx.setCreatedDocumentId(777L);
        ctx.setWriteOutcomeUnknown("Подписать и отправить");
        AgentResponse r = composer.internalErrorAfterEarlierWrite(ctx);
        assertThat(r.kind()).isEqualTo(Kind.ERROR);
        assertThat(r.reply()).contains("неизвестен").contains("id=777").contains("проверьте статус")
                .doesNotContain("ничего не отправлено");
        assertThat(r.suggestions()).isEmpty();
    }

    /** R3d.2: известный отказ после создания документа — не «неизвестен», а «создан, но не подписан». */
    @Test
    void internalErrorAfterEarlierKnownRefusal() {
        ExecutionContext ctx = pending();
        ctx.draft().confirm();
        ctx.setCreatedDocumentId(778L);
        AgentResponse r = composer.internalErrorAfterEarlierWrite(ctx);
        assertThat(r.reply()).contains("документ id=778 создан в банке, но не подписан и не отправлен")
                .contains("проверьте документ в списке").doesNotContain("неизвестен")
                .doesNotContain("ничего не отправлено");
        assertThat(r.suggestions()).isEmpty();
    }

    /**
     * R3e: шаг создания документа FAILED без созданного документа — причину не утверждаем (банк мог не вызываться),
     * но «документ не создан и не отправлен» верно.
     */
    @Test
    void internalErrorAfterEarlierFailedCreateDoesNotBlameBank() {
        ExecutionContext ctx = pending();
        ctx.draft().confirm();
        by.hack.agent.execution.ExecutionContextTestAccess.finish(ctx, by.hack.agent.execution.ExecutionOutcome.FAILED,
                "Журнал аудита недоступен.");
        AgentResponse r = composer.internalErrorAfterEarlierWrite(ctx);
        assertThat(r.reply()).contains("шаг создания документа не выполнен (Журнал аудита недоступен)")
                .contains("документ в банке не создан и не отправлен")
                .doesNotContain("банк отказал").doesNotContain("неизвестен").doesNotContain("..");
        assertThat(r.suggestions()).isEmpty();
    }

    @Test
    void withoutPendingDraftResponsesStaySimple() {
        AgentResponse slots = composer.invalidSlots(Intent.REPEAT_PAYMENT,
                List.of(new SlotProblem("amount", "Сумму 300 менять не умею.")), "астре", null);
        assertThat(slots.draft()).isNull();
        assertThat(slots.plan()).isEmpty();
        assertThat(slots.reply()).contains("Черновик не создан").doesNotContain("по-прежнему");
        assertThat(slots.suggestions()).containsExactly("Повтори последний платёж астре");

        AgentResponse unsupported = composer.unsupported(Intent.BALANCE, null);
        assertThat(unsupported.draft()).isNull();
        assertThat(unsupported.suggestions()).containsExactlyElementsOf(ResponseComposer.CAPABILITY_EXAMPLES);
        assertThat(unsupported.reply()).contains("черновик нового платежа").contains("остаток").contains("хватит ли денег");

        AgentResponse error = composer.internalError(null);
        assertThat(error.draft()).isNull();
        assertThat(error.reply()).doesNotContain("по-прежнему");
    }
}
