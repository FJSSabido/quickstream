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

function sign({ roomId, identity, name, publish, metadata }) {
  const now = Math.floor(Date.now() / 1000);
  const payload = {
    iss: LIVEKIT_API_KEY,
    sub: identity,
    name: String(name || '').slice(0, 40),
    nbf: now - 10,
    exp: now + TOKEN_TTL_S,
    video: {
      room: lkRoom(roomId),
      roomJoin: true,
      canSubscribe: true,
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

function grant(roomId, identity, name, publish, role) {
  return { url: LIVEKIT_URL, token: sign({ roomId, identity, name, publish, metadata: { role } }), identity };
}

// El anfitrión: emite y mira. Se le llama desde su propio WebSocket, que el
// servidor ya ha reconocido como anfitrión de la sala.
function hostGrant(roomId, name) {
  return grant(roomId, 'host', name || 'Anfitrión', true, 'host');
}

// Invitaciones de un solo uso que crea el anfitrión y se guardan en la sala.
function createInvite(room) {
  if (!room.lkInvites) room.lkInvites = new Map();
  const now = Date.now();
  for (const [code, inv] of room.lkInvites) {
    if (inv.expires < now) room.lkInvites.delete(code);
  }
  if (room.lkInvites.size >= MAX_INVITES_PER_ROOM) return null;
  const code = crypto.randomBytes(9).toString('base64url');
  room.lkInvites.set(code, { expires: now + INVITE_TTL_MS });
  return code;
}

// Un invitado canjea su código: sale con permiso para emitir en la sala.
function redeemInvite(room, roomId, code, name) {
  const inv = room && room.lkInvites && room.lkInvites.get(String(code || ''));
  if (!inv || inv.expires < Date.now()) return null;
  if (!room.lkGuests) room.lkGuests = new Set();
  if (room.lkGuests.size >= MAX_GUESTS) return { full: true };
  room.lkInvites.delete(String(code));
  const identity = 'guest-' + crypto.randomBytes(5).toString('hex');
  room.lkGuests.add(identity);
  return grant(roomId, identity, name || 'Invitado', true, 'guest');
}

// Saca a alguien de la sala de LiveKit (p. ej. a los espectadores al pasar a llamada
// privada): con un permiso de administrador de esa sala, por la API de LiveKit.
async function removeParticipant(roomId, identity) {
  const now = Math.floor(Date.now() / 1000);
  const head = b64url(JSON.stringify({ alg: 'HS256', typ: 'JWT' }));
  const body = b64url(JSON.stringify({
    iss: LIVEKIT_API_KEY, nbf: now - 10, exp: now + 60,
    video: { room: lkRoom(roomId), roomAdmin: true },
  }));
  const sig = b64url(crypto.createHmac('sha256', LIVEKIT_API_SECRET).update(head + '.' + body).digest());
  const http = LIVEKIT_URL.replace(/^wss:/, 'https:').replace(/^ws:/, 'http:').replace(/\/$/, '');
  try {
    const res = await fetch(http + '/twirp/livekit.RoomService/RemoveParticipant', {
      method: 'POST',
      headers: { Authorization: 'Bearer ' + head + '.' + body + '.' + sig, 'Content-Type': 'application/json' },
      body: JSON.stringify({ room: lkRoom(roomId), identity }),
    });
    return res.ok || res.status === 404; // 404: ya no estaba
  } catch (e) {
    console.warn('[livekit] no se pudo sacar a', identity, e.message);
    return false;
  }
}

// Espectador de la web: solo mira.
function viewerGrant(roomId) {
  const identity = 'viewer-' + crypto.randomBytes(5).toString('hex');
  return grant(roomId, identity, 'Espectador', false, 'viewer');
}

module.exports = {
  configured, diagnose, hostGrant, createInvite, redeemInvite, viewerGrant, removeParticipant, lkRoom,
  MAX_GUESTS, LIVEKIT_URL,
};
