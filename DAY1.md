# День 1: пошаговый план (6 часов, 3 участника)

**Цель дня:** «Повтори последний платёж АСТРА» → план → черновик → «Подписать и отправить» → create → patch → sign → «Принят банком» → подтверждение в журнале. Плюс ветка «Отмена».

## Роли

| Код | Кто | Зона ответственности | Модуль / папка |
|---|---|---|---|
| **J1** | Java-разработчик №1 (лидер) | ядро агента: разбор запроса, план, исполнитель, черновик, подтверждение, трасса, журнал, интеграция LLM | `agent-core/` |
| **J2** | Java-разработчик №2 | mock API банка, UI, включатель сбоев | `mock-bank/`, `ui/` |
| **ML** | ML-специалист | данные, Ollama и модель, промпты, JSON-схема NLU, тестовый набор и замер точности | `data/`, `ml/` |

**Правила взаимодействия:**
- Контракты в `CLAUDE.md` (разделы 6–10) — закон. Хочешь изменить, сначала правишь `CLAUDE.md` и говоришь остальным.
- Никто никого не ждёт:
  - J1 работает на `FakeBankClient`, пока нет mock;
  - J2 делает UI на `ui/sample-response.json`, пока нет агента;
  - ML гоняет модель напрямую через HTTP Ollama, без агента.
- **Сегодня E2E работает без LLM** (на регулярках). LLM подключается флагом `llm.enabled=true`, только если всё остальное уже работает.
- Коммиты в `main` маленькие и частые; перед push выполнять `git pull --rebase`. Каждый правит только свои папки.

Время указано от старта: Т+0:00 … Т+6:00.

---

## Т+0:00–0:30. Общий старт (все трое)

| Шаг | Кто | Что сделать | Результат |
|---|---|---|---|
| 0.1 | все | Прочитать `CLAUDE.md` целиком (10 мин) | все понимают контракты и красные линии |
| 0.2 | J1 | Завести удалённый репозиторий (GitHub/GitLab, **приватный**), запушить текущее (`CLAUDE.md`, `PLAN.md`, `DAY1.md`, `.gitignore`), раздать доступ | у всех клон |
| 0.3 | ML | Установить Ollama на машину с RTX 3050, запустить в фоне `ollama pull qwen3:4b`, `ollama pull qwen2.5:3b`, `ollama pull gemma3:4b` | модели качаются |
| 0.4 | ML | Сделать Ollama доступной для команды по локальной сети: переменная `OLLAMA_HOST=0.0.0.0:11434`, правило брандмауэра на порт 11434. Сообщить IP | J1 знает `llm.base-url` |
| 0.5 | все | Вопросы организаторам (раздел 6 `PLAN.md`: невалидные IBAN, УНП АСТРА, счета клиентов). Задаёт J1 | вопросы заданы |

---

## J1: ядро агента (`agent-core/`)

**J1.1 (Т+0:30–1:00). Каркас**
- [ ] Spring Initializr: Maven, Java 21, Spring Boot 3.5.x, group `by.hack`, artifact `agent-core`, зависимости `Spring Web`, `Validation`.
- [ ] `application.yml` из `CLAUDE.md`, раздел 5.
- [ ] DTO-records в `by.hack.agent.bank.dto`: `ClientDto`, `CounterpartyDto`, `BalanceDto(accountNumber, clientId, CurrencyDto currency, String balance)`, `DocumentDto`, `StatusDto`, `AttributeDto(enumName, value)`, `ApiErrorDto`. Имена полей строго по `CLAUDE.md` 6.4.
- [ ] Интерфейс `BankClient` (7 методов: getClient, getCounterparties, getBalance, getDocuments, createDocument, patchDocument, sign).
- [ ] `FakeBankClient`: читает `data/` (появится от ML к Т+1:00; до этого 1–2 документа захардкодить в тесте).
- [ ] Коммит «каркас agent-core».

**J1.2 (Т+1:00–1:30). Разбор запроса и поиск контрагента**
- [ ] `ParsedRequest` (формат = контракт E в `CLAUDE.md`: те же поля, что вернёт LLM).
- [ ] `FallbackParser`:
  - `повтор\w*` → `REPEAT_PAYMENT`, контрагент = текст после «платёж/платеж/оплату/поставщику»;
  - `^(да|подтверждаю|ок)\b` → `CONFIRM`;
  - `^(нет|отмена|не надо)\b` → `REJECT`;
  - иначе `UNKNOWN`.
