// Servidor de señalización WebRTC para QuickStream.
//
// Qué hace:
//  - Sirve una página web "visor" (public/watch.html) en /watch/:room
//  - Ofrece un WebSocket en /ws que hace de intermediario ("señalización")
//    entre el móvil que emite (host) y cada navegador que mira (viewer).
//  - El vídeo/audio NUNCA pasa por este servidor: solo viaja por aquí el
//    "apretón de manos" inicial de WebRTC (SDP + ICE candidates). El stream
//    real va directo entre el móvil y quien lo ve (peer-to-peer).
//
// Un móvil (host) = una sala (room). Varias personas pueden ver la misma
// sala a la vez (cada una es un "viewer" con su propia conexión WebRTC).

const http = require('http');
const fs = require('fs');
const path = require('path');
const crypto = require('crypto');
const codes = require('./codes');
const { WebSocketServer } = require('ws');
const { createLinkPreviews, firstLink, imageType } = require('./link-preview');
const livekit = require('./livekit');
const relay = require('./relay');
const usage = require('./usage');
const push = require('./push');
let pushSelfTest = 'pendiente';
push.selfTest().then((r) => { pushSelfTest = r; console.log('[push]', r); });

const PORT = process.env.PORT || 8080;
const PUBLIC_DIR = path.join(__dirname, 'public');

// --- Credenciales TURN (Cloudflare Realtime) --------------------------------
// Sin esto, el móvil y quien mira solo tienen servidores STUN (ver watch.html y
// WebRtcClient.kt), que solo sirven para conexión DIRECTA (peer-to-peer) — en
// redes con NAT restrictivo (datos móviles, wifis corporativas...) esa conexión
// directa puede no llegar a establecerse nunca, y entonces no se ve ni se oye
// nada aunque todo lo demás funcione bien. Un servidor TURN sirve de "repetidor"
// para esos casos. Las credenciales son de corta duración y se generan aquí, en
// el servidor — el secreto (CF_TURN_API_TOKEN) NUNCA se manda al móvil ni al
// navegador, solo el resultado ya generado.
const CF_TURN_KEY_ID = process.env.CF_TURN_KEY_ID || '';
const CF_TURN_API_TOKEN = process.env.CF_TURN_API_TOKEN || '';
// 12 h: cubre emisiones largas (el repetidor renueva su permiso con estas mismas
// credenciales mientras dura la conexión) sin que unas credenciales filtradas
// sirvan para usar el TURN de la cuenta un día entero.
const CF_TURN_TTL_SECONDS = 12 * 3600;

async function fetchTurnIceServers() {
  if (!CF_TURN_KEY_ID || !CF_TURN_API_TOKEN) return []; // no configurado: seguimos solo con STUN
  try {
    const resp = await fetch(
      `https://rtc.live.cloudflare.com/v1/turn/keys/${CF_TURN_KEY_ID}/credentials/generate-ice-servers`,
      {
        method: 'POST',
        headers: {
          'Authorization': `Bearer ${CF_TURN_API_TOKEN}`,
          'Content-Type': 'application/json',
        },
        body: JSON.stringify({ ttl: CF_TURN_TTL_SECONDS }),
      }
    );
    if (!resp.ok) {
      console.error(`Cloudflare TURN: respuesta ${resp.status} al pedir credenciales`);
      return [];
    }
    const data = await resp.json();
    return Array.isArray(data.iceServers) ? data.iceServers : [];
  } catch (err) {
    console.error('Cloudflare TURN: fallo al pedir credenciales', err);
    return []; // ante cualquier fallo, mejor seguir solo con STUN que romper la conexión
  }
}

// --- Spreaker (publicar episodios del podcast) -------------------------------
// La app publica los episodios en Spreaker, que los manda solo a Spotify. Para
// conectar la cuenta, Spreaker exige que la clave secreta de la app no esté en el
// móvil: por eso el intercambio de claves se hace aquí. El audio NO pasa por este
// servidor: la app lo sube directamente a Spreaker.
//
//   /spreaker/login?state=X   -> manda a la pantalla de Spreaker para dar permiso
//   /spreaker/callback        -> Spreaker vuelve aquí; se pide el token y se le pasa
//                                a la app con quickstream://spreaker#...
//   POST /spreaker/refresh    -> renueva un token caducado
//
// En Spreaker, la "Redirect URI" de la app tiene que ser exactamente
// https://<este servidor>/spreaker/callback
const SPREAKER_CLIENT_ID = process.env.SPREAKER_CLIENT_ID || '';
const SPREAKER_CLIENT_SECRET = process.env.SPREAKER_CLIENT_SECRET || '';
const SPREAKER_APP_RETURN = 'quickstream://spreaker';
const STATE_RE = /^[A-Za-z0-9_-]{16,128}$/;
const CHALLENGE_RE = /^[A-Za-z0-9_-]{43}$/;
const CODE_TTL_MS = 10 * 60 * 1000;

// Antes, los tokens de Spreaker viajaban en el enlace quickstream://spreaker#...
// y cualquier otra app que registrara ese mismo esquema podía quedárselos.
// Ahora la app manda al empezar un "challenge" (SHA-256 de un secreto que no
// sale del móvil); a la vuelta solo recibe un código de un solo uso, y los
// tokens se los da este servidor a quien presente el secreto original.
const spreakerPending = new Map(); // state -> { challenge, exp }
const spreakerCodes = new Map();   // code  -> { tokens, challenge, exp }
// Tope de conexiones a medias: sin él, pedir /spreaker/login en bucle llenaba
// la memoria del servidor.
const MAX_SPREAKER_PENDING = 2000;

function b64url(buf) {
  return buf.toString('base64').replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
}

setInterval(() => {
  const now = Date.now();
  for (const [k, v] of spreakerPending) if (now > v.exp) spreakerPending.delete(k);
  for (const [k, v] of spreakerCodes) if (now > v.exp) spreakerCodes.delete(k);
}, 60000).unref();

async function spreakerToken(params) {
  // Como en los ejemplos de Spreaker (curl -F): campos de formulario multipart.
  const form = new FormData();
  const fields = { client_id: SPREAKER_CLIENT_ID, client_secret: SPREAKER_CLIENT_SECRET, ...params };
  for (const [k, v] of Object.entries(fields)) form.append(k, v);
  const resp = await fetch('https://api.spreaker.com/oauth2/token', { method: 'POST', body: form });
  const text = await resp.text();
  let data = null;
  try { data = JSON.parse(text); } catch (_) { /* respuesta no JSON */ }
  if (!resp.ok || !data || !data.access_token) {
    console.error(`Spreaker: respuesta ${resp.status} al pedir el token`);
    return null;
  }
  return {
    access_token: String(data.access_token),
    refresh_token: data.refresh_token ? String(data.refresh_token) : '',
    expires_in: Number(data.expires_in) || 0,
  };
}

// Página de vuelta a la app: intenta abrirla sola y, por si el navegador no lo
// deja, ofrece un botón. Los datos van tras la "#", que no se manda a ningún sitio.
function sendBackToApp(req, res, fragment, ok) {
  const target = `${SPREAKER_APP_RETURN}#${fragment}`;
  const msg = ok ? 'Cuenta conectada. Vuelve a QuickStream.' : 'No se pudo conectar con Spreaker.';
  const html = `<!doctype html><html lang="es"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1"><meta name="referrer" content="no-referrer">
<title>QuickStream</title><style>
body{margin:0;min-height:100vh;display:flex;flex-direction:column;align-items:center;justify-content:center;
background:#1A0B2E;color:#F3EDFF;font-family:system-ui,sans-serif;text-align:center;padding:24px;box-sizing:border-box}
h1{font-family:Georgia,serif;font-style:italic;font-size:26px;margin:0 0 12px}
p{color:#B9A6D9;margin:0 0 28px}
a{display:inline-block;background:#8B5CF6;color:#fff;text-decoration:none;padding:14px 32px;border-radius:28px;font-weight:600}
</style></head><body><h1>QuickStream</h1><p>${msg}</p>
<a id="back" href="${escapeAttr(target)}">Volver a QuickStream</a>
<script>location.replace(document.getElementById('back').href)</script></body></html>`;
  res.writeHead(200, {
    ...htmlHeaders(req, html),
    'Content-Type': 'text/html; charset=utf-8',
    'Cache-Control': 'no-store',
  });
  res.end(html);
}

function handleSpreaker(req, res, url) {
  const configured = SPREAKER_CLIENT_ID && SPREAKER_CLIENT_SECRET;

  if (url.pathname === '/spreaker/login') {
    const state = url.searchParams.get('state') || '';
    if (!STATE_RE.test(state)) { res.writeHead(400); res.end('Bad request'); return; }
    if (rateLimited('spreaker', req)) { res.writeHead(429); res.end('Demasiados intentos. Espera un minuto.'); return; }
    if (!configured) {
      sendBackToApp(req, res, new URLSearchParams({ error: 'not_configured', state }).toString(), false);
      return;
    }
    // Sin challenge (versiones de la app anteriores a la 1.19) los tokens
    // tendrían que viajar en el enlace quickstream://, que otra app puede
    // interceptar: ya no se permite.
    const challenge = url.searchParams.get('challenge') || '';
    if (!CHALLENGE_RE.test(challenge)) {
      sendBackToApp(req, res, new URLSearchParams({ error: 'update_app', state }).toString(), false);
      return;
    }
    if (spreakerPending.size >= MAX_SPREAKER_PENDING) {
      sendBackToApp(req, res, new URLSearchParams({ error: 'busy', state }).toString(), false);
      return;
    }
    spreakerPending.set(state, { challenge, exp: Date.now() + CODE_TTL_MS });
    const auth = new URL('https://www.spreaker.com/oauth2/authorize');
    auth.searchParams.set('client_id', SPREAKER_CLIENT_ID);
    auth.searchParams.set('response_type', 'code');
    auth.searchParams.set('scope', 'basic');
    auth.searchParams.set('state', state);
    auth.searchParams.set('redirect_uri', `${publicOrigin(req)}/spreaker/callback`);
    res.writeHead(302, { Location: auth.toString(), 'Cache-Control': 'no-store' });
    res.end();
    return;
  }

  if (url.pathname === '/spreaker/callback') {
    const state = url.searchParams.get('state') || '';
    const code = url.searchParams.get('code') || '';
    if (!STATE_RE.test(state)) { res.writeHead(400); res.end('Bad request'); return; }
    if (!code || !configured) {
      const error = String(url.searchParams.get('error') || (configured ? 'denied' : 'not_configured')).slice(0, 64);
      sendBackToApp(req, res, new URLSearchParams({ error, state }).toString(), false);
      return;
    }
    // Sin la petición de /spreaker/login (caducó, o el servidor se reinició o se
    // durmió entre medias) no hay a quién dar los tokens de forma segura: se pide
    // volver a empezar. Antes se mandaban en el enlace quickstream://.
    const pending = spreakerPending.get(state);
    spreakerPending.delete(state);
    if (!pending || Date.now() > pending.exp) {
      sendBackToApp(req, res, new URLSearchParams({ error: 'expired', state }).toString(), false);
      return;
    }
    spreakerToken({
      grant_type: 'authorization_code',
      code,
      redirect_uri: `${publicOrigin(req)}/spreaker/callback`,
    }).then((t) => {
      if (!t) {
        sendBackToApp(req, res, new URLSearchParams({ error: 'token', state }).toString(), false);
        return;
      }
      const oneTime = b64url(crypto.randomBytes(24));
      spreakerCodes.set(oneTime, { tokens: t, challenge: pending.challenge, exp: Date.now() + CODE_TTL_MS });
      sendBackToApp(req, res, new URLSearchParams({ code: oneTime, state }).toString(), true);
    });
    return;
  }

  if (url.pathname === '/spreaker/exchange' && req.method === 'POST') {
    const fail = () => {
      res.writeHead(400, { 'Content-Type': 'application/json', 'Cache-Control': 'no-store' });
      res.end(JSON.stringify({ error: 'exchange_failed' }));
    };
    if (rateLimited('spreaker', req)) { fail(); return; }
    readJsonBody(req, 4096, (body) => {
      const code = String(body.code || '');
      const verifier = String(body.verifier || '');
      const entry = spreakerCodes.get(code);
      if (!entry) { fail(); return; }
      spreakerCodes.delete(code); // un solo intento, salga bien o mal
      const expected = b64url(crypto.createHash('sha256').update(verifier).digest());
      if (Date.now() > entry.exp || !sameKey(expected, entry.challenge)) { fail(); return; }
      res.writeHead(200, { 'Content-Type': 'application/json', 'Cache-Control': 'no-store' });
      res.end(JSON.stringify(entry.tokens));
    });
    return;
  }

  if (url.pathname === '/spreaker/refresh' && req.method === 'POST') {
    // Con límite: si no, cualquiera podía hacer que el servidor llamara a
    // Spreaker en bucle con nuestras credenciales de app.
    if (rateLimited('spreaker', req)) {
      res.writeHead(429, { 'Content-Type': 'application/json', 'Cache-Control': 'no-store' });
      res.end(JSON.stringify({ error: 'rate_limited' }));
      return;
    }
    readJsonBody(req, 8192, async (body) => {
      const refreshToken = String(body.refresh_token || '');
      const t = configured && refreshToken
        ? await spreakerToken({ grant_type: 'refresh_token', refresh_token: refreshToken })
        : null;
      res.writeHead(t ? 200 : 401, { 'Content-Type': 'application/json', 'Cache-Control': 'no-store' });
      res.end(JSON.stringify(t || { error: 'refresh_failed' }));
    });
    return;
  }

  res.writeHead(404);
  res.end('No encontrado');
}

