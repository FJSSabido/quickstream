'use strict';
// Cuánto se lleva gastado de LiveKit este mes, para que los directos no dejen sin cupo a
// las llamadas: al llegar a su parte, los directos vuelven a la conexión directa (ver
// checkRelay en server.js) y lo que queda se reserva para las llamadas.
//
// LiveKit solo deja consultar el consumo por programa en sus planes caros, así que aquí se
// estima: cada minuto se pregunta qué salas hay y con cuánta gente. Los minutos salen casi
// exactos; los GB se calculan con la calidad máxima, así que tienden a quedarse largos.
//
// Render borra la memoria y el disco al reiniciar, así que la cuenta se guarda en LiveKit:
// en los datos de una sala vacía (USAGE_ROOM) en la que no entra nadie y que no gasta.

const livekit = require('./livekit');

// Lo que incluye el plan al mes. Los valores son los del plan gratis.
const num = (v, def) => (v === undefined || v === '' || !(Number(v) >= 0) ? def : Number(v));
const QUOTA_GB = num(process.env.LIVEKIT_QUOTA_GB, 50);
const QUOTA_MIN = num(process.env.LIVEKIT_QUOTA_MIN, 5000);
// Los directos pasan por LiveKit mientras el gasto total del mes no llegue a este porcentaje.
const RELAY_QUOTA_PCT = num(process.env.RELAY_QUOTA_PCT, 50);
const EVERY_MS = num(process.env.USAGE_EVERY_MS, 60000) || 60000;

const USAGE_ROOM = 'consumo'; // las demás empiezan por 'qs-', así que nadie puede entrar en esta
const KEEP_S = 40 * 24 * 60 * 60; // más que un mes

const MBPS_RELAY = 2.1;      // 720p a 1,8 Mbps y sonido en estéreo
const MBPS_CALL = 1.9;       // 720p
const MBPS_CALL_MANY = 0.6;  // desde 4 personas se pide en 360p

const monthOf = (ms) => new Date(ms).toISOString().slice(0, 7);

let usage = null;            // { month, gb, min }; null hasta haberlo leído de LiveKit
let lastAt = 0;
let lastAllowed = false;
let onChange = () => {};

// Lo que gasta una sala: personas conectadas y Mbps que salen de LiveKit hacia ellas.
function costOf(room) {
  const people = Number(room.num_participants ?? room.numParticipants) || 0;
  const pubs = Math.min(people, Number(room.num_publishers ?? room.numPublishers) || 0);
  if (String(room.name).endsWith('~directo')) return { people, mbps: pubs ? (people - pubs) * MBPS_RELAY : 0 };
  const copies = pubs * (people - 1); // cada uno recibe a todos los que emiten menos a sí mismo
  return { people, mbps: copies * (pubs < 4 ? MBPS_CALL : MBPS_CALL_MANY) };
}

function parse(room) {
  try {
    const u = JSON.parse(room.metadata);
    return typeof u.month === 'string' && u.gb >= 0 && u.min >= 0 ? { month: u.month, gb: u.gb, min: u.min } : null;
  } catch { return null; }
}

const percent = () => (usage ? Math.max(
  QUOTA_GB ? usage.gb / QUOTA_GB : 1, QUOTA_MIN ? usage.min / QUOTA_MIN : 1) * 100 : 0);

/** Si los directos pueden ir por LiveKit. Mientras no se sepa lo gastado, no. */
function relayAllowed() {
  return !!usage && (usage.month !== monthOf(Date.now()) ? RELAY_QUOTA_PCT > 0 : percent() < RELAY_QUOTA_PCT);
}

async function tick() {
  const rooms = await livekit.listRooms();
  if (!rooms) return; // LiveKit no contesta: ni se cuenta ni se pierde lo anterior
  const allowedBefore = lastAllowed;
  const now = Date.now();
  const month = monthOf(now);
  const box = rooms.find((r) => r.name === USAGE_ROOM);
  const saved = box ? parse(box) : null;
  if (!usage || usage.month !== month) {
    if (usage) console.log('[consumo]', usage.month, 'acaba con', usage.gb.toFixed(1), 'GB y', Math.round(usage.min), 'min');
    usage = { month, gb: 0, min: 0 };
  }
  // Al desplegar hay un rato dos servidores a la vez: manda la cuenta más alta.
  if (saved && saved.month === month) { usage.gb = Math.max(usage.gb, saved.gb); usage.min = Math.max(usage.min, saved.min); }

  const seconds = lastAt ? Math.min(now - lastAt, EVERY_MS * 3) / 1000 : 0;
  lastAt = now;
  for (const r of rooms) {
    if (r.name === USAGE_ROOM) continue;
    const c = costOf(r);
    usage.min += c.people * seconds / 60;
    usage.gb += c.mbps * seconds / 8000;
  }
  if (allowedBefore && !relayAllowed()) {
    console.warn('[consumo] los directos llegan a su tope:', Math.round(percent()) + '% del mes. Siguen por conexión directa');
  }
  lastAllowed = relayAllowed();
  if (allowedBefore !== lastAllowed) onChange(lastAllowed);
  if (!saved || saved.month !== month || saved.gb !== usage.gb || saved.min !== usage.min) {
    const ok = await livekit.saveRoomData(USAGE_ROOM, JSON.stringify(usage), !box, KEEP_S);
    if (!ok) console.warn('[consumo] no se ha podido guardar; se reintenta en la próxima cuenta');
  }
}

/** Empieza a contar. [changed](allowed): los directos llegan a su tope o pueden volver a LiveKit. */
function start(changed) {
  if (!livekit.configured()) return;
  onChange = changed;
  const loop = () => tick().catch((e) => console.warn('[consumo]', e.message))
    .finally(() => setTimeout(loop, usage ? EVERY_MS : Math.min(EVERY_MS, 10000)).unref());
  loop();
}

/** Para /livekit/status: lo gastado (estimado) y si los directos aún pueden usar LiveKit. */
function status() {
  return usage && {
    month: usage.month, gb: Math.round(usage.gb * 100) / 100, minutes: Math.round(usage.min),
    percent: Math.round(percent()), relayLimitPercent: RELAY_QUOTA_PCT, relayAllowed: relayAllowed(),
  };
}

module.exports = { start, status, relayAllowed, costOf };