- [ ] `CounterpartyResolver`:
  - нормализация: нижний регистр, `ё→е`, убрать кавычки, `ООО/УП/ОАО/ЧУП/ИП`;
  - обрезка падежного окончания (1–2 буквы) у слов длиннее 4 букв;
  - сравнение `contains` в обе стороны;
  - результат: `Found(cp) | NotFound(candidates) | Ambiguous(list)`.
- [ ] JUnit: «повтори последний платёж астре» → ООО АСТРА; «повтори платёж ромашке» → NotFound.

**J1.3 (Т+1:30–2:30). План, исполнитель, трасса**
- [ ] `Step(title, Function<ExecutionContext, StepResult>)`; `StepResult = OK | EMPTY(msg) | FAILED(msg) | WAIT_CONFIRM`.
- [ ] `ExecutionContext`: clientId, counterparty, lastDocument, draft, `Trace`, `List<StepView>` (для `plan[]` в ответе).
- [ ] `Trace`: `facts(text, source)`, `assumptions`, `gaps`, `steps`.
- [ ] Шаблон `REPEAT_PAYMENT`:
  1. «Найти контрагента в справочнике» → `getCounterparties` → resolver.
  2. «Найти последний платёж» → `getDocuments(docType=PAYDOCBY)` → **фильтр по контрагенту в агенте** (сравнение по `COMMON_COLUMNS_CONTRAGENT` и УНП; записать в трассу, что фильтровал агент) → сортировка по `COMMON_COLUMNS_DOC_DATE` по убыванию → первый. Пусто → `EMPTY` + `suggestions`.
  3. «Сформировать черновик» → `DraftBuilder`.
  4. «Проверить остаток» → `getBalance(счёт плательщика)`; если суммы не хватает → добавить в `gaps`/предупреждение.
  5. «Ожидание подтверждения» → `WAIT_CONFIRM`.
  6. «Создать документ» → 7. «Заполнить реквизиты» → 8. «Подписать и отправить».
- [ ] `Executor.run(plan, ctx)` останавливается на `WAIT_CONFIRM`; `Executor.resume(ctx)` продолжает с шага 6.

**J1.4 (Т+2:30–3:15). Черновик и подтверждение**
- [ ] `DraftBuilder.fromDocument(doc)`:
  - копирует из документа (`source=API`): CONTRAGENT, CONTRAGENT_IDENTIFICATION_NUMBER, CONTRAGENT_ACCOUNT, CONTRAGENT_BANK_BIC, CONTRAGENT_BANK_NAME, CONTRAGENT_BANK_COUNTRY_CODE, AMOUNT, PAYMENT_PURPOSE, CUSTOMER_ACCOUNT, CUSTOMER_UNP, CUSTOMER_CURRENCY_CODE, PAYMENT_TYPE, PAYMENT_URGENCY, CHARGES_TYPE;
  - ставит сам (`source=AGENT`): DOC_DATE = сегодня, DOC_NUMBER = максимальный номер + 1;
  - **не копирует** DATE_RECEIVED, DATE_EXECUTION, DOC_REFERENCE.
- [ ] `DraftHasher` по контракту D (`CLAUDE.md`, раздел 9) + unit-тест: невидимый пробел не меняет хеш, изменение суммы меняет.
- [ ] `SessionStore` (`ConcurrentHashMap<sessionId, Session>`): `ctx`, `activeDraft`, `lastTrace`.
- [ ] `ConfirmationService.confirm(sessionId, draftId, hash)`:
  - нет черновика или `state != AWAITING_CONFIRM` → 409;
  - хеш не совпал → 409 «реквизиты изменились»;
  - иначе `CONFIRMED` → аудит `CONFIRMATION_GRANTED` → `executor.resume`.
- [ ] `ConfirmationService.reject` → `REJECTED` → аудит → «Операция отменена, в банк ничего не отправлено».
- [ ] Защита: `createDocument/patchDocument/sign` принимают `Draft` и бросают `IllegalStateException`, если `state != CONFIRMED`.