// --- Salas con dueño -----------------------------------------------------------
// Antes, cualquiera que conociera el nombre de una sala podía emitir en ella si
// estaba libre (por ejemplo con un enlace viejo), suplantar al anfitrión o
// "ocuparla" para que el dueño no pudiera emitir. Ahora la app genera un
// secreto aleatorio (32 bytes) y el nombre de la sala SALE de ese secreto: son
// los 12 primeros caracteres de su SHA-256. Para emitir hay que mandar el
// secreto (cabecera X-QuickStream-Owner, no va en la URL); el servidor solo
// comprueba que encaja con el nombre. No hace falta guardar nada: sigue
// funcionando aunque Render reinicie el servidor.
//
// Las salas antiguas (6 caracteres, o un nombre escrito a mano) no tienen
// secreto. Se siguen aceptando para que las versiones viejas de la app no dejen
// de funcionar de golpe; con ALLOW_LEGACY_ROOMS=0 se rechazan.
const ROOM_ALPHABET = 'abcdefghijkmnpqrstuvwxyz23456789';
const OWNED_ROOM_RE = /^[a-km-np-z2-9]{12}$/;
const OWNER_SECRET_RE = /^[0-9a-f]{64}$/;
const MAX_ROOM_LEN = 64;
const ALLOW_LEGACY_ROOMS = process.env.ALLOW_LEGACY_ROOMS !== '0';

// Misma cuenta que RoomIds.roomFromSecret en la app (RoomIds.kt).
function roomFromOwnerSecret(secret) {
  const h = crypto.createHash('sha256').update(secret, 'utf8').digest();
  let id = '';
  for (let i = 0; i < 12; i++) id += ROOM_ALPHABET[h[i] & 31];
  return id;
}

function isOwner(roomId, secret) {
  return OWNER_SECRET_RE.test(secret) && roomFromOwnerSecret(secret) === roomId;
}

// --- Límite de intentos por IP -----------------------------------------------
// Sin límite, un programa podía probar millones de nombres de sala (el servidor
// dice si hay alguien emitiendo) o de contraseñas. Ventana de un minuto.
const RATE_WINDOW_MS = 60000;
const RATE_MAX = {
  ws: 60,     // conexiones nuevas al WebSocket (espectadores + anfitrión)
  badkey: 10, // contraseñas incorrectas
  turn: 20,   // peticiones de credenciales TURN
  spreaker: 20, // conectar, canjear el código o renovar la cuenta de Spreaker
  chatfile: 40, // fotos y audios subidos al chat (las fotos se pueden mandar de 10 en 10)
  people: 60, // códigos de amigo de quienes están en tu llamada
  profile: 60, // estadísticas de un perfil
  friendfile: 60, // fotos y audios entre amigos
  preview: 20,  // enlaces del chat de los que se pide previsualización
};
const rateHits = new Map(); // "tipo|ip" -> { count, reset }

// En Render la IP real del cliente es la ÚLTIMA de x-forwarded-for (la añade su
// proxy); las anteriores las puede inventar el propio cliente.
function clientIp(req) {
  const xff = String(req.headers['x-forwarded-for'] || '')
    .split(',').map((x) => x.trim()).filter(Boolean);
  return xff.length ? xff[xff.length - 1] : (req.socket.remoteAddress || '');
}

function rateEntry(kind, req) {
  const k = `${kind}|${clientIp(req)}`;
  const now = Date.now();
  let e = rateHits.get(k);
  if (!e || now >= e.reset) {
    e = { count: 0, reset: now + RATE_WINDOW_MS };
    rateHits.set(k, e);
  }
  return e;
}

// Cuenta un intento y dice si ya se ha pasado del límite.
function rateLimited(kind, req) {
  const e = rateEntry(kind, req);
  e.count++;
  return e.count > RATE_MAX[kind];
}

// Solo mira, sin contar.
function overLimit(kind, req) {
  return rateEntry(kind, req).count >= RATE_MAX[kind];
}

setInterval(() => {
  const now = Date.now();
  for (const [k, e] of rateHits) if (now >= e.reset) rateHits.delete(k);
}, RATE_WINDOW_MS).unref();

// ¿Puede esta petición recibir credenciales TURN? Solo quien va a emitir en su
// propia sala (demuestra el secreto) o quien mira una sala con emisión activa
// (y acierta la contraseña, si la tiene). Antes cualquiera podía pedirlas y
// usar el repetidor TURN de la cuenta de Cloudflare a nuestra costa.
function mayUseTurn(roomId, owner, key) {
  if (!roomId || roomId.length > MAX_ROOM_LEN) return false;
  if (OWNED_ROOM_RE.test(roomId) && isOwner(roomId, owner)) return true;
  const room = rooms.get(roomId);
  if (!room || !(room.hostWs || room.hostGraceTimer)) return false;
  if (room.hostKey && !sameKey(room.hostKey, key)) return false;
  return true;
}

function readJsonBody(req, limit, cb) {
  let body = '';
  let tooBig = false;
  req.on('data', (c) => {
    body += c;
    if (body.length > limit) { tooBig = true; req.destroy(); }
  });
  req.on('end', () => {
    if (tooBig) return;
    let data = {};
    try { data = JSON.parse(body) || {}; } catch (_) { /* vacío */ }
    cb(typeof data === 'object' ? data : {});
  });
}

// Compara contraseñas sin delatar, por el tiempo que tarda, cuántos caracteres
// coinciden. Una sala sin contraseña ('' o null) solo coincide con ''.
function sameKey(a, b) {
  const ha = crypto.createHash('sha256').update(String(a || '')).digest();
  const hb = crypto.createHash('sha256').update(String(b || '')).digest();
  return crypto.timingSafeEqual(ha, hb);
}

// Mensajes que el anfitrión puede mandar a UN espectador. Antes se reenviaba
// cualquier cosa, y un mensaje 'error' con HTML acababa pintado en la página
// del espectador.
const HOST_TO_VIEWER_TYPES = new Set(['offer', 'candidate', 'state']);
// Y los que un espectador puede mandar al anfitrión.
const VIEWER_TO_HOST_TYPES = new Set(['answer', 'candidate']);

const MAX_VIEWERS_PER_ROOM = 100; // el móvil manda una copia a cada uno: más no aguanta
const MAX_ROOMS = 10000;
// Un espectador que abre un enlace antes de que empiece la emisión crea la sala
// para esperar. Antes no había más tope que MAX_ROOMS, y bastaba con abrir miles
// de nombres inventados para que el servidor dijera «lleno» a todo el mundo.
// Ahora cada IP puede tener pocas salas "en espera" y una parte del total queda
// siempre reservada para quien emite.
const MAX_WAITING_ROOMS_PER_IP = 5;
const HOST_RESERVED_ROOMS = 1000;
const waitingRoomsByIp = new Map(); // ip -> salas creadas por espectadores que siguen sin anfitrión

function releaseWaitingRoom(room) {
  if (!room || !room.creatorIp) return;
  const n = (waitingRoomsByIp.get(room.creatorIp) || 1) - 1;
  if (n > 0) waitingRoomsByIp.set(room.creatorIp, n);
  else waitingRoomsByIp.delete(room.creatorIp);
  room.creatorIp = null;
}

// Nombres que un espectador no puede usar en el chat, para no hacerse pasar por
// quien emite. Se comparan sin tildes, mayúsculas ni signos.
const RESERVED_CHAT_NAMES = new Set(['anfitrion', 'anfitriona', 'host', 'quickstream', 'admin', 'administrador']);

function viewerChatName(raw) {
  const name = String(raw || '').slice(0, 40).trim();
  const plain = name.normalize('NFD').replace(/[̀-ͯ]/g, '').toLowerCase().replace(/[^a-z]/g, '');
  if (!name || RESERVED_CHAT_NAMES.has(plain)) return 'Invitado';
  return name;
}
const CHAT_BURST = 5;             // mensajes de chat...
const CHAT_WINDOW_MS = 5000;      // ...cada 5 s por conexión

function chatAllowed(ws) {
  const now = Date.now();
  ws.chatTimes = (ws.chatTimes || []).filter((t) => now - t < CHAT_WINDOW_MS);
  if (ws.chatTimes.length >= CHAT_BURST) return false;
  ws.chatTimes.push(now);
  return true;
}

// Reacciones: cada cambio se reenvía a toda la sala, así que también con límite.
const REACT_BURST = 10;

function reactAllowed(ws) {
  const now = Date.now();
  ws.reactTimes = (ws.reactTimes || []).filter((t) => now - t < CHAT_WINDOW_MS);
  if (ws.reactTimes.length >= REACT_BURST) return false;
  ws.reactTimes.push(now);
  return true;
}

// Emojis con los que se puede reaccionar. La misma lista está en watch.html
// (REACTIONS) y en la app (CHAT_REACTIONS en BroadcastEngine.kt).
const REACTIONS = new Set([
  '👍', '❤️', '😂', '😮', '😢', '🙏',
  '👏', '🔥', '🎉', '😍', '🤣', '😎',
  '🤔', '😅', '😡', '👎', '💯', '👋',
]);
const CHAT_HISTORY = 200;  // mensajes por sala a los que se puede responder o reaccionar
const QUOTE_CHARS = 140;   // texto que se guarda de cada uno, para las citas

// --- Fotos y audios del chat ------------------------------------------------------
// La app o la página preparan la foto o el audio, lo suben por HTTP (POST /chat-image
// o /chat-audio, con la clave que se le dio a esa conexión al entrar) y mandan un
// mensaje de chat con el identificador que reciben. Estos archivos solo están en
// memoria y se borran al terminar la emisión, igual que el chat.
const CHAT_FILES = {
  '/chat-image': { max: 2 * 1024 * 1024, typeOf: imageType },
  '/chat-audio': { max: 8 * 1024 * 1024, typeOf: audioType }, // 5 minutos, aunque sea sin comprimir
};
const MAX_ROOM_FILES = 40 * 1024 * 1024;   // al pasarse se borran los más antiguos de la sala...
const MAX_TOTAL_FILES = 120 * 1024 * 1024; // ...o de todas
const UNSENT_FILE_MS = 2 * 60 * 1000;      // subido, pero sin mandar el mensaje
const chatFiles = new Map();    // id -> { path, room, by, type, data, sent }, de más antiguo a más nuevo
const uploadTokens = new Map(); // clave -> ws

function newUploadToken(ws) {
  ws.uploadToken = crypto.randomBytes(16).toString('hex');
  uploadTokens.set(ws.uploadToken, ws);
  ws.once('close', () => uploadTokens.delete(ws.uploadToken));
  return ws.uploadToken;
}

const chatIdentity = (ws) => (ws.role === 'host' ? 'host' : ws.viewerId);

/** Tipo del audio según sus primeros bytes, o '' si no es de los que se oyen en todas partes. */
function audioType(b) {
  if (b.length < 16) return '';
  if (b.toString('latin1', 4, 8) === 'ftyp') return 'audio/mp4';
  if (b.toString('latin1', 0, 4) === 'RIFF' && b.toString('latin1', 8, 12) === 'WAVE') return 'audio/wav';
  return '';
}

function storeChatFile(path, room, by, type, data) {
  const id = crypto.randomBytes(16).toString('hex');
  chatFiles.set(id, { path, room, by, type, data, sent: false });
  let total = 0;
  let inRoom = 0;
  for (const file of chatFiles.values()) {
    total += file.data.length;
    if (file.room === room) inRoom += file.data.length;
  }
  for (const [oldId, old] of chatFiles) {
    if (total <= MAX_TOTAL_FILES && inRoom <= MAX_ROOM_FILES) break;
    if (total <= MAX_TOTAL_FILES && old.room !== room) continue;
    chatFiles.delete(oldId);
    total -= old.data.length;
    if (old.room === room) inRoom -= old.data.length;
  }
  setTimeout(() => {
    const file = chatFiles.get(id);
    if (file && !file.sent) chatFiles.delete(id);
  }, UNSENT_FILE_MS).unref();
  return id;
}

/** Olvida los mensajes, las fotos y los audios de una sala. */
function clearChat(room) {
  room.chat.clear();
  for (const [id, file] of chatFiles) if (file.room === room) chatFiles.delete(id);
}

function handleChatUpload(req, res, path) {
  const { max, typeOf } = CHAT_FILES[path];
  const reply = (status, body) => {
    res.writeHead(status, { ...SECURITY_HEADERS, 'Content-Type': 'application/json', 'Cache-Control': 'no-store' });
    res.end(JSON.stringify(body));
  };
  const refuse = (status, error) => {
    res.setHeader('Connection', 'close'); // no se lee el resto
    reply(status, { error });
  };
  const ws = uploadTokens.get(String(req.headers['x-quickstream-upload'] || ''));
  const room = ws && rooms.get(ws.roomId);
  if (!room || !room.hostWs) { refuse(403, 'not_live'); return; }
  if (rateLimited('chatfile', req)) { refuse(429, 'rate_limited'); return; }
  if (Number(req.headers['content-length']) > max) { refuse(413, 'too_big'); return; }
  const chunks = [];
  let size = 0;
  req.on('data', (c) => {
    size += c.length;
    if (size > max) { chunks.length = 0; req.destroy(); return; }
    chunks.push(c);
  });
  req.on('error', () => { /* se cortó la subida */ });
  req.on('end', () => {
    const data = Buffer.concat(chunks);
    const type = typeOf(data); // por su contenido, no por lo que diga quien la manda
    if (!type) { reply(415, { error: 'bad_type' }); return; }
    // Mientras subía puede haber terminado la emisión o haberse ido.
    if (!room.hostWs || ws.readyState !== ws.OPEN) { reply(403, { error: 'not_live' }); return; }
    reply(200, { id: storeChatFile(path, room, chatIdentity(ws), type, data) });
  });
}

/** Un archivo subido, si lo subió esa misma persona y no lo ha usado ya. Devuelve su dirección o ''. */
function takeChatFile(path, room, ws, raw) {
  const id = raw && typeof raw === 'object' ? String(raw.id || '') : '';
  const file = chatFiles.get(id);
  if (!file || file.sent || file.path !== path || file.room !== room || file.by !== chatIdentity(ws)) return '';
  file.sent = true;
  return `${path}/${id}`;
}

