'use strict';
const el = id => document.getElementById(id);
const node = (tag, text, className = '') => Object.assign(document.createElement(tag), {textContent:text,className});
let token = sessionStorage.getItem('admin');
let expiry = 0;
let revision = 0;
el('address').textContent = location.origin;

function session(value) {
  revision++;
  token = value;
  if (value) sessionStorage.setItem('admin', token);
  else sessionStorage.removeItem('admin');
  el('welcome').hidden = !!token;
  el('exit').hidden = el('board').hidden = !token;
  el('devices').replaceChildren();
  el('groups').replaceChildren();
  el('summary').textContent = '';
  el('code').textContent = '';
  el('ticket').hidden = true;
  el('login').reset();
}

async function api(path, method = 'GET', data) {
  const headers = {'Content-Type':'application/json'};
  const current = token;
  if (current) headers.Authorization = 'Bearer ' + current;
  const res = await fetch('/v1/' + path, {method, headers, body:JSON.stringify(data)});
  if (res.status === 401 && current && token === current) session(null);
  if (!res.ok) {
    const errors = {
      401: current ? 'La sesión caducó. Vuelve a entrar.' : 'Usuario o contraseña incorrectos.',
      400:'Revisa el nombre del grupo. Usa letras, números, espacios, puntos, guiones o guiones bajos.',
      429:'Demasiados intentos. Espera un minuto.',
      404:'Recurso no disponible. Comprueba la configuración del servidor.'
    };
    throw new Error(errors[res.status] || 'No se pudo completar la operación.');
  }
  return method === 'DELETE' ? null : res.json();
}

async function run(fn, button) {
  if (button) button.disabled = true;
  try {
    await fn();
    el('message').hidden = true;
  } catch(e) {
    el('message').textContent = e instanceof TypeError ? 'No hay conexión con el servidor.' : e.message;
    el('message').hidden = false;
  } finally {
    if (button) button.disabled = false;
  }
}

function card(d) {
  const box = node('section','','device');
  const title = node('div','','row');
  const state = !d.approved ? 'Por aprobar' : d.online ? 'En línea' : 'Desconectado';
  title.append(node('h2',d.name),node('b',state,!d.approved ? 'waiting' : d.online ? 'online' : ''));
  const r = d.lastReport;
  box.append(title,node('p','Grupo · ' + d.group),node('h3','Huella del equipo'),node('code',d.id));
  if (r) box.append(node('p',r.files+' archivos · '+r.pending+' pendientes · '+r.conflicts+' conflictos · '+r.skipped+' omitidos'));
  const actions = node('div','','actions');
  for (const approval of (d.approved ? [false] : [true,false])) {
    const label = approval ? 'Aprobar' : 'Retirar';
    const btn = node('button',label,approval ? '' : 'danger');
    btn.onclick = () => run(async () => {
      const warning = approval ? 'Podrá leer, editar y borrar los archivos del grupo. Comprueba la huella.' :
        'Se cortará el acceso. Conservará las copias que ya recibió.';
      if (!confirm(label+' '+d.name+' · '+d.group+' ?\n'+warning+'\n'+d.id)) return;
      await api('devices/'+d.id+(approval ? '/approve' : ''),approval ? 'POST' : 'DELETE');
      await refresh();
    },btn);
    actions.append(btn);
  }
  box.append(actions);
  return box;
}

async function refresh() {
  const id = ++revision;
  const list = await api('devices');
  if (id !== revision || !token) return;
  list.sort((a,b) => Number(a.approved)-Number(b.approved) || a.name.localeCompare(b.name));
  el('summary').textContent = list.filter(d=>d.online).length+' en línea · '+list.filter(d=>!d.approved).length+' por aprobar · '+list.length+' en total';
  el('devices').replaceChildren(...list.map(card));
  if (!list.length) el('devices').append(node('p','Crea una invitación para conectar el primer equipo.'));
  el('groups').replaceChildren(...Array.from(new Set(list.map(d=>d.group)),g=>new Option(g,g)));
}
el('login').onsubmit = e => {
  e.preventDefault();
  run(async () => {
    const data = Object.fromEntries(new FormData(el('login')));
    el('login').elements.password.value = '';
    session((await api('session','POST',data)).token);
    await refresh();
  },e.submitter);
};
el('invite').onsubmit = e => {
  e.preventDefault();
  run(async () => {
    const ticket = await api('invites?group='+encodeURIComponent(el('invite').elements.group.value.trim()),'POST');
    if (!token) return;
    expiry = ticket.expires;
    el('ticket').hidden = false;
    el('code').textContent = ticket.code;
    el('copy').textContent = 'Copiar código';
    el('expires').textContent = 'Caduca a las '+new Date(expiry).toLocaleTimeString();
  },e.submitter);
};
el('copy').onclick = () => run(async () => {
  await navigator.clipboard.writeText(el('code').textContent);
  el('copy').textContent = 'Copiado';
});
el('exit').onclick = () => run(async () => {
  try { await api('session','DELETE'); } finally { session(null); }
});
el('refresh').onclick = () => run(refresh);
session(token);
if (token) run(refresh);
setInterval(() => {
  if (token && !document.hidden) run(refresh);
  if (Date.now() >= expiry) {
    el('code').textContent = '';
    el('ticket').hidden = true;
  }
},5000);