**J1.5 (Т+3:15–3:45). Журнал аудита**
- [ ] `AuditLogger`: строка JSON в `logs/audit.jsonl` + список в памяти. Поля по контракту C.
- [ ] `AuditingBankClient` — декоратор над любым `BankClient`: генерирует `X-Request-ID`, меряет `latencyMs`, пишет `API_CALL`/`API_ERROR`.
- [ ] Расставить события: USER_MESSAGE, INTENT_PARSED, PLAN_BUILT, DRAFT_CREATED, CONFIRMATION_REQUESTED/GRANTED/REJECTED, DOCUMENT_SIGNED.

**J1.6 (Т+3:45–4:30). Контроллеры и HTTP-клиент**
- [ ] `AgentController`: `POST /api/chat`, `/api/drafts/{id}/confirm`, `/api/drafts/{id}/reject`, `GET /api/audit` (контракт B).
- [ ] `ResponseComposer` (шаблонный, без LLM): `reply` по результату + `plan`, `draft`, `facts`, `assumptions`, `gaps`, `suggestions`. После sign текст: «Документ №… принят банком. Это ещё не означает исполнение: дальше его проверит банк, статус можно уточнить».
- [ ] `HttpBankClient` на `RestClient`, таймаут 5 с, разбор `ApiErrorDto` → `BankApiException(status, message)`.
- [ ] `agent-core/requests.http`: сценарий целиком через HTTP.

---

## J2: mock банка (`mock-bank/`) и UI (`ui/`)

**J2.1 (Т+0:30–1:00). Каркас mock**
- [ ] Spring Initializr: Maven, Java 21, Spring Boot 3.5.x, group `by.hack`, artifact `mock-bank`, зависимость `Spring Web`. `server.port=5000`, `data.dir=../data`.
- [ ] DTO-records по `CLAUDE.md` 6.4 (можно скопировать у J1 или написать первым и отдать J1, договоритесь).
- [ ] `BankStore`: при старте читает `data/*.json` в `ConcurrentHashMap`; метод `reset()` перечитывает.

**J2.2 (Т+1:00–2:00). GET-эндпоинты и ошибки**
- [ ] `RequestIdFilter` (`OncePerRequestFilter`): нет `X-Request-ID` → 400 в формате ошибки; каждый запрос пишет в консоль: метод, путь, requestId, код.
- [ ] `@RestControllerAdvice` → `{timestamp, status, error, message, path}` для всех ошибок.
- [ ] `GET /api/v1/clients/{id}` → 404 «Клиент с id=… не найден».
- [ ] `GET /api/v1/clients/{id}/counterparties`: фильтры `unp` (точное совпадение), `name` (частичное, без учёта регистра); ответ — массив в корне.
- [ ] `GET /api/v1/accounts/{accountNumber}/balance` → 404, если счёта нет. Проверка IBAN mod 97 → 400, **только если `mock.strict-iban=true`** (по умолчанию false, см. `PLAN.md` раздел 6).
- [ ] `GET /api/v1/clients/{id}/documents`:
  - фильтры `docType, statusId, dateFrom, dateTo, isFavorite`;
  - пагинация `limit` (по умолчанию 20, макс. 100), `offset`;
  - дата документа берётся из `COMMON_COLUMNS_DOC_DATE` (`dd.MM.yyyy`);
  - невалидная дата → 400; пусто → `[]`.

**J2.3 (Т+2:00–2:45). Изменяющие эндпоинты**
- [ ] `POST /api/v1/clients/{id}/documents` → 201, `Location`, `{"id": …}`. Новый документ: id = max+1, статус 17001 «Черновик», атрибуты пустые, `isFavorite=false`.
- [ ] `PATCH /api/v1/clients/{id}/documents/{docId}`:
  - атрибуты сливаются по `enumName`;
  - статус → 17010 «Готов к подписанию»;
  - если статус 17020/17041/17050 → 409 «Редактирование запрещено: документ id=… находится в статусе '…'»;
  - нет документа → 404.
- [ ] `POST …/{docId}/sign`:
  - статус не 17010 → 409;
  - иначе добавить `COMMON_COLUMNS_DATE_RECEIVED` = сейчас (`dd.MM.yyyy HH:mm:ss`), статус 17020 «Принят банком»;
  - вернуть документ целиком.
- [ ] Новые документы сразу видны в `GET /documents`.

**J2.4 (Т+2:45–3:00). Проверка mock**
- [ ] `mock-bank/requests.http`: все 7 эндпоинтов + без `X-Request-ID` (400) + неизвестный клиент (404) + PATCH подписанного (409).
- [ ] Прогнать, закоммитить, **написать J1: «mock готов на :5000»**.