/** Texto y foto o audio de un mensaje que llega, ya comprobados, o null si no hay nada que mandar. */
function chatContent(room, ws, msg) {
  const text = String(msg.text || '').slice(0, 500).trim();
  const audioUrl = msg.audio ? takeChatFile('/chat-audio', room, ws, msg.audio) : '';
  if (audioUrl) { // los audios van sin texto
    return { text: '', audio: { url: audioUrl, duration: Math.min(Math.max(Math.round(Number(msg.audio.duration)) || 1, 1), 600) } };
  }
  const imageUrl = msg.image ? takeChatFile('/chat-image', room, ws, msg.image) : '';
  // Los que llevan un archivo ya tienen su límite al subirlo: así caben varias fotos seguidas.
  if (!imageUrl) return text && chatAllowed(ws) ? { text } : null;
  const side = (n) => Math.min(Math.max(Math.round(Number(n)) || 1, 1), 10000);
  return { text, image: { url: imageUrl, width: side(msg.image.width), height: side(msg.image.height) } };
}

/** Lo que se enseña de un mensaje al citarlo. */
function quoteOf(text, { hasImage, audio }) {
  if (audio) return `🎤 Audio (${Math.floor(audio.duration / 60)}:${String(audio.duration % 60).padStart(2, '0')})`;
  return hasImage ? `📷 ${quoteText(text) || 'Foto'}` : quoteText(text);
}

function quoteText(text) {
  const chars = Array.from(text);
  return chars.length > QUOTE_CHARS ? chars.slice(0, QUOTE_CHARS).join('') + '…' : text;
}

/** Cambia el texto de un mensaje, solo si lo pide quien lo escribió, y avisa a toda la sala. */
function handleEdit(room, ws, msg, req) {
  const target = typeof msg.id === 'string' ? room.chat.get(msg.id) : null;
  const text = String(msg.text || '').slice(0, 500).trim();
  if (!room.hostWs || !target || target.isAudio || (!text && !target.hasImage)) return; // una foto puede quedarse sin texto
  // Los mensajes del anfitrión no llevan viewerId.
  const isAuthor = ws.role === 'host' ? !target.viewerId : target.viewerId === ws.viewerId;
  if (!isAuthor || !chatAllowed(ws)) return;
  target.text = quoteOf(text, target); // las citas que ya se hicieron se quedan como estaban
  const out = { type: 'chat-edited', id: msg.id, text };
  send(room.hostWs, out);
  for (const viewer of room.viewers.values()) send(viewer, out);
  updatePreview(room, msg.id, text, req);
}

const linkPreviews = createLinkPreviews();

/**
 * Busca la previsualización del primer enlace de un mensaje y la manda a toda la
 * sala cuando llega: el mensaje ya se ha enviado, no espera a la web enlazada. Al
 * editar, si el enlace cambia o desaparece, primero se retira la que hubiera.
 */
async function updatePreview(room, id, text, req) {
  const target = room.chat.get(id);
  const link = firstLink(text);
  if (!target || target.link === link) return;
  target.link = link;
  const announce = (preview) => {
    target.hasPreview = !!preview;
    const out = { type: 'chat-preview', id, preview };
    send(room.hostWs, out);
    for (const viewer of room.viewers.values()) send(viewer, out);
  };
  if (target.hasPreview) announce(null);
  if (!link || rateLimited('preview', req)) return;
  const preview = await linkPreviews.get(link);
  // Mientras tanto puede haberse editado, o haber terminado la emisión.
  if (preview && target.link === link && room.chat.get(id) === target) announce(preview);
}

/**
 * Completa un mensaje de chat ya saneado: le pone identificador, le añade la
 * cita si responde a otro y lo recuerda para citas y reacciones futuras. La cita
 * la monta el servidor con lo que se dijo de verdad: quien responde solo manda el
 * identificador, así nadie puede inventarse una frase de otra persona.
 */
function registerChat(room, msg, out) {
  // La app pinta su mensaje sin esperar respuesta, así que elige ella el id.
  const ownId = !out.viewerId && /^[0-9a-f]{16}$/.test(msg.id) && !room.chat.has(msg.id);
  out.id = ownId ? msg.id : crypto.randomBytes(8).toString('hex');
  const quoted = typeof msg.replyTo === 'string' ? room.chat.get(msg.replyTo) : null;
  if (quoted) out.reply = { id: msg.replyTo, viewerId: quoted.viewerId, name: quoted.name, text: quoted.text };
  room.chat.set(out.id, {
    viewerId: out.viewerId,
    name: out.name,
    text: quoteOf(out.text, { hasImage: !!out.image, audio: out.audio }),
    hasImage: !!out.image,
    isAudio: !!out.audio,
    link: '',             // enlace con previsualización (ver updatePreview)
    reactions: new Map(), // quién ('host' o viewerId) -> emoji
  });
  if (room.chat.size > CHAT_HISTORY) room.chat.delete(room.chat.keys().next().value);
  return out;
}

/** Pone, cambia o quita (emoji vacío) la reacción de una persona y avisa a toda la sala. */
function handleReaction(room, ws, msg) {
  const target = typeof msg.id === 'string' ? room.chat.get(msg.id) : null;
  const emoji = String(msg.emoji || '');
  if (!room.hostWs || !target || (emoji && !REACTIONS.has(emoji)) || !reactAllowed(ws)) return;
  const by = ws.role === 'host' ? 'host' : ws.viewerId;
  if ((target.reactions.get(by) || '') === emoji) return;
  if (emoji) target.reactions.set(by, emoji);
  else target.reactions.delete(by);
  const counts = new Map();
  for (const e of target.reactions.values()) counts.set(e, (counts.get(e) || 0) + 1);
  const out = {
    type: 'reactions',
    id: msg.id,
    by,
    emoji,
    reactions: [...counts].map(([e, count]) => ({ emoji: e, count })),
  };
  send(room.hostWs, out);
  for (const viewer of room.viewers.values()) send(viewer, out);
}

// Cabeceras de seguridad: que las páginas no se puedan meter dentro de otra web
// (clickjacking), que el navegador no adivine tipos de archivo y que el enlace
// de la sala no se filtre como "Referer" a otras webs.
const SECURITY_HEADERS = {
  'X-Content-Type-Options': 'nosniff',
  'X-Frame-Options': 'DENY',
  'Referrer-Policy': 'no-referrer',
  'Content-Security-Policy': "default-src 'none'; frame-ancestors 'none'; base-uri 'none'",
};

// Política de contenido para una página HTML: solo puede ejecutar SUS PROPIOS
// scripts (los <script> de la página, identificados por su huella SHA-256) y
// solo puede conectarse con este servidor. Si algún día se colara HTML ajeno
// en la página, el navegador se negaría a ejecutarlo o a mandar datos fuera.
function contentSecurityPolicy(req, html) {
  const hashes = [];
  const re = /<script>([\s\S]*?)<\/script>/g;
  let m;
  while ((m = re.exec(html))) {
    hashes.push(`'sha256-${crypto.createHash('sha256').update(m[1].replace(/\r\n?/g, '\n'), 'utf8').digest('base64')}'`);
  }
  const host = (req.headers['x-forwarded-host'] || req.headers.host || '').split(',')[0].trim();
  const okHost = /^[A-Za-z0-9.-]+(:\d+)?$/.test(host);
  const wsSelf = okHost ? ` wss://${host}` : '';
  // Directo con invitados: la librería de LiveKit (servida desde aquí) y su servidor.
  const lkScript = okHost ? ` ${isHttps(req) ? 'https' : 'http'}://${host}${LIVEKIT_CLIENT_PATH}` : '';
  let lkConnect = '';
  try {
    const u = new URL(livekit.LIVEKIT_URL);
    if (/^wss?:$/.test(u.protocol)) lkConnect = ` ${u.protocol}//${u.host} ${u.protocol.replace('ws', 'http')}//${u.host}`;
  } catch { /* sin LiveKit */ }
  return [
    "default-src 'none'",
    `script-src ${hashes.length ? hashes.join(' ') : "'none'"}${lkScript}`,
    "style-src 'unsafe-inline'",
    "img-src 'self' data:",
    "media-src 'self' blob:",
    `connect-src 'self'${wsSelf}${lkConnect}`,
    "frame-ancestors 'none'",
    "base-uri 'none'",
    "form-action 'self'",
  ].join('; ');
}

function htmlHeaders(req, html) {
  return { ...SECURITY_HEADERS, 'Content-Security-Policy': contentSecurityPolicy(req, html) };
}

function isHttps(req) {
  const proto = (req.headers['x-forwarded-proto'] || '').split(',')[0].trim();
  return proto === 'https' || !!req.socket.encrypted;
}

const MIME = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'application/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.ico': 'image/x-icon',
  '.png': 'image/png',
};

function serveFile(req, res, filePath, statusCode = 200) {
  fs.readFile(filePath, (err, data) => {
    if (err) {
      res.writeHead(404, { 'Content-Type': 'text/plain; charset=utf-8' });
      res.end('No encontrado');
      return;
    }
    const ext = path.extname(filePath);
    const headers = ext === '.html' ? htmlHeaders(req, data.toString('utf8')) : SECURITY_HEADERS;
    res.writeHead(statusCode, { ...headers, 'Content-Type': MIME[ext] || 'application/octet-stream' });
    res.end(data);
  });
}

// Dirección pública del servidor tal como la ve quien abre el enlace. En Render
// la conexión llega ya descifrada desde su proxy, así que el "https" original
// viene en x-forwarded-proto.
function publicOrigin(req) {
  const proto = (req.headers['x-forwarded-proto'] || '').split(',')[0].trim() ||
    (req.socket.encrypted ? 'https' : 'http');
  const host = (req.headers['x-forwarded-host'] || req.headers.host || '').split(',')[0].trim();
  return `${proto}://${host}`;
}

