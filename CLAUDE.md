# CLAUDE.md: AI-агент для бизнес-банка ИП (хакатон)

Прототип AI-агента для мобильного СДБО: понимает запрос ИП на естественном языке, строит план операций, ходит в (mock) API банка, готовит черновик платёжного документа и **отправляет его только после явного подтверждения пользователя**. Агент объясняет свои действия и разделяет факты, допущения и пробелы.

- Общий план: `PLAN.md`; пошаговый план на текущий день по ролям: `DAY1.md`.
- Исходные материалы (ТЗ, спецификации API, синтетические данные): `Хакатон/` и `*.docx`/`*.pdf` в корне. Они **только для чтения**, в git не коммитятся.

---

## 1. Красные линии (нарушение = дисквалификация или 0 баллов по критерию)

1. **Никаких внешних LLM / облачных сервисов.** Только локальная модель через Ollama. Данные банка (даже синтетические) не покидают машину. Не добавлять SDK OpenAI, Anthropic, Gemini и т.п., не использовать Google Colab.
2. **Никаких изменяющих вызовов банка (POST / PATCH / sign) до явного подтверждения.** Черновик собирается в агенте; запись в банк возможна только при `draft.state == CONFIRMED`. Проверка стоит в двух местах: `ConfirmationService` и сами методы записи `BankClient`.
3. **Не выдавать допущение за факт.** Каждое утверждение в ответе — либо факт с источником (эндпоинт + поле), либо явно помеченное допущение, либо явно названный пробел в данных.
4. **Формулировки после отправки:** «Документ принят банком», и никогда «деньги переведены». Приём ≠ исполнение.
5. **Только синтетические данные** из `data/`. Никаких реальных ФИО, УНП, счетов.
6. **Каждый вызов API банка и каждое решение о подтверждении попадает в журнал аудита.** Не транскрипт диалога, а запись операций.

## 2. Архитектурный принцип

**Цепочкой управляет код, а не LLM.** LLM делает только две вещи:
1. разбирает текст в `{intent, slots}` (JSON по схеме);
2. пересказывает структурированный результат и трассу человеческим языком.

Валидация, план, вызовы API, черновик, подтверждение, журнал и трасса детерминированы. Если LLM недоступна или вернула мусор, работает `FallbackParser` (регулярки) и шаблонные ответы. Демо не должно зависеть от одного ответа модели.

---

## 3. Стек

**Команда и роли:**
- **J1**: Java №1, лидер, ядро агента.
- **J2**: Java №2, mock банка + UI.
- **ML**: данные, модель, промпты, оценка качества NLU.

| Компонент | Технологии | Владелец |
|---|---|---|
| `agent-core` (ядро агента) | Java 21, Spring Boot 3.5.x, Maven, Jackson, `RestClient`, JUnit 5 | J1 |
| LLM-клиент в `agent-core` | Прямой HTTP к Ollama `/api/chat` через `RestClient`; запрос **один в один** как в `ml/README.md` (LangChain4j не используем, чтобы поведение совпадало с тем, что меряет ML) | J1 + ML |
| `mock-bank` (имитация API банка) | Java 21, Spring Boot 3.5.x, Maven, данные в памяти (`ConcurrentHashMap`) из `data/` | J2 |
| `ui` (веб-чат) | Статический HTML + vanilla JS (без сборщиков), раздаётся из `agent-core` | J2 |
| LLM-сервер | Ollama на машине с RTX 3050 (4 ГБ видеопамяти), модель `qwen3:4b` (окончательный выбор по замерам ML, см. `ml/README.md`) | ML |
| Промпты, схема NLU, оценка | `ml/prompts/*`, `ml/eval/*` (Python, только стандартная библиотека, ходит только в локальную Ollama) | ML |
| Данные | `data/*.json` из docx | ML |
| Журнал аудита | JSON lines `logs/audit.jsonl` + список в памяти | J1 |

Новые зависимости добавлять только при реальной необходимости, особенно сетевые.

## 4. Структура репозитория

```
/                      корень (C:\Projects\p\vh)
  CLAUDE.md  PLAN.md  DAY1.md
  data/                общие синтетические данные (читают и mock-bank, и FakeBankClient)
    clients.json
    statuses.json
    balances.json
    counterparties/{clientId}.json
    documents/{clientId}.json
  mock-bank/           Java Spring Boot, имитация API банка (J2)
  agent-core/          Java Spring Boot, ядро агента (J1)
  ui/                  index.html, app.js, styles.css, sample-response.json (J2)
  ml/                  (ML)
    README.md          выбранная модель, замеры, ТОЧНЫЙ запрос к Ollama
    prompts/           nlu_system.txt, nlu_schema.json, compose_system.txt
    eval/              nlu_cases.jsonl, run_eval.py, results/
    warmup.sh
  logs/                audit.jsonl (в git не коммитится)
  Хакатон/, *.docx, *.pdf   исходные материалы (только чтение, не в git)
```

