#!/usr/bin/env bash
# Запуск демо одной командой (macOS / Linux / Git Bash).
#   ./demo.sh start        mock-bank + agent-core (bank.mode=http), без LLM — самый надёжный режим
#   ./demo.sh start-llm    то же + локальная модель qwen3:4b через Ollama (Ollama должна быть запущена)
#   ./demo.sh reset        перезагрузить данные mock-bank и выключить сбои (перед каждым прогоном демо)
#   ./demo.sh status | stop
# Логи: logs/mock-bank.log, logs/agent-core.log; журнал аудита: logs/audit.jsonl
set -euo pipefail
cd "$(dirname "$0")"
ROOT=$(pwd)
MOCK=http://127.0.0.1:5000      # не localhost: на macOS порт 5000 по IPv6 занимает AirPlay Receiver
AGENT=http://127.0.0.1:8080
OLLAMA=${OLLAMA_URL:-http://127.0.0.1:11434}
mkdir -p logs

# только ответ 2xx: на macOS порт 5000 отвечает AirPlay (403), это не mock-bank
up() { curl -sf -o /dev/null -m 2 "$1"; }

wait_for() {
  local url=$1 name=$2
  for _ in $(seq 1 90); do
    if up "$url"; then echo "  ✓ $name готов: $url"; return 0; fi
    sleep 2
  done
  echo "  ✗ $name не поднялся за 3 минуты — смотрите logs/$name.log" >&2
  return 1
}

start() {
  local llm=$1
  command -v mvn >/dev/null || { echo "Нужен Maven (mvn) и Java 21" >&2; exit 1; }
  if up "$AGENT/"; then echo "agent-core уже запущен — сначала ./demo.sh stop" >&2; exit 1; fi
  if [ "$llm" = true ] && ! up "$OLLAMA/api/version"; then
    echo "Ollama не отвечает на $OLLAMA — запустите 'ollama serve' или используйте ./demo.sh start" >&2; exit 1
  fi
  echo "Запускаю mock-bank…"
  if ! up "$MOCK/admin/faults"; then
    (cd mock-bank && nohup mvn -q spring-boot:run > "$ROOT/logs/mock-bank.log" 2>&1 &)
  fi
  wait_for "$MOCK/admin/faults" mock-bank
  echo "Запускаю agent-core (bank.mode=http, llm.enabled=$llm)…"
  (cd agent-core && nohup mvn -q -DskipTests spring-boot:run \
      -Dspring-boot.run.arguments="--bank.mode=http --llm.enabled=$llm --llm.base-url=$OLLAMA" \
      > "$ROOT/logs/agent-core.log" 2>&1 &)
  wait_for "$AGENT/" agent-core
  if [ "$llm" = true ]; then
    echo "Прогреваю модель…"
    curl -s -m 60 "$OLLAMA/api/chat" -d '{"model":"qwen3:4b","stream":false,"think":false,"keep_alive":"2h","messages":[{"role":"user","content":"ок"}]}' > /dev/null \
      && echo "  ✓ модель загружена" || echo "  ! прогрев не удался — агент уйдёт на регулярки (это штатно)"
  fi
  echo
  echo "Готово. Откройте $AGENT  (вкладка «Журнал аудита» и «Демо-сбои» — в шапке)"
}

stop() {
  pkill -f AgentCoreApplication 2>/dev/null && echo "agent-core остановлен" || echo "agent-core не был запущен"
  pkill -f MockBankApplication 2>/dev/null && echo "mock-bank остановлен" || echo "mock-bank не был запущен"
}

status() {
  up "$MOCK/admin/faults" && echo "mock-bank:  работает ($MOCK), сбои: $(curl -s $MOCK/admin/faults)" || echo "mock-bank:  не запущен"
  up "$AGENT/" && echo "agent-core: работает ($AGENT)" || echo "agent-core: не запущен"
  up "$OLLAMA/api/version" && echo "Ollama:     работает ($OLLAMA)" || echo "Ollama:     не запущена (не обязательна)"
}

reset() {
  curl -s -X POST "$MOCK/admin/reset" && echo && echo "Данные mock-bank перезагружены, сбои выключены"
}

case "${1:-}" in
  start) start false ;;
  start-llm) start true ;;
  stop) stop ;;
  status) status ;;
  reset) reset ;;
  *) sed -n '2,8p' "$0"; exit 1 ;;
esac
