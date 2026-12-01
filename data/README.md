# data/ — синтетические данные (владелец ML)

Источник: docx в `Хакатон/`. Формат — **один в один как ответы API** (CLAUDE.md, раздел 6), чтобы mock-bank и FakeBankClient просто отдавали их.

| Файл | Формат | Источник |
|---|---|---|
| `clients.json` | массив `ClientDto` | Клиенты/Клиенты список.docx |
| `counterparties/{clientId}.json` | массив в корне `[{counterparty_id, name, unp, account, bank, bic}]` | Контрагенты/*.docx |
| `documents/{clientId}.json` | массив `DocumentDto` | Документы/Документы клиента {id}.docx |
| `balances.json` | массив `{accountNumber, clientId, currency{code, alphaCode}, balance}` | Баланс/Балансы счетов.docx |
| `statuses.json` | справочник статусов (CLAUDE.md 6.5) | наш |

Проверка: `python -m json.tool <файл>` или `jq . <файл>`. Суммы — строки с двумя знаками (`"5000.00"`).
