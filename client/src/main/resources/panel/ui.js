'use strict';
const el = id => document.getElementById(id);
const key = location.hash.slice(1) || sessionStorage.getItem('panel');
if (location.hash) {
  sessionStorage.setItem('panel', key);
  history.replaceState(null, '', '/');
}
async function api(path, body) {
  const res = await fetch('/api/' + path, {
    method: body ? 'POST' : 'GET',
    headers: {Authorization: 'Bearer ' + key, 'Content-Type': 'application/json'},
    body: JSON.stringify(body)
  });
  const data = await res.json();
  if (!res.ok) throw new Error(data);
  return data;
}
function problem(e) {
  el('error').textContent = e instanceof TypeError ? 'Sin conexión al cliente. Revisa la terminal.' : e.message;
  el('error').hidden = false;
}
let initialized = false, isPaused = false;
el('pause').onclick = () => control(isPaused ? 'resume' : 'pause');
el('syncnow').onclick = () => control('sync');
async function control(action) {
  el('error').hidden = true;
  try { await api(action, {}); await refresh(); } catch(e) { problem(e); }
}
async function refresh() {
  const {device, status, retention, limit, paused} = await api('status');
  isPaused = !!paused;
  el('pause').textContent = isPaused ? 'Reanudar' : 'Pausar';
  el('syncnow').disabled = isPaused;
  if (!initialized) {
    for (const [field, value] of Object.entries(retention)) el('policy').elements[field].value = value;
    initialized = true;
  }
  el('setup').hidden = !!device;
  el('connected').hidden = !device;
  el('settings').hidden = false;
  el('capacity').textContent = 'Límite por archivo · ' + limit + ' MiB';
  if (!device) return;
  el('device').textContent = device.name;
  el('folder').textContent = device.root;
  el('endpoint').textContent = device.server;
  el('fingerprint').textContent = device.id;
  el('state').textContent = status?.state || 'Conectando…';
  if (!status) return;
  el('stats').textContent = status.files + ' archivos · ' + status.onlinePeers + ' pares · ' +
    status.pendingRequests + ' pendientes · ' + (status.reclaimedBytes / 1048576).toFixed(1) + ' MiB liberados';
  const rows = status.transfers.map(t => t.path + ' · ' + t.bytes + ' / ' + (t.totalBytes < 0 ? '?' : t.totalBytes) + ' bytes');
  for (const file of status.conflicts) rows.push('Conflicto · ' + file);
  for (const file of [...status.skippedLocal, ...status.skippedRemote]) rows.push('Fuera del límite · ' + file);
  el('activity').replaceChildren(...rows.map(text => Object.assign(document.createElement('p'), {textContent:text})));
}
for (const id of ['join','policy']) {
  el(id).onsubmit = async event => {
    event.preventDefault();
    const button = el(id).querySelector('button');
    button.disabled = true;
    el('error').hidden = true;
    el('notice').textContent = '';
    try {
      const body = Object.fromEntries(new FormData(el(id)));
      if (id === 'join') {
        body.consent = !!body.consent;
        await api('join',body);
        el(id).reset();
      } else {
        for (const k of Object.keys(body)) body[k] = Number(body[k]);
        await api('retention',body);
        el('notice').textContent = 'Ajustes guardados';
      }
      await refresh();
    } catch(e) { problem(e); } finally { button.disabled = false; }
  };
}
async function poll() {
  try { await refresh(); } catch(e) { problem(e); }
  setTimeout(poll,3000);
}
poll();