const escapeAttr = (s) => s.replace(/&/g, '&amp;').replace(/"/g, '&quot;').replace(/</g, '&lt;');

const LEGAL_PAGES = new Set(['/privacidad', '/condiciones', '/borrar-datos']);
// Correo que sale en esas páginas: la variable CONTACT_EMAIL (no está en el código, que es público).
const CONTACT_EMAIL = (process.env.CONTACT_EMAIL || '').trim();
const CONTACT = CONTACT_EMAIL
  ? `<a href="mailto:${escapeAttr(CONTACT_EMAIL)}">${escapeAttr(CONTACT_EMAIL)}</a>`
  : 'el correo de contacto que aparece en la ficha de QuickStream en Google Play';

// watch.html con la vista previa para compartir (og:image necesita una dirección
// completa: WhatsApp y compañía no entienden "/icono.png" a secas).
function serveWatchPage(req, res, url, file = 'watch.html') {
  fs.readFile(path.join(PUBLIC_DIR, file), 'utf8', (err, html) => {
    if (err) {
      res.writeHead(404, { 'Content-Type': 'text/plain; charset=utf-8' });
      res.end('No encontrado');
      return;
    }
    const origin = publicOrigin(req);
    const page = html
      .replace(/__CONTACTO__/g, () => CONTACT)
      .replace(/__ORIGIN__/g, escapeAttr(origin))
      .replace(/__URL__/g, escapeAttr(origin + url.pathname));
    res.writeHead(200, { ...htmlHeaders(req, page), 'Content-Type': MIME['.html'], 'Cache-Control': 'no-store' });
    res.end(page);
  });
}

const LIVEKIT_CLIENT_PATH = '/vendor/livekit-client.umd.js';
let livekitClientJs = null;
function serveLivekitClient(req, res) {
  if (!livekitClientJs) {
    try {
      livekitClientJs = fs.readFileSync(path.join(__dirname, 'node_modules', 'livekit-client', 'dist', 'livekit-client.umd.js'));
    } catch {
      res.writeHead(404, SECURITY_HEADERS); res.end('No encontrado'); return;
    }
  }
  res.writeHead(200, {
    'X-Content-Type-Options': 'nosniff',
    'Content-Type': 'application/javascript; charset=utf-8',
    'Content-Length': livekitClientJs.length,
    'Cache-Control': 'public, max-age=86400',
  });
  res.end(livekitClientJs);
}

function handleLivekit(req, res, pathname) {
  const reply = (status, data) => {
    res.writeHead(status, { 'Content-Type': 'application/json', 'Cache-Control': 'no-store' });
    res.end(JSON.stringify(data));
  };
  if (pathname === '/livekit/status') {
    reply(200, { configured: livekit.configured(), livekit: livekit.diagnose(), usage: usage.status(), push: push.configured(), pushCheck: pushSelfTest });
    return;
  }
  if (req.method !== 'POST') { reply(405, { error: 'POST' }); return; }
  if (!livekit.configured()) { reply(503, { error: 'Los directos con invitados no están activados en el servidor.' }); return; }
  if (rateLimited(pathname === '/livekit/people' ? 'people' : 'turn', req)) { reply(429, { error: 'Demasiados intentos. Espera un poco.' }); return; }
  readJsonBody(req, 4096, async (body) => {
    const roomId = String(body.room || '').trim();
    // Los códigos de amigo de quienes están en la llamada, para añadirles desde su imagen.
    // Solo se dan a quien está dentro (lo demuestra con su secreto) y nunca a quien solo mira.
    if (pathname === '/livekit/people') {
      const me = userIdFromSecret(String(body.from || ''));
      const people = me && callPeople(roomId);
      if (!people || !Object.values(people).includes(me)) { reply(403, { error: 'No estás en esa llamada.' }); return; }
      reply(200, { people: Object.fromEntries(Object.entries(people).filter(([, user]) => user !== me)) });
      return;
    }
    // Quien está invitado pide un enlace para que entre otra persona.
    if (pathname === '/livekit/guest-invite') {
      const r = guestRoom(roomId, body.token);
      if (!r || roomId.startsWith('pod-')) { reply(403, { error: 'Ya no estás en la llamada.' }); return; }
      const code = livekit.createInvite(r, r.lkInviteTokens.get(String(body.token)));
      if (!code) { reply(429, { error: 'Demasiadas invitaciones sin usar. Espera un poco.' }); return; }
      reply(200, { code });
      return;
    }
    // La web pregunta si la expulsión fue a él o por proximidad (la app lo sabe por su conexión).
    if (pathname === '/livekit/guest-why') {
      const r = rooms.get(roomId) || podcasts.get(roomId);
      const direct = r && r.lkWhy && r.lkWhy.get(String(body.token || ''));
      reply(200, { proxy: direct === false });
      return;
    }
    // Un invitado expulsa a alguien que ha entrado por él.
    if (pathname === '/livekit/guest-expel') {
      const r = guestRoom(roomId, body.token);
      if (!r) { reply(403, { error: 'Ya no estás en la llamada.' }); return; }
      const by = r.lkInviteTokens.get(String(body.token));
      const n = await expelFrom(r, roomId, by, String(body.identity || ''));
      if (!n) { reply(403, { error: 'Solo puedes expulsar a quien ha entrado por ti.' }); return; }
      reply(200, { removed: n });
      return;
    }
    if (pathname === '/livekit/guest-token') {
      await livekit.pruneGuests(roomId.startsWith('pod-') ? podcasts.get(roomId) : rooms.get(roomId), roomId);
    }
    // Invitado a un podcast de un amigo: solo audio, sin espectadores.
    if (pathname === '/livekit/guest-token' && roomId.startsWith('pod-')) {
      const p = podcasts.get(roomId);
      if (!p) { reply(404, { error: 'Ese podcast ya ha terminado.' }); return; }
      const g = livekit.redeemInvite(p, roomId, body.code, String(body.name || '').trim(), apologyOf(body),
        livekit.networkOf(clientIp(req)), p.ownerWs ? p.ownerWs.net : '');
      if (cannotEnter(g, reply)) return;
      if (!g) { reply(403, { error: 'La invitación no vale o ha caducado. Pide otra.' }); return; }
      if (g.full) { reply(409, { error: 'Ya no caben más invitados en este podcast.' }); return; }
      reply(200, g);
      return;
    }
    const room = roomId.length <= MAX_ROOM_LEN ? rooms.get(roomId) : null;
    const live = room && (room.hostWs || room.hostGraceTimer);
    if (pathname === '/livekit/guest-token') {
      if (!live) { reply(404, { error: 'Esa emisión ya no está en directo.' }); return; }
      const g = livekit.redeemInvite(room, roomId, body.code, String(body.name || '').trim(), apologyOf(body),
        livekit.networkOf(clientIp(req)), room.hostWs ? room.hostWs.net : '');
      if (cannotEnter(g, reply)) return;
      if (!g) { reply(403, { error: 'La invitación no vale o ha caducado. Pide otra.' }); return; }
      if (g.full) { reply(409, { error: 'Ya no caben más invitados en este directo.' }); return; }
      if (!room.lkActive) startGrid(room);
      // Para que el invitado lea y escriba en el chat del directo (sin contraseña ni vídeo).
      if (!room.lkChatTokens) room.lkChatTokens = new Set();
      const chatToken = crypto.randomBytes(12).toString('base64url');
      if (room.lkChatTokens.size < 50) room.lkChatTokens.add(chatToken);
      const member = room.lkTree.get(g.identity);
      if (member) member.chatToken = chatToken;
      reply(200, { ...g, chatToken, private: !!room.lkPrivate });
      return;
    }
    if (pathname === '/livekit/viewer-token') {
      if (!live || !room.lkActive) { reply(404, { error: 'No hay directo con invitados.' }); return; }
      if (room.lkPrivate) { reply(403, { error: 'Ahora es una llamada privada.' }); return; }
      if (room.hostKey && !sameKey(room.hostKey, String(body.key || ''))) { reply(403, { error: 'Contraseña incorrecta.' }); return; }
      const vg = livekit.viewerGrant(roomId);
      if (!room.lkViewerIds) room.lkViewerIds = new Set();
      if (room.lkViewerIds.size < 2000) room.lkViewerIds.add(vg.identity);
      reply(200, vg);
      return;
    }
    reply(404, { error: 'No encontrado' });
  });
}

// Identidad en la llamada -> código de amigo, o null si no hay llamada. Quien entró por un
// enlace desde el navegador no tiene código y no sale.
function callPeople(roomId) {
  const pod = roomId.startsWith('pod-');
  const r = pod ? podcasts.get(roomId) : rooms.get(roomId);
  if (!r) return null;
  const host = pod ? roomId.slice(4) : r.lkHostUser;
  const out = host ? { host } : {};
  if (r.lkTree) for (const [identity, m] of r.lkTree) if (m.user) out[identity] = m.user;
  return out;
}

// Cómo se disculpa quien entra (ver livekit.redeemInvite), o null si no lo hace.
function apologyOf(body) {
  if (body.apology !== true) return null;
  const count = (v) => Math.min(99, Math.max(0, Math.trunc(Number(v)) || 0));
  const pair = (o) => ({ direct: count(o && o.direct), proxy: count(o && o.proxy) });
  return { before: pair(body.before), pending: pair(body.pending) };
}

// Expulsado de esta misma llamada, o de otra anterior y sin haberse disculpado aún.
function cannotEnter(g, reply) {
  if (g && g.expelled) { reply(403, { error: 'Te han expulsado de esta llamada. Podrás unirte a otras.' }); return true; }
  if (g && g.needApology) {
    reply(403, { needApology: true, direct: g.owed.direct, proxy: g.owed.proxy, error: 'Te expulsaron de una llamada anterior. Actualiza QuickStream para disculparte y volver a entrar.' });
    return true;
  }
  return false;
}

/**
 * Expulsa a alguien y a los que caen con él (ver livekit.expel), les avisa para que quede
 * en su perfil y los saca de la llamada. Devuelve cuántos había, o 0 si no puede.
 */
async function expelFrom(room, roomId, by, target) {
  const result = await livekit.expel(room, roomId, by, target);
  if (!result) return 0;
  const who = result.all.find((m) => m.identity === target);
  const at = Date.now();
  for (const m of result.removed) {
    if (!m.user) continue;
    const msg = { type: 'expelled', identity: m.identity, direct: m.identity === target ? '1' : '', who: who ? who.name : '', at };
    if (users.get(m.user)) { send(users.get(m.user), msg); continue; }
    queueFriendMessage(m.user, msg);
    pushToUser(m.user, msg);
  }
  livekit.kickOut(roomId, result.all.map((m) => m.identity));
  // Tampoco siguen en el chat del directo.
  const chatTokens = new Set(result.all.map((m) => m.chatToken).filter(Boolean));
  if (room.viewers) for (const v of room.viewers.values()) if (chatTokens.has(v.chatToken)) v.close();
  return result.all.length;
}

// La sala (directo o podcast) en la que está el invitado que tiene ese permiso, o null.
function guestRoom(roomId, token) {
  const r = roomId.startsWith('pod-') ? podcasts.get(roomId) : rooms.get(roomId);
  return livekit.mayInvite(r, token) ? r : null;
}

// La sala pasa a "con invitados": los espectadores se cambian a LiveKit para ver
// la cuadrícula con todos.
function startGrid(room) {
  room.lkActive = true;
  for (const viewer of room.viewers.values()) send(viewer, { type: 'grid', on: true });
}

function stopGrid(room) {
  if (!room.lkActive && !room.lkInvites) return;
  room.lkActive = false;
  room.lkInvites = null;
  room.lkGuests = null;
  room.lkInviteTokens = null;
  room.lkTree = null;
  room.lkHostUser = '';
  room.lkExpelled = null;
  room.lkWhy = null;
  room.lkCallers = null;
  room.lkViewerIds = null;
  room.lkChatTokens = null;
  const wasPrivate = !!room.lkPrivate;
  room.lkPrivate = false;
  for (const viewer of room.viewers.values()) {
    send(viewer, { type: 'grid', on: false });
    if (wasPrivate) send(viewer, { type: 'private', on: false });
  }
  checkRelay(room);
}

// ---- Muchos espectadores: por LiveKit (ver relay.js) ----
// room.relay = { bridge, ready, stopping, stopTimer }. Cada espectador sabe por dónde le
// llega la imagen: viewer.relayed. El móvil tiene una conexión con cada uno de los que no,
// y una con LiveKit. Nadie suelta una conexión hasta que le llega la imagen por la otra.

/** Decide si la emisión debe ir por LiveKit, según cuánta gente hay. */
function checkRelay(room) {
  const r = room.relay;
  const n = realViewerCount(room);
  if (r) {
    if (r.stopping) return;
    if (n >= relay.RELAY_ABOVE) { clearTimeout(r.stopTimer); r.stopTimer = null; }
    else if (!r.stopTimer) r.stopTimer = setTimeout(() => stopRelay(room, 'quedan pocos espectadores'), relay.RELAY_BACK_MS);
    return;
  }
  if (!relay.RELAY_ABOVE || n <= relay.RELAY_ABOVE || !livekit.configured()) return;
  if (!room.hostWs || !room.hostWs.canRelay || room.lkActive || Date.now() < (room.relayRetryAt || 0)) return;
  if (!usage.relayAllowed()) return; // lo que queda del mes es para las llamadas
  room.relay = { bridge: null, ready: false, stopping: false, stopTimer: null };
  room.relay.offerTimer = setTimeout(() => stopRelay(room, 'el móvil no contesta', true), 20000);
  console.log('[relay] empieza con', n, 'espectadores');
  send(room.hostWs, { type: 'relay', on: true });
}

/** El móvil ofrece su imagen para LiveKit. Si ya había otra (la app se ha reiniciado), la sustituye. */
function relayOffer(room, sdp) {
  const r = room.relay;
  if (!r || r.stopping) return;
  clearTimeout(r.offerTimer);
  if (r.bridge) r.bridge.close();
  const toHost = (msg) => { if (room.relay === r && r.bridge === bridge && room.hostWs) send(room.hostWs, { ...msg, viewerId: relay.RELAY_ID }); };
  const bridge = relay.publish(livekit.relayHostGrant(room.id), sdp, {
    onAnswer: (answer) => toHost({ type: 'answer', sdp: answer }),
    onCandidate: (candidate) => toHost({ type: 'candidate', candidate }),
    onReady: () => {
      if (room.relay !== r || r.bridge !== bridge || r.ready || r.stopping) return;
      r.ready = true;
      for (const v of room.viewers.values()) offerRelay(room, v);
    },
    onClose: (why) => { if (room.relay === r && r.bridge === bridge) stopRelay(room, why, true); },
  });
  r.bridge = bridge;
}

function offerRelay(room, viewer) {
  if (viewer.canRelay && !viewer.chatOnly && !viewer.noRelay) send(viewer, { type: 'relay', on: true, ...livekit.relayViewerGrant(room.id) });
}

/** La imagen de un espectador pasa a llegar por LiveKit ([on]) o directa del móvil. */
function setRelayed(room, viewer, on) {
  if (!!viewer.relayed === on) return;
  viewer.relayed = on;
  if (room.hostWs) send(room.hostWs, { type: 'viewer-media', viewerId: viewer.viewerId, on: !on });
}

/** Vuelta a la conexión directa. Si no ha [failed], LiveKit sigue un poco para que no haya corte. */
function stopRelay(room, why, failed = false) {
  const r = room.relay;
  if (!r || (r.stopping && !failed)) return;
  console.log('[relay] termina:', why);
  clearTimeout(r.stopTimer);
  clearTimeout(r.offerTimer);
  clearTimeout(r.closeTimer);
  r.stopping = true;
  if (failed) room.relayRetryAt = Date.now() + 120000;
  for (const v of room.viewers.values()) {
    if (v.canRelay) send(v, { type: 'relay', on: false });
    setRelayed(room, v, false);
  }
  const close = () => {
    if (room.relay !== r) return;
    room.relay = null;
    if (r.bridge) r.bridge.close();
    if (room.hostWs) { send(room.hostWs, { type: 'relay', on: false }); checkRelay(room); }
  };
  if (failed || !room.hostWs) close(); else r.closeTimer = setTimeout(close, 15000);
}

/** La emisión ha terminado: no hay a qué volver. */
function endRelay(room) {
  const r = room.relay;
  room.relay = null;
  room.relayRetryAt = 0;
  if (!r) return;
  for (const t of [r.stopTimer, r.offerTimer, r.closeTimer]) clearTimeout(t);
  for (const v of room.viewers.values()) v.relayed = false;
  if (r.bridge) r.bridge.close();
}

// Llamada privada: quien no está invitado deja de ver y oír (se le avisa), y a los
// espectadores que ya estaban en la cuadrícula se les saca de la sala de LiveKit.
function setPrivate(room, roomId, on) {
  room.lkPrivate = !!on;
  for (const viewer of room.viewers.values()) {
    if (viewer.chatOnly) continue;
    send(viewer, { type: 'private', on: !!on });
    if (room.lkActive) send(viewer, { type: 'grid', on: !on });
  }
  if (on && room.lkViewerIds) {
    for (const identity of room.lkViewerIds) livekit.removeParticipant(roomId, identity);
    room.lkViewerIds.clear();
  }
}

// Espectadores de verdad (sin contar a los invitados que solo usan el chat).
function realViewerCount(room) {
  let n = 0;
  for (const v of room.viewers.values()) if (!v.chatOnly) n++;
  return n;
}

const httpServer = http.createServer((req, res) => {
  let url;
  try {
    url = new URL(req.url, 'http://localhost');
  } catch {
    res.writeHead(400);
    res.end('Bad request');
    return;
  }
  let pathname = url.pathname;

  // HSTS: una vez abierto por https, el navegador ya no vuelve a usar http con
  // este servidor (evita que alguien en la misma wifi lo rebaje a http).
  if (isHttps(req)) res.setHeader('Strict-Transport-Security', 'max-age=31536000');

  if (pathname === '/health') {
    res.writeHead(200, { 'Content-Type': 'application/json' });
    res.end(JSON.stringify({ ok: true }));
    return;
  }

  // Lo consultan tanto watch.html como la app antes de conectar, para saber si
  // hay un servidor TURN disponible además de los STUN fijos que ya llevan
  // incorporados. Si no está configurado (o falla), devuelve la lista vacía en
  // vez de un error — así nunca bloquea la conexión, solo deja de tener TURN.
  if (pathname === '/turn-credentials') {
    const reply = (status, iceServers) => {
      res.writeHead(status, { 'Content-Type': 'application/json', 'Cache-Control': 'no-store' });
      res.end(JSON.stringify({ iceServers }));
    };
    // Las versiones antiguas piden por GET sin decir de qué sala son: se les
    // contesta con la lista vacía y siguen funcionando solo con STUN.
    if (req.method !== 'POST') { reply(200, []); return; }
    if (rateLimited('turn', req)) { reply(429, []); return; }
    readJsonBody(req, 4096, (body) => {
      const roomId = String(body.room || '').trim();
      const owner = String(body.owner || '');
      const key = String(body.key || '');
      if (!mayUseTurn(roomId, owner, key)) { reply(403, []); return; }
      fetchTurnIceServers().then((iceServers) => reply(200, iceServers));
    });
    return;
  }

  // Directo con invitados (ver livekit.js).
  if (pathname === LIVEKIT_CLIENT_PATH) { serveLivekitClient(req, res); return; }
  if (pathname.startsWith('/livekit/')) {
    handleLivekit(req, res, pathname);
    return;
  }

  if (req.method === 'POST' && Object.hasOwn(CHAT_FILES, pathname)) {
    handleChatUpload(req, res, pathname);
    return;
  }

  if (pathname === '/friend-file' && req.method === 'POST') { friendFiles.upload(req, res); return; }
  if (pathname.startsWith('/friend-file/')) { friendFiles.download(req, res, pathname.slice('/friend-file/'.length)); return; }

  // Fotos y audios del chat. El identificador es aleatorio: solo lo conoce quien está en la sala.
  if (pathname.startsWith('/chat-image/') || pathname.startsWith('/chat-audio/')) {
    const cut = pathname.lastIndexOf('/');
    const file = chatFiles.get(pathname.slice(cut + 1));
    if (!file || file.path !== pathname.slice(0, cut)) { res.writeHead(404, SECURITY_HEADERS); res.end('No encontrado'); return; }
    res.writeHead(200, {
      ...SECURITY_HEADERS,
      'Content-Type': file.type,
      'Content-Length': file.data.length,
      'Cache-Control': 'private, max-age=3600',
    });
    res.end(file.data);
    return;
  }

  // Fotos de las previsualizaciones de enlaces del chat (ver link-preview.js).
  if (pathname.startsWith('/preview-image/')) {
    const image = linkPreviews.getImage(pathname);
    if (!image) { res.writeHead(404, SECURITY_HEADERS); res.end('No encontrado'); return; }
    res.writeHead(200, {
      ...SECURITY_HEADERS,
      'Content-Type': image.type,
      'Content-Length': image.data.length,
      'Cache-Control': 'private, max-age=86400',
    });
    res.end(image.data);
    return;
  }

  if (pathname.startsWith('/spreaker/')) {
    handleSpreaker(req, res, url);
    return;
  }

  // /watch/ROOMID  ->  siempre sirve watch.html (el room id se lee en el navegador desde la URL)
  if (pathname.startsWith('/watch/')) {
    serveWatchPage(req, res, url);
    return;
  }

  // /join/ROOMID#CODIGO -> invitado desde el navegador (directo con invitados)
  if (pathname.startsWith('/join/')) {
    serveWatchPage(req, res, url, 'join.html');
    return;
  }

  // /perfil/CODIGO -> sus estadísticas públicas
  if (pathname.startsWith('/perfil/')) {
    const limited = rateLimited('profile', req);
    const stats = limited ? null : profiles.get(pathname.slice('/perfil/'.length));
    res.writeHead(limited ? 429 : stats ? 200 : 404, { ...SECURITY_HEADERS, 'Content-Type': 'application/json', 'Cache-Control': 'no-store' });
    res.end(JSON.stringify(stats || { error: limited ? 'rate_limited' : 'not_found' }));
    return;
  }

  // /amigo/CODIGO#Nombre -> añadir como amigo en la app (abre QuickStream)
  if (pathname.startsWith('/amigo/')) {
    serveWatchPage(req, res, url, 'amigo.html');
    return;
  }

  // Las exige Google Play: privacidad, condiciones y cómo borrar los datos.
  if (LEGAL_PAGES.has(pathname)) {
    serveWatchPage(req, res, url, pathname.slice(1) + '.html');
    return;
  }

  if (pathname === '/' || pathname === '') {
    serveFile(req, res, path.join(PUBLIC_DIR, 'index.html'));
    return;
  }

  // Servir archivos estáticos normales (evitando salir de PUBLIC_DIR)
  const safePath = path.normalize(pathname).replace(/^(\.\.[/\\])+/, '');
  const filePath = path.join(PUBLIC_DIR, safePath);
  if (!filePath.startsWith(PUBLIC_DIR)) {
    res.writeHead(400);
    res.end('Bad request');
    return;
  }
  serveFile(req, res, filePath);
});

// maxPayload: una oferta SDP ocupa unos pocos KB; sin límite, la librería
// aceptaba mensajes de hasta 100 MB.
const wss = new WebSocketServer({ server: httpServer, path: '/ws', maxPayload: 64 * 1024 });

// rooms: Map<roomId, { hostWs, hostKey: string|null, hostToken: string|null,
//                      hostGraceTimer, viewers: Map<viewerId, ws>,
//                      chat: Map<id, mensaje> (últimos mensajes, para citas y reacciones) }>
const rooms = new Map();

// --- Latido (heartbeat) -------------------------------------------------------
// Mientras se emite, por este WebSocket apenas pasa nada: el vídeo/audio va
// directo entre el móvil y cada espectador. Un WebSocket "en silencio" durante
// minutos es justo lo que los proxies intermedios (el de Render, el del operador
// móvil, el router...) cortan por inactividad — y eso era lo que hacía que la
// emisión se cayera sola cada cierto tiempo. Cada 25 s se manda un "ping" a cada
// conexión (el navegador y la app contestan solos con un "pong"); así nunca está
// en silencio, y si una conexión no contesta a tiempo se da por muerta y se
// cierra, en vez de quedarse "abierta" de mentira.
const HEARTBEAT_MS = 25000;
const heartbeat = setInterval(() => {
  for (const ws of wss.clients) {
    if (ws.isAlive === false) { ws.terminate(); continue; }
    ws.isAlive = false;
    try { ws.ping(); } catch { /* ignorar */ }
  }
}, HEARTBEAT_MS);
wss.on('close', () => clearInterval(heartbeat));

// Si el WebSocket del móvil que emite se corta (un microcorte de red, cambio de
// wifi a datos...), NO damos la emisión por terminada en el acto: el vídeo sigue
// llegando a los espectadores por su conexión directa, así que se le da este
// margen a la app para reconectarse y retomar la sala donde estaba, sin que
// nadie note nada. Solo si no vuelve en este tiempo se avisa de que terminó.
const HOST_GRACE_MS = 30000;

function send(ws, obj) {
  if (ws && ws.readyState === ws.OPEN) {
    ws.send(JSON.stringify(obj));
  }
}

// Avisa a todos los espectadores de una sala de cuántos espectadores hay
// conectados ahora mismo (se muestra en la cabecera de watch.html).
function broadcastViewerCount(room) {
  const msg = { type: 'viewer-count', count: realViewerCount(room) };
  for (const viewer of room.viewers.values()) send(viewer, msg);
  if (room.hostWs && room.hostWs.canRelay) send(room.hostWs, msg);
  checkRelay(room);
}

function getOrCreateRoom(roomId) {
  let room = rooms.get(roomId);
  if (!room) {
    room = { id: roomId, relay: null, hostWs: null, hostKey: null, hostToken: null, hostGraceTimer: null, viewers: new Map(), chat: new Map() };
    rooms.set(roomId, room);
  }
  return room;
}

function cleanupEmptyRoom(roomId) {
  const room = rooms.get(roomId);
  if (room && !room.hostWs && !room.hostGraceTimer && room.viewers.size === 0) {
    releaseWaitingRoom(room);
    clearChat(room);
    rooms.delete(roomId);
  }
}

// --- Amigos y llamadas directas ---------------------------------------------
// Cada móvil tiene un código de amigo de 12 letras que sale de un secreto suyo
// (como las salas con dueño). Mientras QuickStream está abierto, mantiene una
// conexión "user" con el servidor: así se le puede llamar desde otro móvil. Los
// amigos se guardan en cada móvil; aquí solo se sabe quién está conectado ahora.
const users = new Map(); // código de amigo -> ws
// Código de amigo -> su "dirección" de Firebase, para llamarle con la app cerrada.
// Solo en memoria: cada móvil la vuelve a mandar al conectarse, y además sus amigos
// la guardan (ver "presence") y la mandan al llamar.
const pushTokens = new Map();
const MAX_PUSH_TOKENS = 20000;

function userIdFromSecret(secret) {
  return OWNER_SECRET_RE.test(secret) ? roomFromOwnerSecret('user:' + secret) : '';
}

// ---- Estadísticas públicas de cada perfil ----
// Cada móvil manda las suyas al conectarse y al cambiar; aquí solo están en memoria. Las
// puede ver cualquiera que tenga su código de amigo (la app y la página /amigo). Solo
// números: ni nombres ni con quién fue cada expulsión.
const profiles = new Map(); // código de amigo -> estadísticas
const MAX_PROFILES = 20000;
const PROFILE_FIELDS = ['max', 'total', 'avg', 'made', 'joined', 'direct', 'proxy'];

function saveProfile(id, raw) {
  if (!raw || typeof raw !== 'object') return;
  const out = {};
  for (const k of PROFILE_FIELDS) {
    const n = Number(raw[k]);
    if (!Number.isFinite(n) || n < 0) return;
    out[k] = Math.min(k === 'avg' ? Math.round(n * 10) / 10 : Math.round(n), 1e9);
  }
  out.at = Date.now();
  profiles.delete(id); // al final: se olvidan primero los que llevan más tiempo sin conectarse
  profiles.set(id, out);
  if (profiles.size > MAX_PROFILES) profiles.delete(profiles.keys().next().value);
}

// ---- Podcast con amigos ----
// Cada usuario tiene su sala de podcast en LiveKit ("pod-<su código>"), solo audio.
// La abre desde su conexión de amigos; los amigos que acepten entran con un código
// de un solo uso, como en el directo con invitados.
const podcasts = new Map(); // 'pod-<id>' -> { ownerWs, lkInvites, lkGuests, timer }
const POD_GRACE_MS = 2 * 60 * 1000;

// ---- Mensajes entre amigos ----
const friendFiles = require('./friend-files')({
  headers: SECURITY_HEADERS,
  userOf: (req) => userIdFromSecret(String(req.headers['x-quickstream-user'] || '')),
  rateLimited: (req) => rateLimited('friendfile', req),
  kindOf: (data) => {
    const image = imageType(data);
    if (image) return { kind: 'image', type: image };
    const audio = audioType(data);
    return audio ? { kind: 'audio', type: audio } : null;
  },
});

/**
 * Lo que lleva un mensaje además del texto: foto o audio y a qué responde. En campos
 * sueltos y no en objetos, porque Firebase solo manda textos. null: el archivo ya no está.
 */
function friendExtras(msg, from, to) {
  const out = {};
  if (msg.file) {
    const file = String(msg.file);
    const kind = friendFiles.take(file, from, to);
    if (!kind || kind === 'enc') return null; // los cifrados van con su mensaje cifrado
    const between = (n, max) => Math.min(Math.max(Math.round(Number(n)) || 1, 1), max);
    out.file = file;
    out.kind = kind;
    if (kind === 'image') {
      out.w = between(msg.w, 10000);
      out.h = between(msg.h, 10000);
      out.caption = String(msg.caption || '').trim().slice(0, 1000);
    } else out.sec = between(msg.sec, 600);
  }
  if (msg.replyId) {
    out.replyId = String(msg.replyId).slice(0, 40);
    out.replyOwn = msg.replyOwn ? '1' : ''; // lo citado lo escribió quien responde
    out.replyText = quoteText(String(msg.replyText || '').slice(0, 2000));
  }
  return out;
}

const CONFIRM_MS = 5000;

/**
 * Manda algo a un móvil y dice en [done] si le ha llegado. Lo confirma la propia app
 * ('got'); las versiones anteriores a la 1.48 no saben, y se mira si responde la conexión,
 * que es menos fiable: en Render puede contestar su red aunque el móvil ya no esté. Sin
 * confirmar, lo mandado a quien acaba de quedarse sin cobertura se perdería.
 */
function sendConfirmed(ws, out, done) {
  if (!ws.unconfirmed) {
    ws.unconfirmed = new Map(); // marca -> qué hacer al saberlo
    if (!ws.acks) ws.on('pong', (data) => ws.unconfirmed.get(data.toString())?.(true));
    ws.on('close', () => { for (const finish of [...ws.unconfirmed.values()]) finish(false); });
  }
  const mark = crypto.randomBytes(8).toString('hex');
  const finish = (ok) => {
    if (!ws.unconfirmed.delete(mark)) return;
    clearTimeout(timer);
    done(ok);
  };
  const timer = setTimeout(() => finish(false), CONFIRM_MS);
  ws.unconfirmed.set(mark, finish);
  if (ws.acks) { send(ws, { ...out, ack: mark }); return; }
  send(ws, out);
  try { ws.ping(mark); } catch { finish(false); }
}

/**
 * Entrega algo a un amigo y dice cómo ha ido: 'delivered', o 'queued' si no está o no
 * confirma que le ha llegado; entonces le espera aquí y se le manda por Firebase. Si al
 * final le llega dos veces, su móvil descarta la repetida.
 */
function deliverToFriend(to, out, fcmFallback, onStatus = () => {}) {
  const target = users.get(to);
  if (target && target.readyState === target.OPEN) {
    sendConfirmed(target, out, (ok) => {
      if (ok) { onStatus('delivered'); return; }
      const now = users.get(to);
      if (now && now !== target) deliverToFriend(to, out, fcmFallback, onStatus); // ha vuelto a conectarse
      else parkForFriend(to, out, fcmFallback, onStatus);
    });
    return;
  }
  parkForFriend(to, out, fcmFallback, onStatus);
}

/** Aviso por Firebase a alguien sin conexión: a su móvil o, si no se sabe cuál es, a su canal. */
function pushToUser(to, data, fcmFallback) {
  if (!push.configured()) return;
  // Firebase no admite más de 4 KB: lo largo solo se avisa, y llega entero al conectarse.
  if (data.enc && data.enc.length > 3000) data = { type: 'friend-msg-long', from: data.from, msgId: data.msgId };
  const toChannel = () => push.sendData({ topic: push.topicFor(to) }, data, '604800s');
  const fcm = pushTokens.get(to) || (typeof fcmFallback === 'string' ? fcmFallback.slice(0, 4096) : '');
  if (!fcm) { toChannel(); return; }
  push.sendData(fcm, data, '604800s').then((r) => {
    if (r === 'ok') return;
    if (r === 'gone') pushTokens.delete(to);
    toChannel();
  });
}

function parkForFriend(to, out, fcmFallback, onStatus) {
  if (FRIEND_REQUEST_TYPES.has(out.type) || out.type === 'friend-key') {
    // De cada petición espera solo la última, y no se le avisa otra vez.
    const list = offlineMsgs.get(to) || [];
    const same = list.findIndex((m) => m.type === out.type && m.from === out.from);
    if (same >= 0) {
      if (out.at >= list[same].at) list[same] = out;
      return;
    }
  }
  queueFriendMessage(to, out);
  pushToUser(to, out, fcmFallback);
  onStatus('queued');
}

const PUBLIC_KEY_RE = /^[A-Za-z0-9+/]{100,180}={0,2}$/;
const isSealed = (s, max) => s.length <= max && /^[A-Za-z0-9+/]{36,}={0,2}$/.test(s);

const offlineMsgs = new Map(); // id -> [mensaje]
const MAX_QUEUED_PER_USER = 50;
const MAX_QUEUED_USERS = 5000;
const MSG_TTL_MS = 7 * 24 * 60 * 60 * 1000;

function queueFriendMessage(to, msg) {
  if (!offlineMsgs.has(to) && offlineMsgs.size >= MAX_QUEUED_USERS) {
    offlineMsgs.delete(offlineMsgs.keys().next().value);
  }
  const list = offlineMsgs.get(to) || [];
  list.push(msg);
  list.sort((a, b) => a.at - b.at); // uno sin confirmar puede llegar aquí después que otro más nuevo
  while (list.length > MAX_QUEUED_PER_USER) list.shift();
  offlineMsgs.set(to, list);
}

// ---- Peticiones de amistad ----
// 'friend-request': te han añadido; 'friend-accept': han aceptado la tuya;
// 'friend-seen': la petición ha llegado al móvil (quien la mandó deja de repetirla);
// 'friend-remove': te han quitado de su lista, y desaparecen de la tuya;
// 'friend-remove-seen': ha llegado al móvil (deja de repetirse).
const FRIEND_REQUEST_TYPES = new Set(['friend-request', 'friend-accept', 'friend-seen', 'friend-remove', 'friend-remove-seen']);
const friendRequestCounts = new Map(); // código de amigo -> { n, reset }
const MAX_FRIEND_REQUESTS_PER_HOUR = 60;

function tooManyFriendRequests(id) {
  const now = Date.now();
  let c = friendRequestCounts.get(id);
  if (!c || c.reset < now) {
    if (friendRequestCounts.size >= 5000) friendRequestCounts.delete(friendRequestCounts.keys().next().value);
    c = { n: 0, reset: now + 60 * 60 * 1000 };
    friendRequestCounts.set(id, c);
  }
  return ++c.n > MAX_FRIEND_REQUESTS_PER_HOUR;
}

function relayFriendRequest(from, msg) {
  const to = String(msg.to || '');
  if (!/^[a-km-np-z2-9]{12}$/.test(to) || to === from || tooManyFriendRequests(from)) return;
  const out = {
    type: msg.type, from, at: Date.now(),
    fromName: String(msg.name || '').trim().slice(0, 40) || 'Alguien',
  };
  if (msg.rid) out.rid = String(msg.rid).slice(0, 40); // cuál de las veces que se le quitó
  // De añadir y quitar solo vale lo último: lo contrario que aún esperase, fuera.
  const opposite = { 'friend-remove': ['friend-request', 'friend-accept'], 'friend-request': ['friend-remove'], 'friend-accept': ['friend-remove'] }[msg.type];
  if (opposite && offlineMsgs.has(to)) {
    offlineMsgs.set(to, offlineMsgs.get(to).filter((m) => m.from !== from || !opposite.includes(m.type)));
  }
  if (msg.type === 'friend-seen' || msg.type === 'friend-remove-seen') {
    if (users.has(to)) send(users.get(to), out); // si no está, repetirá lo suyo y se le volverá a decir
    return;
  }
  deliverToFriend(to, out);
}

// ---- Denuncias y borrado de datos ----
const reportCounts = new Map(); // código de amigo -> { n, reset }
const MAX_REPORTS_PER_HOUR = 20;

/** Una denuncia queda en el registro del servidor (Render → Logs, busca «[denuncia]»). */
function saveReport(from, msg) {
  const now = Date.now();
  let c = reportCounts.get(from);
  if (!c || c.reset < now) {
    if (reportCounts.size >= 5000) reportCounts.delete(reportCounts.keys().next().value);
    c = { n: 0, reset: now + 60 * 60 * 1000 };
    reportCounts.set(from, c);
  }
  if (++c.n > MAX_REPORTS_PER_HOUR) return false;
  const text = (v, max) => String(v || '').slice(0, max);
  console.warn('[denuncia]', JSON.stringify({
    de: from, a: text(msg.target, 12), nombre: text(msg.name, 40), motivo: text(msg.reason, 60), contenido: text(msg.content, 500),
  }));
  return true;
}

/** Olvida todo lo que hay aquí de esa persona y la quita de las listas de sus [friends]. */
function forgetUser(id, friends) {
  pushTokens.delete(id);
  profiles.delete(id);
  friendRequestCounts.delete(id);
  codes.forget(id);
  friendFiles.forget(id);
  offlineMsgs.delete(id);
  for (const [to, list] of offlineMsgs) {
    const rest = list.filter((m) => m.from !== id);
    if (rest.length) offlineMsgs.set(to, rest); else offlineMsgs.delete(to);
  }
  for (const to of new Set(friends.slice(0, 200).map(String))) {
    if (!/^[a-km-np-z2-9]{12}$/.test(to) || to === id) continue;
    deliverToFriend(to, { type: 'friend-remove', from: id, at: Date.now(), fromName: 'Alguien', rid: crypto.randomUUID() });
  }
}

function sendCallTo(to, fcmFallback, call, onStatus) {
  const target = users.get(to);
  if (target) { send(target, call); onStatus('ringing'); return; }
  const fcm = pushTokens.get(to) || fcmFallback;
  if (!(fcm && push.configured())) { onStatus('offline'); return; }
  push.sendData(fcm, call).then((result) => {
    if (result === 'gone') pushTokens.delete(to);
    onStatus(result === 'ok' ? 'ringing' : 'offline');
  });
}

function handleUserSocket(ws, req) {
  const id = userIdFromSecret(String(req.headers['x-quickstream-user'] || ''));
  if (!id) {
    send(ws, { type: 'error', message: 'Actualiza QuickStream.' });
    ws.close();
    return;
  }
  const old = users.get(id);
  if (old && old !== ws) { try { old.close(); } catch { /* ignorar */ } }
  users.set(id, ws);
  ws.role = 'user';
  ws.userId = id;
  ws.acks = /[?&]ack=1(&|$)/.test(req.url); // la app confirma lo que recibe
  send(ws, { type: 'user-ready', id, topic: push.topicFor(id) });
  // Mensajes que le llegaron mientras no estaba.
  const queued = offlineMsgs.get(id);
  if (queued) {
    offlineMsgs.delete(id);
    const fresh = Date.now() - MSG_TTL_MS;
    for (const m of queued) {
      if (m.at <= fresh) continue;
      // Quien lo escribió se entera de que por fin ha llegado.
      deliverToFriend(id, m, '', (status) => {
        const author = m.type === 'friend-msg' && status === 'delivered' && users.get(m.from);
        if (author) send(author, { type: 'friend-msg-status', msgId: m.msgId, to: id, status });
      });
    }
  }
  // Si tenía un podcast abierto y se ha reconectado, lo recupera.
  const ownPod = podcasts.get('pod-' + id);
  if (ownPod) { clearTimeout(ownPod.timer); ownPod.timer = null; ownPod.ownerWs = ws; }
  ws.on('message', (raw) => {
    let msg;
    try { msg = JSON.parse(raw.toString()); } catch { return; }
    if (msg.type === 'ping') { ws.isAlive = true; return; }
    if (msg.type === 'got') { ws.unconfirmed?.get(String(msg.ack))?.(true); return; }
    if (msg.type === 'fcm-token' && typeof msg.token === 'string' && msg.token.length < 4096) {
      if (pushTokens.size >= MAX_PUSH_TOKENS && !pushTokens.has(id)) pushTokens.delete(pushTokens.keys().next().value);
      pushTokens.set(id, msg.token);
      return;
    }
    if (msg.type === 'presence' && Array.isArray(msg.ids)) {
      const ids = msg.ids.slice(0, 200).map(String);
      const online = ids.filter((f) => users.has(f));
      const tokens = {};
      for (const f of ids) if (pushTokens.has(f)) tokens[f] = pushTokens.get(f);
      send(ws, { type: 'presence', online, tokens });
      return;
    }
    if (msg.type === 'report') { if (saveReport(id, msg)) send(ws, { type: 'report-ok' }); return; }
    if (msg.type === 'forget-me') {
      forgetUser(id, Array.isArray(msg.friends) ? msg.friends : []);
      send(ws, { type: 'forgotten' });
      return;
    }
    if (msg.type === 'profile') { saveProfile(id, msg.stats); return; }
    // Códigos de amigo construidos por cada uno (ver codes.js).
    if (msg.type === 'code-claim') {
      const r = codes.claim(id, msg.code, msg.name, msg.receipt);
      send(ws, { type: r.error ? 'code-denied' : 'code-claimed', code: msg.code, name: msg.name, receipt: r.receipt, error: r.error });
      if (r.displaced && users.get(r.displaced)) send(users.get(r.displaced), { type: 'code-lost' });
      return;
    }
    if (msg.type === 'code-find') {
      send(ws, { type: 'code-found', ...codes.find(id, msg.code, msg.name) });
      return;
    }
    if (FRIEND_REQUEST_TYPES.has(msg.type)) { relayFriendRequest(id, msg); return; }
    // Clave pública de cifrado para un amigo: se entrega tal cual y no se guarda.
    if (msg.type === 'friend-key') {
      const to = String(msg.to || '');
      const key = String(msg.key || '');
      if (!/^[a-km-np-z2-9]{12}$/.test(to) || to === id || !PUBLIC_KEY_RE.test(key)) return;
      deliverToFriend(to, { type: 'friend-key', from: id, key, have: msg.have ? '1' : '', at: Date.now() });
      return;
    }
    // Mensaje cifrado de extremo a extremo (1.61): aquí solo se ve de quién es, para quién y
    // qué archivo lleva.
    if (msg.type === 'friend-msg' && msg.enc) {
      const to = String(msg.to || '');
      const enc = String(msg.enc);
      const key = String(msg.key || '');
      const msgId = String(msg.msgId || '').slice(0, 40);
      if (!/^[a-km-np-z2-9]{12}$/.test(to) || !msgId || !isSealed(enc, 24000) || !PUBLIC_KEY_RE.test(key)) return;
      const out = { type: 'friend-msg', msgId, from: id, enc, key, at: Date.now() };
      if (msg.file) {
        out.file = String(msg.file);
        if (friendFiles.take(out.file, id, to) !== 'enc') { send(ws, { type: 'friend-msg-status', msgId, to, status: 'failed' }); return; }
      }
      deliverToFriend(to, out, msg.push, (status) => send(ws, { type: 'friend-msg-status', msgId, to, status }));
      return;
    }
    if (msg.type === 'friend-react' && msg.enc) {
      const to = String(msg.to || '');
      const enc = String(msg.enc);
      const msgId = String(msg.msgId || '').slice(0, 40);
      if (!/^[a-km-np-z2-9]{12}$/.test(to) || !msgId || !isSealed(enc, 400)) return;
      deliverToFriend(to, { type: 'friend-react', msgId, from: id, enc, at: Date.now() }, msg.push);
      return;
    }
    // De versiones anteriores a la 1.61, sin cifrar. Mensaje para un amigo. Con foto o audio, el texto es lo que ven las versiones antiguas.
    if (msg.type === 'friend-msg') {
      const to = String(msg.to || '');
      const text = String(msg.text || '').trim().slice(0, 2000);
      const msgId = String(msg.msgId || '').slice(0, 40);
      if (!/^[a-km-np-z2-9]{12}$/.test(to) || !text || !msgId) return;
      const extras = friendExtras(msg, id, to);
      if (!extras) { send(ws, { type: 'friend-msg-status', msgId, to, status: 'failed' }); return; }
      deliverToFriend(to, {
        type: 'friend-msg', msgId, from: id, text, at: Date.now(),
        fromName: String(msg.name || '').trim().slice(0, 40) || 'Alguien', ...extras,
      }, msg.push, (status) => send(ws, { type: 'friend-msg-status', msgId, to, status }));
      return;
    }
    // Reacción a un mensaje de la conversación (vacía: la quita).
    if (msg.type === 'friend-react') {
      const to = String(msg.to || '');
      const msgId = String(msg.msgId || '').slice(0, 40);
      const emoji = String(msg.emoji || '');
      if (!/^[a-km-np-z2-9]{12}$/.test(to) || !msgId || (emoji && !REACTIONS.has(emoji))) return;
      deliverToFriend(to, { type: 'friend-react', msgId, from: id, emoji, at: Date.now() }, msg.push);
      return;
    }
    // Podcast con amigos: abrir y cerrar la sala, y llamar a amigos.
    if (msg.type === 'pod-join' || msg.type === 'pod-leave') {
      const podId = 'pod-' + id;
      if (msg.type === 'pod-leave') {
        const p = podcasts.get(podId);
        if (p) { clearTimeout(p.timer); podcasts.delete(podId); }
        return;
      }
      if (!livekit.configured()) {
        send(ws, { type: 'pod-error', message: 'Los podcasts con amigos no están activados en el servidor.' });
        return;
      }
      let p = podcasts.get(podId);
      if (!p) { p = { ownerWs: ws, lkInvites: null, lkGuests: null, timer: null }; podcasts.set(podId, p); }
      clearTimeout(p.timer); p.timer = null; p.ownerWs = ws;
      send(ws, { type: 'pod-token', room: podId, ...livekit.hostGrant(podId, String(msg.name || '').trim()) });
      return;
    }
    if (msg.type === 'pod-expel') {
      const p = podcasts.get('pod-' + id);
      if (p) expelFrom(p, 'pod-' + id, 'host', String(msg.identity || ''));
      return;
    }
    if (msg.type === 'pod-call' || msg.type === 'pod-call-cancel') {
      const podId = 'pod-' + id;
      const p = podcasts.get(podId);
      const to = String(msg.to || '');
      const callId = String(msg.callId || '').slice(0, 40);
      if (msg.type === 'pod-call-cancel') {
        const cancel = { type: 'call-cancelled', callId, room: podId };
        if (users.get(to)) send(users.get(to), cancel);
        else if (pushTokens.has(to)) push.sendData(pushTokens.get(to), cancel);
        return;
      }
      if (!p) { send(ws, { type: 'pod-error', message: 'El podcast no está abierto.' }); return; }
      if (p.lkExpelled) p.lkExpelled.delete(to); // quien graba puede perdonar
      const code = livekit.createInvite(p, 'host', to);
      if (!code) { send(ws, { type: 'pod-error', message: 'Demasiadas invitaciones sin usar. Espera un poco.' }); return; }
      const call = {
        type: 'incoming-call', kind: 'podcast', callId, room: podId, code, fromId: id,
        fromName: String(msg.name || '').trim().slice(0, 40) || 'Alguien',
      };
      const fallback = typeof msg.push === 'string' ? msg.push.slice(0, 4096) : '';
      sendCallTo(to, fallback, call, (status) => send(ws, { type: 'pod-call-status', callId, to, status }));
      return;
    }
    // Un invitado llama a un amigo suyo para que entre también en la llamada. Quien
    // entra puede a su vez llamar a los suyos: todos reciben el mismo permiso.
    if (msg.type === 'guest-call') {
      const roomId = String(msg.room || '');
      const to = String(msg.to || '');
      const callId = String(msg.callId || '').slice(0, 40);
      const fail = (message) => send(ws, { type: 'guest-call-status', callId, to, status: 'error', message });
      const r = guestRoom(roomId, msg.token);
      if (!r) { fail('Ya no estás en la llamada.'); return; }
      if (!/^[a-km-np-z2-9]{12}$/.test(to) || !callId || to === id) return;
      if (r.lkExpelled && r.lkExpelled.has(to)) { fail('Le han expulsado de esta llamada: solo puede volver a llamarle quien la creó.'); return; }
      const code = livekit.createInvite(r, r.lkInviteTokens.get(String(msg.token)), to);
      if (!code) { fail('Demasiadas invitaciones sin usar. Espera un poco.'); return; }
      if (!r.lkCallers) r.lkCallers = new Map();
      if (r.lkCallers.size >= 200) r.lkCallers.delete(r.lkCallers.keys().next().value);
      r.lkCallers.set(callId, { from: id, to });
      const call = {
        type: 'incoming-call', kind: roomId.startsWith('pod-') ? 'podcast' : 'live', callId, room: roomId, code,
        priv: r.lkPrivate ? '1' : '', guest: '1', fromId: id,
        fromName: String(msg.name || '').trim().slice(0, 40) || 'Alguien',
      };
      const fallback = typeof msg.push === 'string' ? msg.push.slice(0, 4096) : '';
      sendCallTo(to, fallback, call, (status) => send(ws, { type: 'guest-call-status', callId, to, status }));
      return;
    }
    // Respuesta a una llamada entrante: se le cuenta a quien llama.
    if ((msg.type === 'call-accept' || msg.type === 'call-decline') && msg.room) {
      const roomId = String(msg.room);
      const r = roomId.startsWith('pod-') ? podcasts.get(roomId) : rooms.get(roomId);
      const callId = String(msg.callId || '');
      const caller = r && r.lkCallers && r.lkCallers.get(callId);
      if (caller && caller.to === id) { // le llamó un invitado, no quien emite
        r.lkCallers.delete(callId);
        send(users.get(caller.from), {
          type: 'guest-call-status', callId, to: id,
          status: msg.type === 'call-accept' ? 'accepted' : 'declined',
        });
        return;
      }
    }
    if ((msg.type === 'call-accept' || msg.type === 'call-decline') && String(msg.room || '').startsWith('pod-')) {
      const p = podcasts.get(String(msg.room));
      if (p && p.ownerWs) {
        send(p.ownerWs, {
          type: 'pod-call-status', callId: String(msg.callId || ''), to: id,
          status: msg.type === 'call-accept' ? 'accepted' : 'declined',
        });
      }
      return;
    }
    if ((msg.type === 'call-accept' || msg.type === 'call-decline') && msg.room) {
      const r = rooms.get(String(msg.room));
      if (r && r.hostWs) {
        send(r.hostWs, {
          type: 'lk-call-status', callId: String(msg.callId || ''), to: id,
          status: msg.type === 'call-accept' ? 'accepted' : 'declined',
        });
      }
    }
  });
  ws.on('close', () => {
    if (users.get(id) === ws) users.delete(id);
    // Si se le corta la conexión en mitad de un podcast, la sala espera un poco.
    const p = podcasts.get('pod-' + id);
    if (p && p.ownerWs === ws && !p.timer) {
      p.timer = setTimeout(() => { if (podcasts.get('pod-' + id) === p) podcasts.delete('pod-' + id); }, POD_GRACE_MS);
    }
  });
}

wss.on('connection', (ws, req) => {
  const url = new URL(req.url, 'http://localhost');
  ws.net = livekit.networkOf(clientIp(req));
  if (url.searchParams.get('role') === 'user') {
    ws.isAlive = true;
    ws.on('pong', () => { ws.isAlive = true; });
    if (rateLimited('ws', req)) { ws.close(); return; }
    handleUserSocket(ws, req);
    return;
  }
  const roomId = (url.searchParams.get('room') || '').trim();
  const role = url.searchParams.get('role') === 'host' ? 'host' : 'viewer';
  const queryKey = url.searchParams.get('key') || ''; // solo versiones antiguas
  // Solo lo manda la app al RECONECTARSE tras un corte: es el token secreto que
  // el servidor le dio en su "host-ready" anterior, y demuestra que es el mismo
  // móvil que ya estaba emitiendo en esta sala (y no otro intentando colarse).
  const resumeToken = url.searchParams.get('resume') || '';

  ws.isAlive = true;
  ws.on('pong', () => { ws.isAlive = true; });

  if (rateLimited('ws', req)) {
    send(ws, { type: 'error', message: 'Demasiados intentos. Espera un minuto.' });
    ws.close();
    return;
  }

  if (!roomId || roomId.length > MAX_ROOM_LEN) {
    send(ws, { type: 'error', message: 'Falta el identificador de sala.' });
    ws.close();
    return;
  }

  if (role === 'host') {
    // Solo el dueño de la sala puede emitir en ella (ver "Salas con dueño").
    const ownerSecret = String(req.headers['x-quickstream-owner'] || '');
    if (OWNED_ROOM_RE.test(roomId)) {
      if (!isOwner(roomId, ownerSecret)) {
        send(ws, { type: 'error', message: 'Este enlace es de otro dispositivo. Crea uno nuevo con «Nuevo».' });
        ws.close();
        return;
      }
    } else if (!ALLOW_LEGACY_ROOMS) {
      send(ws, { type: 'error', message: 'Actualiza QuickStream para seguir emitiendo.' });
      ws.close();
      return;
    }
  }

  if (!rooms.has(roomId) && rooms.size >= MAX_ROOMS) {
    send(ws, { type: 'error', message: 'El servidor está lleno. Inténtalo en un rato.' });
    ws.close();
    return;
  }

  // La contraseña ya no va en la URL (acababa en los registros de Render y de
  // cualquier proxy): con auth=msg, el primer mensaje es {type:'auth', key}.
  if (url.searchParams.get('auth') === 'msg') {
    const authTimer = setTimeout(() => {
      send(ws, { type: 'error', message: 'No se pudo conectar.' });
      ws.close();
    }, 10000);
    ws.once('message', (raw) => {
      clearTimeout(authTimer);
      let k = '';
      let chatTok = '';
      try {
        const m = JSON.parse(raw.toString());
        if (m && m.type === 'auth') { ws.canRelay = m.relay === true; k = String(m.key || ''); chatTok = String(m.chat || ''); }
      } catch { /* sin contraseña */ }
      if (ws.readyState === ws.OPEN) admit(k, chatTok);
    });
    return;
  }
  admit(queryKey);

  function admit(key, chatTok = '') {
  if (role === 'viewer' && !rooms.has(roomId)) {
    // El espectador llega antes que la emisión: crearía una sala "en espera".
    const ip = clientIp(req);
    if (rooms.size >= MAX_ROOMS - HOST_RESERVED_ROOMS ||
        (waitingRoomsByIp.get(ip) || 0) >= MAX_WAITING_ROOMS_PER_IP) {
      send(ws, { type: 'error', message: 'Demasiadas salas abiertas. Inténtalo en un rato.' });
      ws.close();
      return;
    }
    const created = getOrCreateRoom(roomId);
    created.creatorIp = ip;
    waitingRoomsByIp.set(ip, (waitingRoomsByIp.get(ip) || 0) + 1);
  } else if (role === 'host' && !rooms.has(roomId) && rooms.size >= MAX_ROOMS) {
    send(ws, { type: 'error', message: 'El servidor está lleno. Inténtalo en un rato.' });
    ws.close();
    return;
  }
  const room = getOrCreateRoom(roomId);

  if (role === 'host') {
    // Con anfitrión ya no es una sala "en espera" de nadie.
    releaseWaitingRoom(room);
    const isResume = !!resumeToken && !!room.hostToken && sameKey(resumeToken, room.hostToken);
    if (isResume) {
      // El mismo móvil vuelve tras un corte: se retoma la sala tal cual estaba
      // (misma contraseña, mismos espectadores, sus conexiones de vídeo intactas).
      clearTimeout(room.hostGraceTimer);
      room.hostGraceTimer = null;
      const old = room.hostWs;
      room.hostWs = ws; // ANTES de cerrar la vieja, para que su 'close' no cuente como "se fue"
      if (old && old !== ws) { try { old.terminate(); } catch { /* ignorar */ } }
      ws.role = 'host';
      ws.roomId = roomId;
      send(ws, {
        type: 'host-ready',
        resumed: true,
        token: room.hostToken,
        uploadToken: newUploadToken(ws),
        viewerCount: realViewerCount(room),
        // Con quién debe tener conexión el móvil, y quién le ve a través de LiveKit.
        viewers: [...room.viewers.keys()].filter((id) => !room.viewers.get(id).chatOnly && !room.viewers.get(id).relayed),
        relayed: [...room.viewers.keys()].filter((id) => room.viewers.get(id).relayed),
        relay: !!room.relay,
      });
      checkRelay(room);
      // Sin 'viewer-joined' uno a uno: la app compara la lista 'viewers' con las
      // conexiones que ya tiene, crea las que falten (quien entró durante el corte)
      // y cierra las que sobren (quien se fue durante el corte).
      return attachHandlers();
    }

    if ((room.hostWs && room.hostWs.readyState === room.hostWs.OPEN) || room.hostGraceTimer) {
      send(ws, { type: 'error', message: 'Esta sala ya tiene una emisión activa desde otro dispositivo.' });
      ws.close();
      return;
    }
    room.hostWs = ws;
    room.hostKey = key || null;
    room.hostToken = crypto.randomBytes(16).toString('hex');
    ws.role = 'host';
    ws.roomId = roomId;

    // Si ya había espectadores conectados ANTES de que este anfitrión pusiera
    // contraseña (por ejemplo, si abrieron el enlace justo antes de arrancar la
    // emisión, cuando la sala todavía no tenía ni contraseña ni dueño), hay que
    // volver a comprobarlos ahora: si lo que mandaron como contraseña no
    // coincide con la que se acaba de fijar, se les desconecta — su página lo
    // detecta solo y les vuelve a pedir la contraseña correcta (ver
    // showPasswordPrompt en watch.html). Sin esto, alguien podría quedarse
    // viendo la emisión sin haber acertado nunca la contraseña.
    if (room.hostKey) {
      for (const viewerWs of room.viewers.values()) {
        if (!sameKey(viewerWs.providedKey, room.hostKey)) {
          send(viewerWs, { type: 'error', message: 'Contraseña incorrecta.' });
          viewerWs.close();
        }
      }
    }

    send(ws, {
      type: 'host-ready',
      resumed: false,
      token: room.hostToken,
      uploadToken: newUploadToken(ws),
      viewerCount: realViewerCount(room),
      viewers: [...room.viewers.keys()].filter((id) => !room.viewers.get(id).chatOnly),
    });

    // Avisar al host de los espectadores que ya estaban esperando
    for (const [viewerId, v] of room.viewers) {
      if (!v.chatOnly) send(ws, { type: 'viewer-joined', viewerId });
    }
    checkRelay(room);
  } else {
    // viewer
    // Invitado del directo con su permiso de chat: entra solo al chat (sin vídeo,
    // sin contraseña y sin contar como espectador).
    const chatOnly = !!chatTok && !!room.lkChatTokens && room.lkChatTokens.has(chatTok);
    if (chatOnly) key = room.hostKey || '';
    if (room.hostKey && overLimit('badkey', req)) {
      send(ws, { type: 'error', message: 'Demasiados intentos. Espera un minuto.' });
      ws.close();
      cleanupEmptyRoom(roomId);
      return;
    }
    if (room.hostKey && !sameKey(room.hostKey, key)) {
      rateLimited('badkey', req);
      send(ws, { type: 'error', message: 'Contraseña incorrecta.' });
      ws.close();
      return;
    }
    if (room.viewers.size >= MAX_VIEWERS_PER_ROOM) {
      send(ws, { type: 'error', message: 'La sala está llena.' });
      ws.close();
      return;
    }
    const viewerId = crypto.randomBytes(6).toString('hex');
    room.viewers.set(viewerId, ws);
    ws.role = 'viewer';
    ws.roomId = roomId;
    ws.viewerId = viewerId;
    ws.chatOnly = chatOnly;
    ws.chatToken = chatOnly ? chatTok : '';
    // Se recuerda qué contraseña mandó, para poder revalidarlo si más tarde
    // llega (o cambia) el anfitrión con una contraseña distinta (ver arriba).
    ws.providedKey = key;

    send(ws, {
      type: 'viewer-registered',
      viewerId,
      hostOnline: !!room.hostWs || !!room.hostGraceTimer,
      uploadToken: newUploadToken(ws),
      grid: !!room.lkActive && !room.lkPrivate,
      private: !!room.lkPrivate,
    });
    // Con la emisión ya en LiveKit, entra directamente por ahí: el móvil ni se entera.
    if (room.relay && room.relay.ready && !room.relay.stopping && ws.canRelay && !chatOnly) {
      ws.relayed = true;
      offerRelay(room, ws);
    }
    if (room.hostWs && !chatOnly) {
      send(room.hostWs, { type: 'viewer-joined', viewerId, relayed: !!ws.relayed });
    }
    broadcastViewerCount(room);
  }

  attachHandlers();

  function attachHandlers() {
  ws.on('message', (raw) => {
    let msg;
    try {
      msg = JSON.parse(raw.toString());
    } catch {
      return;
    }
    // Latido a nivel de aplicación que mandan el navegador y la app (además de
    // los ping/pong del propio WebSocket): solo sirve para que la conexión
    // nunca parezca inactiva. No se reenvía a nadie.
    if (msg.type === 'ping') { ws.isAlive = true; return; }

    const r = rooms.get(ws.roomId);
    if (!r) return;

    if (ws.role === 'host') {
      if (msg.type === 'bye') {
        // El anfitrión ha pulsado "Detener" a propósito: la emisión termina AQUÍ,
        // en el acto. Antes se esperaba al cierre del WebSocket, y a través del
        // proxy de Render ese cierre llegaba unos 10 s tarde: los espectadores (y
        // la grabación de OBS) tardaban eso en enterarse de que había terminado.
        ws.byeSent = true;
        if (r.hostWs === ws) {
          r.hostWs = null;
          r.hostKey = null;
          r.hostToken = null;
          endRelay(r);
          stopGrid(r);
          clearChat(r);
          for (const viewer of r.viewers.values()) {
            send(viewer, { type: 'host-offline' });
          }
          cleanupEmptyRoom(ws.roomId);
        }
        try { ws.terminate(); } catch { /* ignorar */ }
        return;
      }
      if (msg.type === 'react') { handleReaction(r, ws, msg); return; }
      if (msg.type === 'edit') { handleEdit(r, ws, msg, req); return; }
      // Directo con invitados: permiso del anfitrión para LiveKit e invitaciones.
      if (msg.type === 'lk-call' || msg.type === 'lk-call-cancel') {
        if (r.hostWs !== ws) return;
        const target = users.get(String(msg.to || ''));
        const callId = String(msg.callId || '').slice(0, 40);
        if (msg.type === 'lk-call-cancel') {
          if (target) send(target, { type: 'call-cancelled', callId, room: ws.roomId });
          else if (pushTokens.has(String(msg.to || ''))) {
            push.sendData(pushTokens.get(String(msg.to)), { type: 'call-cancelled', callId, room: ws.roomId });
          }
          return;
        }
        if (!livekit.configured()) {
          send(ws, { type: 'lk-error', message: 'Los directos con invitados no están activados en el servidor.' });
          return;
        }
        const to = String(msg.to || '');
        const fcm = pushTokens.get(to) || (typeof msg.push === 'string' ? msg.push.slice(0, 4096) : '');
        if (!target && !(fcm && push.configured())) {
          send(ws, { type: 'lk-call-status', callId, to, status: 'offline' });
          return;
        }
        if (r.lkExpelled) r.lkExpelled.delete(to); // quien emite puede perdonar
        const code = livekit.createInvite(r, 'host', to);
        if (!code) { send(ws, { type: 'lk-error', message: 'Demasiadas invitaciones sin usar. Espera un poco.' }); return; }
        const call = {
          type: 'incoming-call', callId, room: ws.roomId, code, priv: msg.private ? '1' : '',
          fromId: userIdFromSecret(String(msg.from || '')),
          fromName: String(msg.name || '').trim().slice(0, 40) || 'Alguien',
        };
        if (target) {
          send(target, call);
          send(ws, { type: 'lk-call-status', callId, to, status: 'ringing' });
          return;
        }
        // Con la app cerrada: el aviso va por Firebase y la despierta.
        const host = ws;
        push.sendData(fcm, call).then((result) => {
          if (result === 'gone') pushTokens.delete(to);
          send(host, { type: 'lk-call-status', callId, to, status: result === 'ok' ? 'ringing' : 'offline' });
        });
        return;
      }
      if (msg.type === 'lk-expel') {
        if (r.hostWs === ws) expelFrom(r, ws.roomId, 'host', String(msg.identity || ''));
        return;
      }
      if (msg.type === 'lk-join' || msg.type === 'lk-invite' || msg.type === 'lk-leave' || msg.type === 'lk-private') {
        if (r.hostWs !== ws) return;
        if (msg.type === 'lk-private') { setPrivate(r, ws.roomId, !!msg.on); return; }
        if (!livekit.configured()) {
          send(ws, { type: 'lk-error', message: 'Los directos con invitados no están activados en el servidor.' });
          return;
        }
        if (msg.type === 'lk-leave') { stopGrid(r); return; }
        if (msg.type === 'lk-join') {
          r.lkHostUser = userIdFromSecret(String(msg.from || '')) || r.lkHostUser || '';
          send(ws, { type: 'lk-token', ...livekit.hostGrant(ws.roomId, String(msg.name || '').trim()) });
          return;
        }
        const code = livekit.createInvite(r);
        if (!code) { send(ws, { type: 'lk-error', message: 'Demasiadas invitaciones sin usar. Espera un poco.' }); return; }
        send(ws, { type: 'lk-invite', code, room: ws.roomId });
        return;
      }
      if ((msg.type === 'state' || msg.type === 'chat') && !msg.viewerId) {
        // A diferencia de offer/answer/candidate (dirigidos a un viewer concreto
        // con msg.viewerId), estos van a TODOS los espectadores conectados a la
        // vez: 'state' para que cada uno actualice sus iconos de "sin señal", y
        // 'chat' cuando el propio anfitrión escribe algo — es un chat compartido,
        // lo ve todo el mundo, no un mensaje privado a un espectador concreto.
        let out;
        if (msg.type === 'chat') {
          const content = chatContent(r, ws, msg);
          if (!content) return;
          out = registerChat(r, msg, { type: 'chat', ...content, name: 'Anfitrión', ts: Date.now() });
        } else {
          out = { type: 'state', hasVideo: !!msg.hasVideo, hasAudio: !!msg.hasAudio, source: String(msg.source || '').slice(0, 32) };
        }
        for (const viewer of r.viewers.values()) send(viewer, out);
        if (out.type === 'chat') updatePreview(r, out.id, out.text, req);
        return;
      }
      // El host manda el resto de mensajes dirigidos a un viewer concreto:
      // {type, viewerId, ...} — incluido 'state' cuando SÍ lleva viewerId (para
      // ponerse al día a un espectador que se acaba de conectar).
      if (msg.viewerId === relay.RELAY_ID) {
        if (r.hostWs !== ws || !r.relay) return;
        if (msg.type === 'offer') relayOffer(r, String(msg.sdp || ''));
        else if (msg.type === 'candidate' && r.relay.bridge) r.relay.bridge.candidate(msg.candidate);
        return;
      }
      if (!HOST_TO_VIEWER_TYPES.has(msg.type)) return;
      const target = r.viewers.get(msg.viewerId);
      if (target) send(target, msg);
    } else {
      // El viewer manda mensajes al host; el servidor añade su viewerId
      msg.viewerId = ws.viewerId;
      if (msg.type === 'react') { handleReaction(r, ws, msg); return; }
      if (msg.type === 'edit') { handleEdit(r, ws, msg, req); return; }
      if (msg.type === 'chat') {
        // Chat compartido: el mensaje de un espectador lo ve el anfitrión Y
        // también el resto de espectadores (como el chat de un directo normal),
        // no solo el anfitrión. Se sanea texto/nombre por si acaso.
        // Sin anfitrión conectado no hay emisión de verdad — el chat no debe
        // seguir "vivo" después de que termine (watch.html ya deshabilita el
        // campo en ese momento, esto es el mismo control por si acaso, del lado
        // del servidor).
        if (!r.hostWs) return;
        const content = chatContent(r, ws, msg);
        if (!content) return;
        const out = registerChat(r, msg, {
          type: 'chat',
          viewerId: ws.viewerId,
          ...content,
          name: viewerChatName(msg.name),
          ts: Date.now(),
        });
        send(r.hostWs, out);
        for (const viewer of r.viewers.values()) send(viewer, out);
        updatePreview(r, out.id, out.text, req);
        return;
      }
      // Ya ve la emisión por LiveKit, o no ha podido y necesita la conexión directa.
      if (msg.type === 'relay-ok') { 
        if (r.relay && r.relay.ready && !r.relay.stopping) setRelayed(r, ws, true);
        // Justo se estaba volviendo a la directa y ya ha soltado la suya: necesita otra.
        else if (r.hostWs) send(r.hostWs, { type: 'viewer-media', viewerId: ws.viewerId, on: true });
        return;
      }
      if (msg.type === 'relay-fail') { ws.noRelay = true; setRelayed(r, ws, false); return; }
      if (!VIEWER_TO_HOST_TYPES.has(msg.type)) return;
      if (r.hostWs) send(r.hostWs, msg);
    }
  });

  ws.on('close', () => {
    const r = rooms.get(ws.roomId);
    if (!r) return;
    if (ws.role === 'host' && r.hostWs === ws && ws.byeSent) {
      // Parada intencionada: se avisa a todos ya mismo, sin margen de reconexión.
      r.hostWs = null;
      r.hostKey = null;
      r.hostToken = null;
      endRelay(r);
      stopGrid(r);
      clearChat(r);
      for (const viewer of r.viewers.values()) {
        send(viewer, { type: 'host-offline' });
      }
    } else if (ws.role === 'host' && r.hostWs === ws) {
      r.hostWs = null;
      // No se da por terminada todavía (ver HOST_GRACE_MS): se espera a que la
      // app se reconecte. Si no vuelve a tiempo, entonces sí se avisa a todos.
      const roomId = ws.roomId;
      clearTimeout(r.hostGraceTimer);
      r.hostGraceTimer = setTimeout(() => {
        const rr = rooms.get(roomId);
        if (!rr) return;
        rr.hostGraceTimer = null;
        if (rr.hostWs) return; // ya volvió
        rr.hostKey = null;
        rr.hostToken = null;
        endRelay(rr);
        stopGrid(rr);
        clearChat(rr);
        for (const viewer of rr.viewers.values()) {
          send(viewer, { type: 'host-offline' });
        }
        cleanupEmptyRoom(roomId);
      }, HOST_GRACE_MS);
    } else if (ws.role === 'viewer') {
      r.viewers.delete(ws.viewerId);
      if (r.hostWs && !ws.chatOnly) send(r.hostWs, { type: 'viewer-left', viewerId: ws.viewerId });
      broadcastViewerCount(r);
    }
    cleanupEmptyRoom(ws.roomId);
  });
  }
  }
});

httpServer.listen(PORT, () => {
  console.log(`QuickStream escuchando en el puerto ${PORT}`);
  usage.start((allowed) => {
    for (const room of rooms.values()) {
      if (allowed) checkRelay(room); else stopRelay(room, 'los directos han llegado a su tope del mes');
    }
  });
});
