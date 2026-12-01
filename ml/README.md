# ml/ — локальная модель и NLU (владелец ML)

## 1. Выбранная модель
_Заполнить после замеров (DAY1.md, ML.2)._

| Модель | VRAM (nvidia-smi) | `ollama ps` (% GPU) | Холодный ответ, с | Тёплый ответ, с | Валидный JSON, % | Русский | Итог |
|---|---|---|---|---|---|---|---|
| qwen3:4b | | | | | | | |
| qwen2.5:3b | | | | | | | |
| gemma3:4b | | | | | | | |

## 2. Эталонный запрос к Ollama (J1 повторяет его в Java один в один)
```bash
curl -s http://localhost:11434/api/chat -d '{
  "model": "qwen3:4b",
  "stream": false,
  "think": false,
  "keep_alive": "30m",
  "options": { "temperature": 0, "num_ctx": 4096 },
  "format": <содержимое prompts/nlu_schema.json>,
  "messages": [
    { "role": "system", "content": "<prompts/nlu_system.txt, {{today}} заменён на дату YYYY-MM-DD>" },
    { "role": "user",   "content": "повтори последний платёж астре" }
  ]
}'
```
Ответ модели — в `message.content` (строка JSON по контракту E, CLAUDE.md 9.1).

## 3. Точность NLU
_Последний прогон `eval/run_eval.py`: ссылка на файл в `eval/results/`._

## 4. Известные ошибки модели → закрыть в коде (для J1)
_Список случаев, которые промпт не лечит: FallbackParser / SlotValidator._

## 5. Запуск Ollama для команды
- `OLLAMA_HOST=0.0.0.0:11434`, правило брандмауэра на порт 11434, IP машины: _..._
- Прогрев перед демо: `warmup.sh`.