## 5. Порты и запуск

| Сервис | URL | Запуск |
|---|---|---|
| mock-bank | `http://localhost:5000` | `cd mock-bank && mvn spring-boot:run` |
| agent-core + ui | `http://localhost:8080` | `cd agent-core && mvn spring-boot:run` |
| Ollama | `http://<IP машины ML>:11434` | `ollama serve` с `OLLAMA_HOST=0.0.0.0:11434` (модель `ollama pull qwen3:4b`) |

Ollama работает на машине с GPU, остальные подключаются по локальной сети команды. **На демо все три сервиса запускаются на одной машине (с GPU).**

Конфигурация `agent-core` (`application.yml`):
```yaml
bank:
  mode: fake            # fake = данные из ../data в памяти; http = mock-bank
  url: http://localhost:5000
data:
  dir: ../data
llm:
  enabled: false        # true = Ollama, false = только FallbackParser
  base-url: http://localhost:11434
  model: qwen3:4b
  prompts-dir: ../ml/prompts
  timeout-seconds: 5    # дольше -> FallbackParser
confirmation:
  timeout-seconds: 120
spring:
  web:
    resources:
      static-locations: file:../ui/
```

---

## 6. Контракт A: API банка (mock-bank)

**Источник правды — docx-спецификации в `Хакатон/`.** Пути, имена полей, коды ответов берём оттуда один в один. Ниже краткая выжимка и наши доработки.

### 6.1 Эндпоинты
| # | Метод и путь | Назначение | Успех |
|---|---|---|---|
| 1 | `GET /api/v1/clients/{id}` | профиль клиента, список счетов (IBAN) | 200 |
| 2 | `GET /api/v1/clients/{id}/counterparties` | справочник контрагентов. Query: `unp` (точное совпадение), `name` (частичное, без учёта регистра). Ответ — **массив в корне**, поля `counterparty_id, name, unp, account, bank, bic` (**`counterparty_id` в snake_case**, как в спецификации) | 200, пусто → `[]` |
| 3 | `GET /api/v1/accounts/{accountNumber}/balance` | остаток по счёту | 200 |
| 4 | `GET /api/v1/clients/{id}/documents` | документы. Query: `docType, statusId, dateFrom, dateTo (YYYY-MM-DD), isFavorite, limit (20, max 100), offset`. **Фильтра по контрагенту нет**, фильтрует агент | 200, пусто → `[]` |
| 5 | `POST /api/v1/clients/{id}/documents` | создать черновик. Тело `{docType:"PAYDOCBY", serviceType:"MOBILE_CLIENT", customerCreatorId}` | 201 + `Location` + `{id}` |
| 6 | `PATCH /api/v1/clients/{id}/documents/{documentId}` | заполнить реквизиты. Тело `{isFavorite, attributes:[{enumName,value}]}`, слияние по `enumName` | 200, документ |
| 7 | `POST /api/v1/clients/{id}/documents/{documentId}/sign` | подписать и отправить. Тело `{signerId, postClientSignerId, signType:"GOS_ECP", signature, certificateSerial}` | 200, документ |

### 6.2 Заголовки
- `X-Request-ID` (UUID) **обязателен**: без него mock отвечает 400. Агент генерирует новый на каждый вызов и пишет в аудит.
- `Authorization`: агент шлёт `Bearer demo-token`, mock пока не проверяет.

### 6.3 Формат ошибки (все эндпоинты, все коды ≥ 400)
```json
{ "timestamp": "2026-11-23T06:30:00Z", "status": 404, "error": "Not Found",
  "message": "Клиент с id=2000000020 не найден", "path": "/api/v1/clients/2000000020/documents" }
```
Коды: 400 (формат/валидация/нет `X-Request-ID`), 401, 403, 404, 409 (недопустимый переход статуса), 422 (ошибка ЭЦП), 500 (сбой / таймаут АБС).

### 6.4 Документ
```json
{
  "id": 20095191,
  "docType": "PAYDOCBY",
  "attributes": [ { "enumName": "COMMON_COLUMNS_AMOUNT", "value": "5000.00" } ],
  "status": { "id": 17041, "name": "Исполнен", "businessDescription": null,
              "iconName": "Success", "statusColor": "#21A19A" },
  "customerCreatorId": 30700047,
  "postClientCreatorId": 1100000025,
  "serviceType": "MOBILE_CLIENT",
  "isFavorite": false
}
```

