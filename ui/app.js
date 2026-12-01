// Владелец J2. Контракт agent <-> UI: CLAUDE.md, раздел 7.
// Пока agent-core не готов, USE_SAMPLE = true: рисуем ui/sample-response.json.
const USE_SAMPLE = true;

const sessionId = localStorage.getItem('sessionId') ?? (() => {
  const id = crypto.randomUUID();
  localStorage.setItem('sessionId', id);
  return id;
})();

let currentDraft = null;

async function post(url, body) {
  const res = await fetch(url, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(body),
  });
  return res.json();
}

async function sendMessage(text) {
  // TODO J2: добавить сообщение пользователя в ленту
  const resp = USE_SAMPLE
    ? await (await fetch('sample-response.json')).json()
    : await post('/api/chat', { sessionId, text });
  render(resp);
}

function render(resp) {
  // TODO J2: reply -> лента; plan -> #plan; draft -> #draft-block; facts / assumptions / gaps -> списки
  currentDraft = resp.draft;
  console.log('AgentResponse', resp);
}

async function confirmDraft() {
  if (!currentDraft) return;
  render(await post(`/api/drafts/${currentDraft.id}/confirm`, { sessionId, hash: currentDraft.hash }));
}

async function rejectDraft() {
  if (!currentDraft) return;
  render(await post(`/api/drafts/${currentDraft.id}/reject`, { sessionId }));
}

document.getElementById('chat-form').addEventListener('submit', (e) => {
  e.preventDefault();
  const input = document.getElementById('chat-input');
  if (input.value.trim()) sendMessage(input.value.trim());
  input.value = '';
});
document.getElementById('btn-confirm').addEventListener('click', confirmDraft);
document.getElementById('btn-reject').addEventListener('click', rejectDraft);
document.getElementById('btn-new-session').addEventListener('click', () => {
  localStorage.removeItem('sessionId');
  location.reload();
});
// TODO J2: btn-audit -> GET /api/audit?sessionId=... -> #audit-table в #audit-dialog
