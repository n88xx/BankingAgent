package by.hack.agent.planning;

import by.hack.agent.bank.BankApiException;
import by.hack.agent.bank.BankClient;
import by.hack.agent.bank.PaydocAttr;
import by.hack.agent.bank.dto.BalanceDto;
import by.hack.agent.bank.dto.ClientDto;
import by.hack.agent.execution.ExecutionContext;
import by.hack.agent.execution.StepResult;
import by.hack.agent.validation.IbanValidator;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

/**
 * Выбор счёта плательщика для черновика (R1). Общий для повтора и нового платежа.
 *
 * Решение команды (02.12.2026): счёт списания выбирает владелец денег, агент его не подставляет — ни из прошлого
 * документа, ни когда BYN-счёт у клиента один. До выбора план останавливается на уточнении «с какого счёта
 * платить?» со списком счетов клиента в BYN (и остатками, если банк их отдал); выбор приходит в
 * ctx.preferredPayerAccount (AgentService, ответ на уточнение) и записывается в трассу как факт.
 * - выбранного счёта нет в профиле → снова вопрос;
 * - в профиле нет ни одного BYN-счёта → пробел и блокирующая ошибка у поля, спрашивать не о чем;
 * - профиль клиента недоступен → предложить варианты нельзя, шаг не выполнен (альтернатива — попробовать позже).
 * В данных банка счёт в прошлых документах может отсутствовать в профиле (PLAN.md §6): это пробел и предупреждение
 * у поля. Валюты в IBAN нет, её сообщает GET /accounts/{acc}/balance (currency.code); остатки кешируются в контексте,
 * шаг «Проверить остаток» второй раз банк не вызывает. Счёт, остаток которого банк не отдал, остаётся в списке:
 * пусть решит пользователь.
 */
final class PayerAccounts {

    static final String BYN_CODE = "933";

    private final BankClient bank;

    PayerAccounts(BankClient bank) {
        this.bank = bank;
    }