Атрибуты `PAYDOCBY` (`enumName`):

| enumName | Смысл | Формат |
|---|---|---|
| `COMMON_COLUMNS_DOC_NUMBER` | номер документа | строка |
| `COMMON_COLUMNS_DOC_DATE` | дата документа | `dd.MM.yyyy` |
| `COMMON_COLUMNS_AMOUNT` | сумма | строка `"5000.00"` |
| `COMMON_COLUMNS_CUSTOMER_ACCOUNT` | счёт плательщика (IBAN) | 28 символов |
| `COMMON_COLUMNS_CUSTOMER_UNP` | УНП плательщика | 9 цифр |
| `COMMON_COLUMNS_CUSTOMER_CURRENCY_CODE` | валюта | `"933"` = BYN |
| `COMMON_COLUMNS_CONTRAGENT` | наименование получателя | строка |
| `COMMON_COLUMNS_CONTRAGENT_IDENTIFICATION_NUMBER` | УНП получателя | 9 цифр |
| `COMMON_COLUMNS_CONTRAGENT_ACCOUNT` | счёт получателя (IBAN) | 28 символов |
| `COMMON_COLUMNS_CONTRAGENT_BANK_BIC` | BIC банка получателя | `BPSBBY2X` |
| `CONTRAGENT_BANK_NAME` | банк получателя | строка |
| `COMMON_COLUMNS_CONTRAGENT_BANK_COUNTRY_CODE` | страна банка | `"112"` = BY |
| `PAYMENT_PURPOSE` | назначение платежа | строка |
| `PAYMENT_TYPE` | вид платежа | код `"1"` |
| `PAYMENT_URGENCY` | очерёдность | код `"21"` |
| `CHARGES_TYPE` | расходы | код `"1"` |
| `COMMON_COLUMNS_DOC_REFERENCE` | референс | строка |
| `COMMON_COLUMNS_DATE_RECEIVED` | принят банком | `dd.MM.yyyy HH:mm:ss` |
| `COMMON_COLUMNS_DATE_EXECUTION` | исполнен | `dd.MM.yyyy HH:mm:ss` |

### 6.5 Статусы и переходы (наши ID, кроме 17041, фиксируются в `data/statuses.json`)
| id | name | iconName | statusColor |
|---|---|---|---|
| 17001 | Черновик | InProgress | `#9B9B9B` |
| 17010 | Готов к подписанию | InProgress | `#F5A623` |
| 17020 | Принят банком | InProgress | `#2B7DE9` |
| 17041 | Исполнен | Success | `#21A19A` |
| 17050 | Отклонен | Error | `#D0021B` |

Переходы:
- `POST create` → **Черновик**;
- `PATCH` (только из Черновик / Готов к подписанию) → **Готов к подписанию**, иначе 409;
- `sign` (только из Готов к подписанию) → **Принят банком**, иначе 409.

### 6.6 Включатель сбоев (только mock, для демо)
- Заголовок `X-Mock-Fault: 500 | empty | delay` в отдельном запросе, **или**
- `POST /admin/faults {"endpoint":"balance|documents|counterparties|client|create|patch|sign", "mode":"500|empty|delay|off"}`: действует до выключения.
- `GET /admin/faults`: текущие сбои. `POST /admin/reset`: перезагрузить данные из `data/`.

---

## 7. Контракт B: agent-core ↔ UI

```
POST /api/chat                      { "sessionId": "uuid", "text": "повтори последний платёж астра" }
POST /api/drafts/{draftId}/confirm  { "sessionId": "uuid", "hash": "sha256-hex" }
POST /api/drafts/{draftId}/reject   { "sessionId": "uuid" }
GET  /api/audit?sessionId=uuid      → AuditEvent[]
```