**J2.5 (Т+3:00–4:30). UI (`ui/index.html`, `ui/app.js`, `ui/styles.css`, без фреймворков)**
- [ ] `ui/sample-response.json`: пример `AgentResponse` из `CLAUDE.md`, раздел 7. UI сначала рисует его.
- [ ] Раскладка: слева чат (лента + поле ввода + Enter), справа три блока: **План**, **Черновик**, **Факты**.
- [ ] `sessionId = crypto.randomUUID()`, хранится в `localStorage`; кнопка «Новая сессия».
- [ ] План: шаги с иконками ✓ DONE, ⏳ RUNNING, ⏸ WAITING, ✗ FAILED, – SKIPPED.
- [ ] Черновик: таблица «Поле / Значение». Фон строки: `API` зелёный, `AGENT` жёлтый, `MISSING` красный; `error` выводится красным под значением. Кнопки **«Подписать и отправить»** (шлёт `confirm` с `hash`) и **«Отмена»** активны только при `AWAITING_CONFIRM`, после клика блокируются. Показывать таймер до `expiresAt`.
- [ ] Факты / допущения / пробелы: три списка мелким шрифтом, у фактов указан источник.
- [ ] Кнопка «Аудит» → `GET /api/audit?sessionId=` → таблица (время, тип, эндпоинт, код, draftHash).
- [ ] UI раздаётся из agent-core (`static-locations: file:../ui/`), CORS не нужен.

**J2.6 (если успел до Т+4:30). Включатель сбоев**
- [ ] `POST /admin/faults {endpoint, mode}`, `GET /admin/faults`, `POST /admin/reset` по `CLAUDE.md` 6.6.

---

## ML: данные, модель, NLU (`data/`, `ml/`)

**ML.1 (Т+0:30–1:15). Данные в `data/` (блокирует J1 и J2, поэтому первым делом)**
- [ ] Из docx в `Хакатон/` для клиента **2000000020**:
  - `data/clients.json` (массив, все клиенты из «Клиенты список.docx»);
  - `data/counterparties/2000000020.json`: **массив в корне** `[{"counterparty_id","name","unp","account","bank","bic"}]` (привязка клиент ↔ контрагент из «Контрагенты список.docx»);
  - `data/documents/2000000020.json` (массив документов, формат `CLAUDE.md` 6.4, один в один как в docx);
  - `data/balances.json`: `[{"accountNumber","clientId","currency":{"code":"933","alphaCode":"BYN"},"balance":"24950.00"}]`.
- [ ] `data/statuses.json` по таблице `CLAUDE.md` 6.5.
- [ ] Проверить валидность каждого файла (`python -m json.tool file` или `jq . file`). Типичные проблемы при копировании из Word: «ёлочки» вместо кавычек, неразрывные пробелы.
- [ ] Коммит, **написать J1 и J2: «данные в data/»**.

**ML.2 (Т+1:15–2:00). Выбор модели под 4 ГБ видеопамяти**
- [ ] Для каждой модели (`qwen3:4b`, `qwen2.5:3b`, `gemma3:4b`):
  - `ollama ps`: модель целиком на GPU (`100% GPU`), иначе будет медленно;
  - `nvidia-smi`: занятая память;
  - время ответа холодное и тёплое на 5 фразах;
  - доля валидного JSON при `format` = JSON-схема.
- [ ] Параметры запроса: `temperature: 0`, `num_ctx: 4096`, `keep_alive: "30m"`, для qwen3 `think: false`.
- [ ] Критерии: тёплый ответ < 3 с, 100% валидный JSON, адекватный русский. Выбрать модель, записать замеры в `ml/README.md`.

**ML.3 (Т+2:00–2:45). Контракт NLU (контракт E в `CLAUDE.md`)**
- [ ] `ml/prompts/nlu_schema.json`: JSON-схема ответа (поля из контракта E, все обязательны, значения `null` разрешены).
- [ ] `ml/prompts/nlu_system.txt`:
  - описание каждого интента одной строкой + 2 примера;
  - правила: не выдумывать, нет в тексте → `null`; сумму писать как в тексте, включая минус (валидирует код); контрагента писать как в тексте, без нормализации; относительные периоды переводить в даты от `{{today}}`;
  - 10–15 few-shot пар «фраза → JSON».
- [ ] `ml/README.md`: **точный HTTP-запрос к Ollama** (`curl` на `/api/chat` со всеми параметрами). J1 повторит его в Java один в один.