    /**
     * @param docAccount счёт плательщика из прошлого документа (повтор) или null (новый платёж)
     * @return ok — счёт выбран пользователем (ctx.payerAccount) или выбирать не из чего (блокирующая проблема);
     *         empty — уточнение «с какого счёта платить?»; failed — профиль клиента недоступен
     */
    StepResult choose(ExecutionContext ctx, String docAccount) {
        String clientPath = "GET /api/v1/clients/" + ctx.clientId();
        ClientDto client;
        try {
            client = bank.getClient(ctx.clientId());
        } catch (BankApiException e) {
            String code = e.status() == 0 ? "(нет ответа)" : String.valueOf(e.status());
            ctx.trace().gap("Не удалось получить счета клиента: банк ответил ошибкой " + code);
            ctx.trace().failure("Вызов " + clientPath + " завершился ошибкой " + code
                    + ": без списка счетов клиента не могу спросить, с какого счёта платить, черновик не подготовлен");
            ctx.suggest("Какой у меня остаток?");
            return StepResult.failed("Не удалось получить ваши счета из банка (ошибка " + code + "), поэтому не могу "
                    + "уточнить, с какого счёта платить. Черновик не подготовлен, в банк ничего не отправлено. Попробуйте позже");
        }
        ctx.setClient(client);
        String src = clientPath + " → accounts";
        List<String> accounts = client.accounts() == null ? List.of() : client.accounts();
        String docInProfile = docAccount == null ? null : find(accounts, docAccount);

        String preferred = ctx.preferredPayerAccount();
        String chosen = preferred == null ? null : find(accounts, preferred);
        if (chosen != null) {
            ctx.setPayerAccount(chosen);
            ctx.trace().fact("Счёт плательщика " + chosen + " выбран вами, он есть в профиле клиента", src);
            if (docAccount != null && docInProfile == null) {
                ctx.trace().gap("В прошлом документе был счёт " + docAccount + ", его нет в профиле клиента; "
                        + "платёж подготовлен с выбранного вами счёта " + chosen);
                ctx.setPayerWarning("Предупреждение: в прошлом документе был счёт " + docAccount
                        + ", его нет в профиле клиента; платёж со счёта, выбранного вами");
            } else if (docInProfile != null && !same(docInProfile, chosen)) {
                ctx.trace().fact("В прошлом платеже был счёт " + docAccount + ", сейчас выбран другой — " + chosen,
                        "GET /api/v1/clients/" + ctx.clientId() + "/documents → " + PaydocAttr.CUSTOMER_ACCOUNT);
            }
            return StepResult.ok();
        }

        List<String> candidates = new ArrayList<>();
        for (String account : accounts) {
            BalanceDto balance = ctx.cachedBalance(account);
            if (balance == null) {
                try {
                    balance = bank.getBalance(account);
                    ctx.cacheBalance(account, balance);
                } catch (BankApiException e) {
                    ctx.trace().gap("Валюта и остаток счёта " + account + " не проверены: банк ответил ошибкой "
                            + (e.status() == 0 ? "(нет ответа)" : String.valueOf(e.status())));
                    candidates.add(account);
                    continue;
                }
            }
            String code = balance.currency() == null ? null : balance.currency().code();
            if (BYN_CODE.equals(code)) {
                candidates.add(account);
            } else {
                ctx.trace().fact("Счёт " + account + " не в BYN (код валюты " + code + ")",
                        "GET /api/v1/accounts/" + account + "/balance → currency.code");
            }
        }

        if (candidates.isEmpty()) {
            String why = accounts.isEmpty() ? "в профиле клиента нет ни одного счёта" : "в профиле клиента нет счёта в BYN";
            ctx.trace().gap("Счёт плательщика не выбран: " + why
                    + (docAccount != null && docInProfile == null ? ", а счёта " + docAccount + " из прошлого документа в профиле нет" : "")
                    + ". Отправить такой платёж нельзя");
            ctx.setPayerAccount(docAccount);
            ctx.setPayerBlocking("Нет счёта для списания: " + why);
            return StepResult.ok();
        }
        if (docInProfile != null && candidates.remove(docInProfile)) {
            candidates.add(0, docInProfile); // счёт прошлого платежа — первым в списке, но за пользователя не выбран
        }
        ctx.setPayerOptions(candidates);
        String list = candidates.stream().map(a -> a + balanceNote(ctx, a)).collect(Collectors.joining(", "));
        String previous = docAccount == null ? ""
                : docInProfile != null ? " В прошлом платеже был счёт " + docAccount + "."
                : " Счёта " + docAccount + " из прошлого платежа в вашем профиле нет.";
        ctx.trace().clarification("Не знаю, с какого счёта платить: счёт списания выбирает владелец денег, я его "
                + "не подставляю — ни из прошлого платежа, ни когда счёт один. Ваши счета в BYN: "
                + String.join(", ", candidates) + " (" + src + ")." + previous);
        candidates.forEach(a -> ctx.suggest("Со счёта " + a));
        String ask = candidates.size() == 1
                ? "С какого счёта платить? У вас один счёт в BYN: " + list + ". Подтвердите его: напишите «да» или номер счёта."
                : "С какого счёта платить? Ваши счета в BYN: " + list
                + ". Напишите номер счёта (можно последние 4 цифры или «первый»).";
        return StepResult.empty(ask + previous + " Черновик пока не создан, в банк ничего не отправлено.");
    }

    private static String balanceNote(ExecutionContext ctx, String account) {
        BalanceDto b = ctx.cachedBalance(account);
        return b == null || b.balance() == null ? "" : " (остаток " + b.balance()
                + (b.currency() != null && b.currency().alphaCode() != null ? " " + b.currency().alphaCode() : "") + ")";
    }

    private static boolean same(String a, String b) {
        return IbanValidator.normalize(a).equals(IbanValidator.normalize(b));
    }

    /** Счёт из списка, совпадающий с account (без учёта пробелов и регистра), или null. */
    static String find(List<String> accounts, String account) {
        String normalized = IbanValidator.normalize(account);
        return accounts.stream().filter(a -> IbanValidator.normalize(a).equals(normalized)).findFirst().orElse(null);
    }
}