Все три POST возвращают `AgentResponse`:
```json
{
  "reply": "Нашёл последний платёж ООО АСТРА от 10.11.2026 на 5000.00 BYN. Подготовил черновик — проверьте реквизиты и подтвердите отправку.",
  "kind": "ANSWER | CLARIFICATION | DRAFT | RESULT | ERROR",
  "plan": [
    { "title": "Найти контрагента в справочнике", "status": "DONE" },
    { "title": "Ожидание подтверждения", "status": "WAITING" }
  ],
  "draft": {
    "id": "d-1",
    "hash": "9f2c…",
    "state": "AWAITING_CONFIRM",
    "expiresAt": "2026-12-01T15:02:00Z",
    "fields": [
      { "key": "COMMON_COLUMNS_AMOUNT", "label": "Сумма", "value": "5000.00", "source": "API", "error": null }
    ]
  },
  "facts":       [ { "text": "Сумма 5000.00 BYN", "source": "GET /api/v1/clients/2000000020/documents → документ 20095191, COMMON_COLUMNS_AMOUNT" } ],
  "assumptions": [ "Повторяем платёж с теми же реквизитами и суммой" ],
  "gaps":        [ ],
  "suggestions": [ "Изменить сумму", "Выбрать другой платёж" ]
}
```
- `plan[].status`: `PENDING | RUNNING | DONE | WAITING | FAILED | SKIPPED`.
- `draft`: `null`, если черновика нет. `draft.state`: `AWAITING_CONFIRM | CONFIRMED | REJECTED | EXPIRED`.
- `fields[].source`: `API` (взято из банка, зелёный) | `AGENT` (предложено агентом, жёлтый) | `MISSING` (нужно заполнить, красный). `error`: текст ошибки предвалидации или `null`.
- Уточнение (`kind: "CLARIFICATION"`) сохраняет контекст: интент и уже известные слоты ждут в сессии, следующее сообщение без нового интента с ними сливается («переведи денег» → «кому и сколько?» → «5000 астре, оплата по договору» → `DRAFT`). Новый явный интент, «нет» / «отмена» сбрасывают ожидание; «почему?» его не сбрасывает.
- «почему?» (`EXPLAIN`) отвечает из трассы последнего ответа (`kind: "ANSWER"`): шаги, факты с источником, допущения, пробелы, а также `Trace.clarificationReason` (чего не хватало и почему без этого нельзя) и `Trace.failureReason` (какой вызов банка, код, что не сделано). Это внутренние поля трассы, в `AgentResponse` новых полей нет.
- Ошибки самого agent-core (не банка) возвращаются тоже как `AgentResponse` с `kind: "ERROR"` и HTTP 200. Стектрейс пользователю **никогда** не показывается. HTTP 4xx только для битого запроса от UI (нет `sessionId`, неверный `draftId`); 409, если `hash` не совпал или черновик не в `AWAITING_CONFIRM`.

## 8. Контракт C: журнал аудита

Одна строка JSON на событие в `logs/audit.jsonl`:
```json
{ "ts": "2026-12-01T14:03:12.345Z", "sessionId": "…", "traceId": "…", "type": "API_CALL",
  "requestId": "…", "method": "GET", "endpoint": "/api/v1/clients/2000000020/documents",
  "httpStatus": 200, "latencyMs": 42, "draftId": null, "draftHash": null, "details": { } }
```
Типы событий: `USER_MESSAGE, INTENT_PARSED, CLARIFICATION_ASKED, PLAN_BUILT, API_CALL, API_ERROR, DRAFT_CREATED, VALIDATION_FAILED, CONFIRMATION_REQUESTED, CONFIRMATION_GRANTED, CONFIRMATION_REJECTED, CONFIRMATION_EXPIRED, DOCUMENT_SIGNED, EXPLANATION_GIVEN`.
- `traceId`: один на обработку одного сообщения пользователя. `requestId`: значение `X-Request-ID` конкретного вызова банка.
- Все вызовы банка логируются декоратором `AuditingBankClient`, а не вручную в бизнес-коде.
- `API_CALL` / `API_ERROR` для **GET**: `details.attempt` = 1 или 2. На 5xx и таймаут GET повторяется ровно один раз, у каждой попытки свой `X-Request-ID` и своя запись. POST / PATCH / sign не повторяются никогда.
- `INTENT_PARSED`: `details.parser` = `llm | fallback`; при откате с LLM на регулярки `details.fallbackReason` = `disabled | timeout | http_error | invalid_json | schema_mismatch | error`.
- `CLARIFICATION_ASKED`: `details.reason` — код причины (`slot_missing | slot_invalid | unsupported_intent | payer_account | not_found | empty_result | confirmation_not_explicit`), `details.missing` — список слотов, которых не хватает или которые неверны, `details.explanation` — текст «почему спросил» (тот же, что в `Trace.clarificationReason`).

## 9. Контракт D: хеш черновика

`hash = SHA-256 (hex, lowercase)` от строки, где для каждого поля черновика, **отсортированного по `key`**, пишется `key + "=" + normalize(value) + "\n"`.
`normalize`: `null → ""`; Unicode NFC; удалить невидимые символы (`\u200B-\u200D\uFEFF\u00A0` → пробел/удалить); trim; схлопнуть повторные пробелы.
Любое изменение поля → новый хеш → нужно подтверждать заново (аналог ЭЦП, подписывающей хеш нормализованного документа).

