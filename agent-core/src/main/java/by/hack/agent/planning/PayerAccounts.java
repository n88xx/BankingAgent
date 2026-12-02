package by.hack.agent.planning;

import by.hack.agent.bank.BankApiException;
import by.hack.agent.bank.BankClient;
import by.hack.agent.bank.dto.BalanceDto;
import by.hack.agent.bank.dto.ClientDto;
import by.hack.agent.execution.ExecutionContext;
import by.hack.agent.execution.StepResult;
import by.hack.agent.validation.IbanValidator;

import java.util.ArrayList;
import java.util.List;

/**
 * Выбор счёта плательщика для черновика (R1). Общий для повтора и нового платежа.
 *
 * В данных банка счёт плательщика в прошлых документах может отсутствовать в профиле клиента (PLAN.md §6).
 * Платить со счёта, которого у клиента нет, нельзя, а молча подставить другой — значит выдать допущение
 * за факт. Поэтому:
 * - счёт из прошлого документа есть в профиле → он и остаётся (факт);
 * - его нет (или это новый платёж), а в профиле ровно один счёт в BYN → подставляется он (значение из API),
 *   в трассе допущение «в прошлом документе был счёт X, его нет в профиле; платёж подготовлен со счёта Y»,
 *   у поля предупреждение;
 * - BYN-счетов несколько → уточнение «с какого счёта платить?» со списком;
 * - ни одного → пробел и блокирующая ошибка у поля.
 * Валюты в IBAN нет, её сообщает GET /accounts/{acc}/balance (currency.code); полученные остатки кешируются
 * в контексте, шаг «Проверить остаток» второй раз банк не вызывает. Счёт, остаток которого банк не отдал,
 * считается возможным BYN-счётом: лучше переспросить, чем молча выбрать.
 */
final class PayerAccounts {

    static final String BYN_CODE = "933";

    private final BankClient bank;

    PayerAccounts(BankClient bank) {
        this.bank = bank;
    }

    /**
     * @param docAccount счёт плательщика из прошлого документа (повтор) или null (новый платёж)
     * @return ok — счёт выбран (ctx.payerAccount, может быть null при блокирующей проблеме);
     *         empty — нужно уточнение «с какого счёта платить?»; failed — без профиля клиента платить не с чего
     */
    StepResult choose(ExecutionContext ctx, String docAccount) {
        String clientPath = "GET /api/v1/clients/" + ctx.clientId();
        ClientDto client;
        try {
            client = bank.getClient(ctx.clientId());
        } catch (BankApiException e) {
            String code = e.status() == 0 ? "(нет ответа)" : String.valueOf(e.status());
            ctx.trace().gap("Не удалось проверить счёт плательщика по профилю клиента: банк ответил ошибкой " + code);
            if (docAccount != null) {
                ctx.setPayerAccount(docAccount);
                ctx.trace().assumption("Счёт плательщика " + docAccount + " взят из прошлого документа без сверки с профилем клиента");
                return StepResult.ok();
            }
            ctx.trace().failure("Вызов " + clientPath + " завершился ошибкой " + code
                    + ": без профиля клиента не знаю, с какого счёта платить, черновик не подготовлен");
            ctx.suggest("Какой у меня остаток?");
            return StepResult.failed("Не удалось получить ваши счета из банка (ошибка " + code + "), поэтому не знаю, "
                    + "с какого счёта платить. Черновик не подготовлен, в банк ничего не отправлено. Попробуйте позже");
        }
        ctx.setClient(client);
        String src = clientPath + " → accounts";
        List<String> accounts = client.accounts() == null ? List.of() : client.accounts();

        String preferred = ctx.preferredPayerAccount();
        if (preferred != null) {
            String match = find(accounts, preferred);
            if (match != null) {
                ctx.setPayerAccount(match);
                ctx.trace().fact("Счёт плательщика " + match + " выбран вами, он есть в профиле клиента", src);
                return StepResult.ok();
            }
        }
        if (docAccount != null) {
            String match = find(accounts, docAccount);
            if (match != null) {
                ctx.setPayerAccount(docAccount);
                ctx.trace().fact("Счёт плательщика " + docAccount + " есть в профиле клиента", src);
                return StepResult.ok();
            }
        }

        List<String> candidates = new ArrayList<>();
        for (String account : accounts) {
            BalanceDto balance;
            try {
                balance = bank.getBalance(account);
            } catch (BankApiException e) {
                ctx.trace().gap("Валюта и остаток счёта " + account + " не проверены: банк ответил ошибкой "
                        + (e.status() == 0 ? "(нет ответа)" : String.valueOf(e.status())));
                candidates.add(account);
                continue;
            }
            ctx.cacheBalance(account, balance);
            String code = balance.currency() == null ? null : balance.currency().code();
            if (BYN_CODE.equals(code)) {
                candidates.add(account);
            } else {
                ctx.trace().fact("Счёт " + account + " не в BYN (код валюты " + code + ")",
                        "GET /api/v1/accounts/" + account + "/balance → currency.code");
            }
        }

        if (candidates.size() == 1) {
            String chosen = candidates.get(0);
            ctx.setPayerAccount(chosen);
            ctx.trace().fact("Счёт клиента в BYN для платежа: " + chosen, src + ", GET /api/v1/accounts/" + chosen
                    + "/balance → currency.code");
            if (docAccount != null) {
                ctx.trace().assumption("В прошлом документе был счёт " + docAccount + ", его нет в профиле клиента; "
                        + "платёж подготовлен со счёта " + chosen);
                ctx.setPayerWarning("Предупреждение: в прошлом документе был счёт " + docAccount
                        + ", его нет в профиле клиента; подставлен счёт из профиля, проверьте счёт списания");
            } else {
                ctx.trace().assumption("Платёж подготовлен с единственного счёта клиента в BYN " + chosen);
            }
            return StepResult.ok();
        }
        if (candidates.isEmpty()) {
            String why = accounts.isEmpty() ? "в профиле клиента нет ни одного счёта" : "в профиле клиента нет счёта в BYN";
            ctx.trace().gap("Счёт плательщика не выбран: " + why
                    + (docAccount != null ? ", а счёта " + docAccount + " из прошлого документа в профиле нет" : "")
                    + ". Отправить такой платёж нельзя");
            ctx.setPayerAccount(docAccount);
            ctx.setPayerBlocking("Нет счёта для списания: " + why);
            return StepResult.ok();
        }
        ctx.setPayerOptions(candidates);
        ctx.trace().clarification("Не знаю, с какого счёта платить: у клиента несколько счетов в BYN ("
                + String.join(", ", candidates) + ")"
                + (docAccount != null ? ", а счёта " + docAccount + " из прошлого документа в профиле нет" : "")
                + ". Выбрать счёт списания за вас я не могу: это решает владелец денег");
        candidates.forEach(a -> ctx.suggest("Со счёта " + a));
        return StepResult.empty("С какого счёта платить? У вас несколько счетов в BYN: " + String.join(", ", candidates)
                + ". Напишите номер счёта (можно последние 4 цифры). Черновик пока не создан, в банк ничего не отправлено.");
    }

    /** Счёт из списка, совпадающий с account (без учёта пробелов и регистра), или null. */
    static String find(List<String> accounts, String account) {
        String normalized = IbanValidator.normalize(account);
        return accounts.stream().filter(a -> IbanValidator.normalize(a).equals(normalized)).findFirst().orElse(null);
    }
}
