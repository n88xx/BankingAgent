// Владелец J2. Контракт agent <-> UI: CLAUDE.md, раздел 7.
// Весь текст от агента выводится только через textContent (никакого innerHTML с данными) — защита от XSS.
'use strict';

const MOCK_ADMIN = 'http://127.0.0.1:5000/admin'; // не localhost: на macOS порт 5000 по IPv6 занимает AirPlay

const STATUS_TEXT = {
  PENDING: 'ожидает', RUNNING: 'выполняется', DONE: 'выполнен',
  WAITING: 'ждёт вас', FAILED: 'не выполнен', SKIPPED: 'пропущен',
};
const STATE_TEXT = {
  AWAITING_CONFIRM: 'ждёт подтверждения', CONFIRMED: 'подтверждён',
  REJECTED: 'отменён', EXPIRED: 'истёк',
};
const KIND_TEXT = {
  ANSWER: 'ответ', CLARIFICATION: 'уточнение', DRAFT: 'черновик', RESULT: 'результат', ERROR: 'ошибка',
};

let sessionId = localStorage.getItem('sessionId');
if (!sessionId) {
  sessionId = crypto.randomUUID();
  localStorage.setItem('sessionId', sessionId);
}

let currentDraft = null;
let timerHandle = null;
let busy = false;

const $ = (id) => document.getElementById(id);

function el(tag, opts = {}, ...children) {
  const node = document.createElement(tag);
  if (opts.cls) node.className = opts.cls;
  if (opts.text != null) node.textContent = opts.text;
  if (opts.title) node.title = opts.title;
  for (const c of children) if (c) node.append(c);
  return node;
}

// ---------------------------------------------------------------- сеть

async function post(url, body) {
  let res;
  try {
    res = await fetch(url, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(body),
    });
  } catch (e) {
    return offline();
  }
  // agent-core отвечает AgentResponse и на 4xx/409 — рисуем его как есть
  try {
    return await res.json();
  } catch (e) {
    return { kind: 'ERROR', reply: `Агент ответил ${res.status} без понятного текста. Попробуйте ещё раз.`, draft: null };
  }
}

function offline() {
  return {
    kind: 'ERROR',
    reply: 'Агент недоступен: не удалось связаться с agent-core. Проверьте, что он запущен (порт 8080), и повторите.',
    draft: null,
  };
}

// ---------------------------------------------------------------- лента

function addMessage(who, text, kind) {
  const box = $('messages');
  const msg = el('div', { cls: `msg ${who}` + (kind ? ` kind-${kind}` : '') });
  if (who === 'agent' && kind) msg.append(el('div', { cls: 'kind', text: KIND_TEXT[kind] ?? kind }));
  // переносы строк сохраняются CSS-свойством white-space: pre-wrap
  msg.append(el('div', { cls: 'text', text }));
  box.append(msg);
  box.scrollTop = box.scrollHeight;
  return msg;
}

function setBusy(on) {
  busy = on;
  $('btn-send').disabled = on;
  $('chat-input').disabled = on;
  document.querySelectorAll('#suggestions button').forEach((b) => { b.disabled = on; });
  updateDraftButtons();
  let typing = document.getElementById('typing');
  if (on && !typing) {
    typing = el('div', { cls: 'msg agent typing', text: 'Агент работает…' });
    typing.id = 'typing';
    $('messages').append(typing);
    $('messages').scrollTop = $('messages').scrollHeight;
  } else if (!on && typing) {
    typing.remove();
  }
}

async function sendMessage(text) {
  if (busy || !text) return;
  addMessage('user', text);
  setBusy(true);
  const resp = await post('/api/chat', { sessionId, text });
  setBusy(false);
  render(resp);
}

// ---------------------------------------------------------------- отрисовка AgentResponse

function render(resp) {
  if (!resp || typeof resp !== 'object') resp = offline();
  addMessage('agent', resp.reply ?? '(пустой ответ)', resp.kind);
  renderPlan(resp.plan);
  renderDraft(resp.draft ?? null);
  renderList('facts', resp.facts, (f) => {
    const li = el('li', { text: f.text });
    if (f.source) li.append(el('div', { cls: 'source', text: f.source }));
    return li;
  });
  renderList('assumptions', resp.assumptions, (a) => el('li', { text: a }));
  renderList('gaps', resp.gaps, (g) => el('li', { text: g }));
  renderSuggestions(resp.suggestions);
  $('chat-input').focus();
}

