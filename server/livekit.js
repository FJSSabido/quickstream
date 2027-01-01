'use strict';
// Directo con invitados: el vídeo de todos pasa por LiveKit (un servidor de vídeo
// que recibe la imagen de cada móvil una sola vez y la reparte), porque con muchas
// personas a la vez ningún móvil aguanta mandarla a todos los demás uno a uno.
//
// Este servidor no toca el vídeo: solo firma los permisos (JWT de LiveKit) que
// dicen quién puede entrar en qué sala y si puede emitir o solo mirar. El secreto
// nunca sale de aquí. Sin las variables de entorno, todo queda desactivado.

const crypto = require('crypto');

const LIVEKIT_URL = (process.env.LIVEKIT_URL || '').trim();
const LIVEKIT_API_KEY = (process.env.LIVEKIT_API_KEY || '').trim();
const LIVEKIT_API_SECRET = (process.env.LIVEKIT_API_SECRET || '').trim();

const TOKEN_TTL_S = 6 * 60 * 60;       // lo que puede durar un directo
// Lo que vale el permiso de un invitado para entrar. Corto, para que a quien se expulsa
// no le sirva; a quien sigue dentro LiveKit se lo va renovando.
const GUEST_TOKEN_TTL_S = 10 * 60;
const INVITE_TTL_MS = 15 * 60 * 1000;  // una invitación sin usar caduca
const MAX_INVITES_PER_ROOM = 20;
const MAX_GUESTS = 8;                   // invitados además del anfitrión