**ML.4 (Т+2:45–3:45). Тестовый набор и скрипт оценки**
- [ ] `ml/eval/nlu_cases.jsonl`, 50 строк `{"text": "...", "expected": {...}}`:
  - по 4–6 на каждый интент;
  - неоднозначные («переведи денег», «оплати поставщику»);
  - некорректные («переведи -500 астре»);
  - падежи («Белтехсервису», «астре»), опечатки, разговорные («скинь бабки…»);
  - подтверждения и отказы («давай», «не, стоп»);
  - вопросы «почему?».
- [ ] `ml/eval/run_eval.py` (только стандартная библиотека, ходит в локальную Ollama): точность интента, точность слотов по каждому полю, доля невалидного JSON, p50/p95 времени ответа. Итог выводит таблицей и пишет в `ml/eval/results/<дата>-<модель>.md`.

**ML.5 (Т+3:45–4:30). Итерации промпта**
- [ ] Цель: интент ≥ 90%, контрагент ≥ 85%, невалидный JSON 0%.
- [ ] Ошибки, которые промпт не лечит, выписать в `ml/README.md` → J1 закроет их в `FallbackParser` или валидаторе.

**ML.6 (Т+4:30–5:15). Помощь в интеграции**
- [ ] Вместе со всеми тестировать E2E через UI, заводить баги.
- [ ] Скрипт прогрева `ml/warmup.sh` (запрос с `keep_alive: "-1"`, чтобы модель не выгружалась).

**ML.7 (Т+5:15–6:00). Подключение LLM к агенту (если E2E уже работает)**
- [ ] Вместе с J1: `OllamaIntentExtractor` в `agent-core` (`RestClient` → `/api/chat`, промпт и схема читаются из `ml/prompts/`), включение по `llm.enabled=true`, при любой ошибке или таймауте 5 с → `FallbackParser`.
- [ ] Если интеграцию не успели: черновик промпта формулировки ответа `ml/prompts/compose_system.txt` («перескажи, используя ТОЛЬКО факты из JSON; раздели факты, допущения, пробелы»).

---

## Т+4:30–5:15. Интеграция (все трое)

1. J1: `bank.mode=http`, J2 запускает mock, J1 запускает agent, все открывают `http://<IP J1>:8080`.
2. Прогон целевого сценария. Типичные проблемы:
   - сумма строкой (`"5000.00"`) против числа;
   - формат даты;
   - кодировка UTF-8;
   - поле не совпало с контрактом → чинит тот, кто отступил от `CLAUDE.md`.
3. «Отмена» → в консоли mock **нет** POST/PATCH/sign.
4. `logs/audit.jsonl`: все вызовы с `requestId`, `CONFIRMATION_GRANTED` с `draftHash`, `DOCUMENT_SIGNED`.

## Т+5:15–6:00. Закрепление

- J1 + J2: три прогона с нуля (рестарт обоих сервисов), коммит, тег `day1-e2e`.
- J1, если осталось время: таймаут подтверждения 120 с → `EXPIRED` + событие в журнале (+ ML.7).
- J2, если осталось время: включатель сбоев (J2.6).
- Все, последние 10 минут: отметить готовое в `PLAN.md`, раздел 7; список «утро дня 2» для каждого.

---

## Проверка перед уходом ✅
- [ ] UI → «повтори последний платёж астра» → план из 8 шагов: 1–4 ✓, 5 ⏸
- [ ] Карточка черновика: сумма, получатель, УНП, счёт, BIC, назначение; цвета источников
- [ ] «Подписать и отправить» → «Документ … принят банком. Это ещё не исполнение…»
- [ ] В mock новый документ в статусе «Принят банком»; повторный поиск его находит
- [ ] «Отмена» → ни одного изменяющего вызова в mock
- [ ] `audit.jsonl`: все API-вызовы с `X-Request-ID`, `CONFIRMATION_GRANTED/REJECTED` с хешем
- [ ] ML: выбрана модель, есть замеры, промпт v1, тестовый набор и первый результат оценки
- [ ] Всё закоммичено и запушено

**Если к Т+4:30 отстаёте:**
- J2 урезает UI до чата и двух кнопок;
- J1 выкидывает шаг «Проверить остаток»;
- ML откладывает интеграцию LLM на утро.

**Никогда не выкидывать подтверждение и журнал.**