function renderPlan(plan) {
  const ol = $('plan');
  ol.replaceChildren();
  if (!plan || plan.length === 0) {
    ol.append(el('li', { cls: 'muted', text: 'Плана нет — ответ без обращения к операциям' }));
    return;
  }
  for (const step of plan) {
    const li = el('li', { cls: `step st-${step.status}` });
    li.append(el('span', { cls: 'dot' }), el('span', { text: step.title }),
      el('span', { cls: 'st', text: STATUS_TEXT[step.status] ?? step.status }));
    ol.append(li);
  }
}

function renderList(id, items, make) {
  const ul = $(id);
  ul.replaceChildren();
  if (!items || items.length === 0) {
    ul.append(el('li', { cls: 'muted', text: '—' }));
    return;
  }
  items.forEach((x) => ul.append(make(x)));
}

function renderSuggestions(list) {
  const box = $('suggestions');
  box.replaceChildren();
  (list ?? []).forEach((s) => {
    const b = el('button', { cls: 'suggestion', text: s });
    b.type = 'button';
    b.addEventListener('click', () => sendMessage(s));
    box.append(b);
  });
}

function renderDraft(draft) {
  currentDraft = draft;
  clearInterval(timerHandle);
  const block = $('draft-block');
  if (!draft) {
    block.hidden = true;
    return;
  }
  block.hidden = false;
  $('draft-state').textContent = STATE_TEXT[draft.state] ?? draft.state;
  $('draft-state').className = `state state-${draft.state}`;

  const table = $('draft-fields');
  table.replaceChildren();
  for (const f of draft.fields ?? []) {
    const tr = el('tr', { cls: `src-${f.source}` + (f.error ? ' has-error' : '') });
    const value = el('td', { cls: 'value', text: f.value ?? '—' });
    if (f.error) value.append(el('div', { cls: 'field-error', text: f.error }));
    tr.append(el('th', { text: f.label ?? f.key, title: f.key }), value);
    table.append(tr);
  }
  $('draft-hash').textContent = draft.hash ? `Хеш черновика (подписывается): ${draft.hash.slice(0, 16)}…` : '';
  startTimer(draft);
  updateDraftButtons();
}

function startTimer(draft) {
  const box = $('draft-timer');
  if (draft.state !== 'AWAITING_CONFIRM' || !draft.expiresAt) {
    box.textContent = '';
    return;
  }
  const end = Date.parse(draft.expiresAt);
  const tick = () => {
    const left = Math.max(0, Math.round((end - Date.now()) / 1000));
    box.textContent = left > 0
      ? `Черновик действует ещё ${Math.floor(left / 60)}:${String(left % 60).padStart(2, '0')}`
      : 'Время подтверждения истекло — черновик больше нельзя отправить.';
    box.className = left <= 20 ? 'warn' : '';
    if (left === 0) {
      clearInterval(timerHandle);
      updateDraftButtons(true);
    }
  };
  tick();
  timerHandle = setInterval(tick, 1000);
}

function updateDraftButtons(expired = false) {
  const active = !!currentDraft && currentDraft.state === 'AWAITING_CONFIRM' && !busy && !expired;
  $('btn-confirm').disabled = !active;
  $('btn-reject').disabled = !active;
}

async function confirmDraft() {
  if (!currentDraft || currentDraft.state !== 'AWAITING_CONFIRM') return;
  addMessage('user', 'Подписать и отправить');
  setBusy(true);
  const resp = await post(`/api/drafts/${encodeURIComponent(currentDraft.id)}/confirm`,
    { sessionId, hash: currentDraft.hash });
  setBusy(false);
  render(resp);
}

async function rejectDraft() {
  if (!currentDraft || currentDraft.state !== 'AWAITING_CONFIRM') return;
  addMessage('user', 'Отмена');
  setBusy(true);
  const resp = await post(`/api/drafts/${encodeURIComponent(currentDraft.id)}/reject`, { sessionId });
  setBusy(false);
  render(resp);
}

// ---------------------------------------------------------------- аудит

const AUDIT_COLUMNS = [
  ['ts', 'Время'], ['type', 'Событие'], ['method', 'Метод'], ['endpoint', 'Эндпоинт'],
  ['httpStatus', 'Код'], ['latencyMs', 'мс'], ['requestId', 'X-Request-ID'], ['draftHash', 'Хеш черновика'], ['details', 'Детали'],
];