## 9.1 Контракт E: NLU (LLM ↔ agent-core). Владелец ML, потребитель J1

Ответ модели (и `FallbackParser`) имеет одну и ту же форму:
```json
{
  "intent": "REPEAT_PAYMENT",
  "counterparty": "астре",
  "amount": null,
  "purpose": null,
  "dateFrom": null,
  "dateTo": null,
  "documentRef": null
}
```
- `intent`: `REPEAT_PAYMENT | CREATE_PAYMENT | FIND_PAYMENT | FORECAST | BALANCE | STATUS_CHECK | EXPLAIN | CONFIRM | REJECT | UNKNOWN`.
- `counterparty`: как написал пользователь, **без нормализации** (нормализует и ищет `CounterpartyResolver` в коде).
- `amount`: строка как в тексте, с точкой, **включая минус** (`"-500"`). Валидирует код, не модель.
- `dateFrom`/`dateTo`: `YYYY-MM-DD`; относительные периоды («за прошлый месяц») модель переводит от `{{today}}`, который подставляет агент.
- `documentRef`: номер документа, если назван («платёж 2026111»).
- Нет в тексте → `null`. Модель **никогда не выдумывает** значения.
- Ответ модели проходит тот же `SlotValidator`, что и ответ `FallbackParser`. LLM выключена, недоступна, не уложилась в `llm.timeout-seconds`, вернула не JSON или JSON не по схеме → разбор `FallbackParser` (в аудите `INTENT_PARSED.details.parser/fallbackReason`, контракт C).
- Продолжение уточнения («5000 астре, оплата по договору») модель может разобрать как `UNKNOWN` или как тот же интент: слоты сливает код, не модель.

Запрос к Ollama (`POST /api/chat`): `model`, `messages` = [system из `ml/prompts/nlu_system.txt` с подставленным `{{today}}`, user], `format` = содержимое `ml/prompts/nlu_schema.json`, `stream: false`, `think: false`, `keep_alive: "30m"`, `options: {temperature: 0, num_ctx: 4096}`. Эталонный `curl` лежит в `ml/README.md`.

Изменение промпта допустимо, только если `ml/eval/run_eval.py` не показал падения точности. Результат прогона — в `ml/eval/results/`.

---

## 10. Соглашения

**Деньги и данные**
- Суммы: в Java `BigDecimal`, в JSON — **строка** с двумя знаками (`"5000.00"`). Никаких `double`/`float`.
- Валюта: BYN (`933`). Мультивалютность вне MVP.
- Даты: в API банка как в спецификации (`dd.MM.yyyy` в атрибутах, `YYYY-MM-DD` в query). Внутри и в аудите ISO-8601 UTC. Часовой пояс отображения `Europe/Minsk`.
- IBAN проверяется по mod 97. В данных есть невалидные IBAN (см. `PLAN.md`, раздел 6). Для счёта плательщика только предупреждение, для счёта получателя нового платежа блокирующая ошибка.

**Тексты для пользователя**
- Язык русский, без технического жаргона и стектрейсов.
- Каждая ошибка = что случилось + что агент не смог сделать + что можно сделать дальше.
- Термины: «черновик», «принят банком», «исполнен»; не «транзакция прошла» и не «деньги ушли».

**Код**
- Java: пакеты `by.hack.agent` (agent-core) и `by.hack.mockbank` (mock-bank); DTO в виде `record`; конструкторная инъекция; без Lombok. `agent-core` и `mock-bank` — **отдельные** Maven-проекты без общих модулей (DTO дублируются, это осознанно: меньше связности).
- Python (только `ml/`): стандартная библиотека, без внешних API.
- Имена полей JSON во всех контрактах строго как указано выше. Меняешь контракт — сначала правишь этот файл и предупреждаешь команду.
- Каждый правит свои папки: J1 `agent-core/`, J2 `mock-bank/` и `ui/`, ML `data/` и `ml/`.
- Секретов нет и не должно быть; токены демо-значения.

**Git**
- Ветка `main` всегда работоспособна. Коммиты маленькие, сообщение на русском или английском в повелительном наклонении (`добавить PATCH документа`).
- Не коммитить: `Хакатон/`, `*.docx`, `*.pdf`, `logs/`, `target/`, `.idea/`, файлы моделей.
- Репозиторий только приватный (даже синтетические данные банка не публикуем).

**Definition of Done для сценария**
1. Работает через UI на `bank.mode=http`.
2. В `audit.jsonl` видны все вызовы банка и (для платежа) событие подтверждения с хешем.
3. На «почему?» агент отвечает из трассы.
4. Отмена / молчание не порождают изменяющих вызовов.