// Para comprobar la configuración sin enseñar el secreto: el principio de la clave
// (que no es secreta), cuánto mide el secreto y si arrastra comillas o espacios.
function diagnose() {
  const rawSecret = process.env.LIVEKIT_API_SECRET || '';
  return {
    url: LIVEKIT_URL,
    keyStart: LIVEKIT_API_KEY.slice(0, 5),
    keyLength: LIVEKIT_API_KEY.length,
    secretLength: LIVEKIT_API_SECRET.length,
    secretHasQuotes: /^["']|["']$/.test(LIVEKIT_API_SECRET),
    secretHadSpaces: rawSecret !== rawSecret.trim() || /\s/.test(LIVEKIT_API_SECRET),
  };
}

function configured() {
  return !!(LIVEKIT_URL && LIVEKIT_API_KEY && LIVEKIT_API_SECRET);
}

function b64url(buf) {
  return Buffer.from(buf).toString('base64').replace(/=+$/, '').replace(/\+/g, '-').replace(/\//g, '_');
}

// Nombre de la sala en LiveKit para una sala de QuickStream.
function lkRoom(roomId) {
  return 'qs-' + roomId;
}

function sign({ roomId, identity, name, publish, subscribe = true, metadata, ttl }) {
  const now = Math.floor(Date.now() / 1000);
  const payload = {
    iss: LIVEKIT_API_KEY,
    sub: identity,
    name: String(name || '').slice(0, 40),
    nbf: now - 10,
    exp: now + (ttl || TOKEN_TTL_S),
    video: {
      room: lkRoom(roomId),
      roomJoin: true,
      canSubscribe: subscribe,
      canPublish: !!publish,
      canPublishData: !!publish,
    },
  };
  if (metadata) payload.metadata = JSON.stringify(metadata);
  const head = b64url(JSON.stringify({ alg: 'HS256', typ: 'JWT' }));
  const body = b64url(JSON.stringify(payload));
  const sig = b64url(crypto.createHmac('sha256', LIVEKIT_API_SECRET).update(head + '.' + body).digest());
  return head + '.' + body + '.' + sig;
}

function grant(roomId, identity, name, publish, role, extra = {}, ttl) {
  return { url: LIVEKIT_URL, token: sign({ roomId, identity, name, publish, metadata: { role, ...extra }, ttl }), identity };
}

// El anfitrión: emite y mira. Se le llama desde su propio WebSocket, que el
// servidor ya ha reconocido como anfitrión de la sala.
function hostGrant(roomId, name) {
  return grant(roomId, 'host', name || 'Anfitrión', true, 'host');
}

// Invitaciones de un solo uso, que se guardan en la sala. [by]: quién invita ('host' o la
// identidad de un invitado). [user]: a quién se llama (su código de amigo), si se sabe.
function createInvite(room, by = 'host', user = '') {
  if (!room.lkInvites) room.lkInvites = new Map();
  const now = Date.now();
  for (const [code, inv] of room.lkInvites) {
    if (inv.expires < now) room.lkInvites.delete(code);
  }
  if (room.lkInvites.size >= MAX_INVITES_PER_ROOM) return null;
  const code = crypto.randomBytes(9).toString('base64url');
  room.lkInvites.set(code, { expires: now + INVITE_TTL_MS, by, user });
  return code;
}

// Los que hay de verdad en la sala de LiveKit, o null si no se pudo preguntar.
async function listIdentities(roomId) {
  const data = await roomApi('ListParticipants', roomId, {});
  return data && Array.isArray(data.participants) ? new Set(data.participants.map((p) => p.identity)) : null;
}

// Con la sala llena, deja sitio a gente nueva olvidando a quien ya se ha ido. A los
// que acaban de canjear su código se les respeta: quizá aún se están conectando.
async function pruneGuests(room, roomId) {
  if (!room || !room.lkGuests || room.lkGuests.size < MAX_GUESTS) return;
  const present = await listIdentities(roomId);
  if (!present || !room.lkGuests) return;
  for (const [identity, joinedAt] of room.lkGuests) {
    if (!present.has(identity) && Date.now() - joinedAt > 60000) room.lkGuests.delete(identity);
  }
}

// Un invitado canjea su código: sale con permiso para emitir en la sala. También se
// lleva un permiso para invitar él a sus propios amigos (inviteToken).
// Devuelve { full }, { expelled } o { needApology } si no puede entrar todavía.
// [apology]: null (no se disculpa) o { before, pending }: las expulsiones que aún dejan icono,
// ya disculpadas y por disculpar, cada una { direct, proxy }.
// [net]: la red desde la que entra y [hostNet], la de quien creó la sala (ver networkOf).
function redeemInvite(room, roomId, code, name, apology = null, net = '', hostNet = '') {
  const inv = room && room.lkInvites && room.lkInvites.get(String(code || ''));
  if (!inv || inv.expires < Date.now()) return null;
  if (!room.lkGuests) room.lkGuests = new Map(); // identidad -> cuándo entró
  if (room.lkGuests.size >= MAX_GUESTS) return { full: true };
  if (inv.user && room.lkExpelled && room.lkExpelled.has(inv.user)) return { expelled: true };
  if (inv.user && owesApology.has(inv.user)) {
    const owed = owesApology.get(inv.user);
    if (!apology) return { needApology: true, owed };
    // Por las que debe manda lo que recuerda el servidor, no lo que diga el móvil.
    apology = { before: apology.before, pending: owed };
    owesApology.delete(inv.user);
  }
  room.lkInvites.delete(String(code));
  const identity = 'guest-' + crypto.randomBytes(5).toString('hex');
  room.lkGuests.set(identity, Date.now());
  if (!room.lkInviteTokens) room.lkInviteTokens = new Map(); // permiso -> identidad
  const inviteToken = crypto.randomBytes(18).toString('base64url');
  room.lkInviteTokens.set(inviteToken, identity);
  // Por dónde ha entrado: [host, quien le invitó…]. Va también en su permiso, para que
  // las pantallas sepan a quién puede expulsar cada uno.
  if (!room.lkTree) room.lkTree = new Map();
  const parent = room.lkTree.get(inv.by);
  const path = parent ? [...parent.path, inv.by] : ['host'];
  const plain = name || 'Invitado';
  const shown = (apology ? marks(apology) + ' ' : '') + plain;
  // Quiénes entraron desde su misma red: puede que estén en la misma habitación, y con
  // dos móviles juntos el sonido se acopla. Su app le pregunta si es así.
  const near = !net ? [] : [
    ...(hostNet === net ? ['host'] : []),
    ...[...room.lkTree].filter(([, m]) => m.net === net).map(([id]) => id),
  ];
  room.lkTree.set(identity, { path, user: inv.user, name: plain, inviteToken, chatToken: '', net });
  return { ...grant(roomId, identity, shown, true, 'guest', { path }, GUEST_TOKEN_TTL_S), inviteToken, near };
}

// La red de una IP, para saber si dos personas comparten wifi: en IPv4 la dirección entera
// (el router la comparte); en IPv6 cada móvil tiene la suya y lo común son los 4 primeros grupos.
function networkOf(ip) {
  const s = String(ip || '').replace(/^::ffff:(?=\d+\.)/i, '').split('%')[0].toLowerCase();
  if (!s.includes(':')) return s;
  const [head, tail] = s.split('::');
  const h = head ? head.split(':') : [];
  const t = tail ? tail.split(':') : [];
  const all = tail === undefined ? h : [...h, ...Array(Math.max(0, 8 - h.length - t.length)).fill('0'), ...t];
  return all.slice(0, 4).map((g) => g.replace(/^0+(?=.)/, '')).join(':');
}

// ---- Expulsiones ----
// Quien ha sido expulsado y aún no ha pedido disculpas (códigos de amigo). En memoria:
// el móvil también lo recuerda, así que un reinicio del servidor no lo borra del todo.
// Cuántas de cada: { direct: le expulsaron a él, proxy: cayó por proximidad }.
const owesApology = new Map();
const MAX_OWES = 20000;

// El icono junto al nombre: 🙏 (directas) o 🔗 (por proximidad); con las dos, cuántas de cada.
function marks({ before, pending }) {
  const direct = before.direct + pending.direct;
  const proxy = before.proxy + pending.proxy;
  if (direct && proxy) return `🙏${direct} 🔗${proxy}`;
  return proxy ? '🔗' : '🙏';
}

/**
 * A quién alcanza expulsar a [target], o null si [by] no puede. Quien crea la sala
 * ('host') puede con todos; un invitado, solo con quienes han entrado por él. Cae
 * también quien le invitó (salvo que sea quien expulsa) y todos los que han entrado
 * por cualquiera de los expulsados.
 */
function expulsionOf(room, by, target) {
  const t = room && room.lkTree && room.lkTree.get(target);
  if (!t || !t.path.includes(by)) return null;
  const inviter = t.path[t.path.length - 1];
  const root = inviter === by || inviter === 'host' ? target : inviter;
  return [...room.lkTree].filter(([id, m]) => id === root || m.path.includes(root)).map(([identity, m]) => ({ identity, ...m }));
}

/**
 * Expulsa a [target] y a quienes caen con él. Devuelve los que estaban en la llamada
 * (con su código de amigo, si se sabe), o null si [by] no puede expulsarle.
 */
async function expel(room, roomId, by, target) {
  const out = expulsionOf(room, by, target);
  if (!out) return null;
  // Primero se les quitan todos los permisos: nadie puede invitar ni volver a entrar.
  if (!room.lkExpelled) room.lkExpelled = new Set();
  if (!room.lkWhy) room.lkWhy = new Map(); // permiso retirado -> si fue directa (lo pregunta la web)
  const ids = new Set(out.map((m) => m.identity));
  for (const m of out) {
    room.lkTree.delete(m.identity);
    room.lkInviteTokens.delete(m.inviteToken);
    if (room.lkWhy.size < 500) room.lkWhy.set(m.inviteToken, m.identity === target);
    if (room.lkGuests) room.lkGuests.delete(m.identity);
    if (room.lkChatTokens) room.lkChatTokens.delete(m.chatToken);
    if (m.user) room.lkExpelled.add(m.user);
  }
  if (room.lkInvites) for (const [code, inv] of room.lkInvites) if (ids.has(inv.by)) room.lkInvites.delete(code);
  // A quien ya se había ido por su cuenta no se le apunta la expulsión.
  const present = await listIdentities(roomId);
  const removed = out.filter((m) => !present || present.has(m.identity));
  for (const m of removed) {
    if (!m.user) continue;
    if (owesApology.size >= MAX_OWES) owesApology.delete(owesApology.keys().next().value);
    const owed = owesApology.get(m.user) || { direct: 0, proxy: 0 };
    owed[m.identity === target ? 'direct' : 'proxy']++;
    owesApology.set(m.user, owed);
  }
  return { removed, all: out };
}

// Los saca de LiveKit y lo repite mientras su permiso podría valer, por si vuelven a entrar.
function kickOut(roomId, identities) {
  for (const s of [0, 5, 30, 120, 300, 600]) {
    setTimeout(() => { for (const id of identities) removeParticipant(roomId, id); }, s * 1000).unref();
  }
}

function mayInvite(room, token) {
  return !!(room && room.lkInviteTokens && room.lkInviteTokens.has(String(token || '')));
}

// Llama a la API de LiveKit con un permiso de administrador de esa sala. Devuelve la
// respuesta, o null si falla ({} si la sala o la persona ya no existen).
function roomApi(method, roomId, params) {
  const room = lkRoom(roomId);
  return api(method, { room, roomAdmin: true }, { room, ...params });
}

// [video]: lo que permite hacer este permiso, que solo vale para esta llamada.
async function api(method, video, params) {
  const now = Math.floor(Date.now() / 1000);
  const head = b64url(JSON.stringify({ alg: 'HS256', typ: 'JWT' }));
  const body = b64url(JSON.stringify({
    iss: LIVEKIT_API_KEY, nbf: now - 10, exp: now + 60,
    video,
  }));
  const sig = b64url(crypto.createHmac('sha256', LIVEKIT_API_SECRET).update(head + '.' + body).digest());
  const http = LIVEKIT_URL.replace(/^wss:/, 'https:').replace(/^ws:/, 'http:').replace(/\/$/, '');
  try {
    const res = await fetch(http + '/twirp/livekit.RoomService/' + method, {
      method: 'POST',
      headers: { Authorization: 'Bearer ' + head + '.' + body + '.' + sig, 'Content-Type': 'application/json' },
      signal: AbortSignal.timeout(15000),
      body: JSON.stringify(params),
    });
    if (res.status === 404) return {};
    return res.ok ? await res.json() : null;
  } catch (e) {
    console.warn('[livekit]', method, 'ha fallado:', e.message);
    return null;
  }
}

// Todas las salas abiertas en LiveKit, o null si no contesta (ver usage.js).
async function listRooms() {
  const data = await api('ListRooms', { roomList: true }, {});
  return data && (Array.isArray(data.rooms) ? data.rooms : []);
}

// Guarda [data] en una sala sin gente, que se crea si no existe y dura [keepS] segundos.
async function saveRoomData(room, data, create, keepS) {
  const done = create
    ? await api('CreateRoom', { roomCreate: true }, { name: room, empty_timeout: keepS, metadata: data })
    : await api('UpdateRoomMetadata', { room, roomAdmin: true }, { room, metadata: data });
  return !!(done && (done.name || done.sid));
}

// Saca a alguien de la sala de LiveKit (p. ej. a los espectadores al pasar a llamada privada).
async function removeParticipant(roomId, identity) {
  return !!(await roomApi('RemoveParticipant', roomId, { identity }));
}

// Espectador de la web: solo mira.
function viewerGrant(roomId) {
  const identity = 'viewer-' + crypto.randomBytes(5).toString('hex');
  return grant(roomId, identity, 'Espectador', false, 'viewer');
}

// Directo sin invitados repartido por LiveKit (ver relay.js). Va en una sala aparte de la de
// los invitados, para que ninguna de las dos vea a la gente de la otra.
const relayRoom = (roomId) => roomId + '~directo';
function relayHostGrant(roomId) {
  return { url: LIVEKIT_URL, token: sign({ roomId: relayRoom(roomId), identity: 'host', name: '', publish: true, subscribe: false }) };
}
function relayViewerGrant(roomId) {
  const identity = 'viewer-' + crypto.randomBytes(5).toString('hex');
  return { url: LIVEKIT_URL, token: sign({ roomId: relayRoom(roomId), identity, name: '', publish: false, ttl: GUEST_TOKEN_TTL_S }) };
}

module.exports = {
  relayHostGrant, relayViewerGrant, listRooms, saveRoomData,
  configured, diagnose, hostGrant, createInvite, redeemInvite, mayInvite, pruneGuests, expel, kickOut, viewerGrant, removeParticipant, lkRoom, networkOf,
  MAX_GUESTS, LIVEKIT_URL,
};