async function openAudit() {
  const table = $('audit-table');
  table.replaceChildren(el('tr', {}, el('td', { text: 'Загрузка…' })));
  if (!$('audit-dialog').open) $('audit-dialog').showModal();
  let events;
  try {
    const res = await fetch(`/api/audit?sessionId=${encodeURIComponent(sessionId)}`);
    events = await res.json();
  } catch (e) {
    table.replaceChildren(el('tr', {}, el('td', { text: 'Журнал недоступен: agent-core не отвечает.' })));
    return;
  }
  if (!Array.isArray(events)) {
    table.replaceChildren(el('tr', {}, el('td', { text: events?.reply ?? 'Журнал недоступен.' })));
    return;
  }
  const head = el('tr');
  AUDIT_COLUMNS.forEach(([, title]) => head.append(el('th', { text: title })));
  table.replaceChildren(head);
  if (events.length === 0) {
    table.append(el('tr', {}, el('td', { text: 'В этой сессии событий ещё нет.' })));
    return;
  }
  for (const e of events) {
    const tr = el('tr', { cls: `ev-${e.type}` });
    for (const [key] of AUDIT_COLUMNS) {
      let v = e[key];
      if (key === 'ts' && v) v = new Date(v).toLocaleTimeString('ru-RU', { timeZone: 'Europe/Minsk' });
      if ((key === 'requestId' || key === 'draftHash') && v) v = String(v).slice(0, 12) + '…';
      if (key === 'details') v = v && Object.keys(v).length ? JSON.stringify(v) : '';
      tr.append(el('td', { text: v ?? '', title: key === 'details' ? (v ?? '') : String(e[key] ?? '') }));
    }
    table.append(tr);
  }
}

// ---------------------------------------------------------------- демо-сбои

async function faultStatus(text) {
  const box = $('fault-status');
  if (text) { box.textContent = text; return; }
  try {
    const res = await fetch(`${MOCK_ADMIN}/faults`);
    const active = await res.json();
    const list = Object.entries(active).map(([k, v]) => `${k}: ${v}`);
    box.textContent = list.length ? `Активные сбои — ${list.join(', ')}` : 'Сбоев нет, mock-bank работает штатно.';
  } catch (e) {
    box.textContent = 'mock-bank не отвечает на 127.0.0.1:5000 (или агент в режиме fake — сбои не действуют).';
  }
}

async function applyFault() {
  try {
    const res = await fetch(`${MOCK_ADMIN}/faults`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ endpoint: $('fault-endpoint').value, mode: $('fault-mode').value }),
    });
    if (!res.ok) return faultStatus(`Не применилось: mock-bank ответил ${res.status}`);
  } catch (e) {
    return faultStatus('mock-bank не отвечает на 127.0.0.1:5000.');
  }
  faultStatus();
}

async function resetFaults() {
  try {
    await fetch(`${MOCK_ADMIN}/reset`, { method: 'POST' });
  } catch (e) {
    return faultStatus('mock-bank не отвечает на 127.0.0.1:5000.');
  }
  faultStatus('Данные mock-bank перезагружены, сбои выключены.');
}

// ---------------------------------------------------------------- события

$('chat-form').addEventListener('submit', (e) => {
  e.preventDefault();
  const input = $('chat-input');
  const text = input.value.trim();
  input.value = '';
  sendMessage(text);
});
$('btn-confirm').addEventListener('click', confirmDraft);
$('btn-reject').addEventListener('click', rejectDraft);
$('btn-new-session').addEventListener('click', () => {
  localStorage.removeItem('sessionId');
  location.reload();
});
$('btn-audit').addEventListener('click', openAudit);
$('btn-audit-refresh').addEventListener('click', openAudit);
$('btn-audit-close').addEventListener('click', () => $('audit-dialog').close());
$('btn-demo').addEventListener('click', () => { $('demo-dialog').showModal(); faultStatus(); });
$('btn-demo-close').addEventListener('click', () => $('demo-dialog').close());
$('btn-fault-apply').addEventListener('click', applyFault);
$('btn-fault-reset').addEventListener('click', resetFaults);

addMessage('agent',
  'Здравствуйте! Я помогаю с платежами: найти и повторить платёж, подготовить новый, показать остаток, '
  + 'спрогнозировать, хватит ли денег до конца месяца, и объяснить, почему я так решил. '
  + 'Ничего не отправляю в банк без вашего подтверждения.', 'ANSWER');
renderSuggestions([
  'Найди последний платёж АСТРА', 'Повтори последний платёж АСТРА', 'Переведи денег',
  'Хватит денег до конца месяца?', 'Какой у меня остаток?', 'Что с моим платежом?',
]);
updateDraftButtons();
