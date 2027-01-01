/**
 * Códigos de amigo que construye cada uno: animal-mineral-número y su nombre
 * ("1-3-4" + "Ana" es «Perro de hierro dobledualizado / Ana»; los nombres
 * de animales y minerales están en FriendCode.kt, aquí solo hay números).
 *
 * Aquí solo se sabe de quién es cada uno. No hay base de datos: se guarda en memoria y
 * cada móvil vuelve a pedir el suyo al conectarse, con un recibo firmado que dice desde
 * cuándo lo tiene. Si dos quieren el mismo, se lo queda el del recibo más antiguo.
 */
const crypto = require('crypto');

// Con la clave de LiveKit los recibos siguen valiendo cuando el servidor se reinicia.
const KEY = crypto.createHash('sha256').update('codigos:' + (process.env.LIVEKIT_API_SECRET || crypto.randomBytes(32).toString('hex'))).digest();
// El animal 0 es de quien creó QuickStream (SHA-256 de su identidad).
const OWNER = '78e96c4d490cefa0e84a9bce9e995a4486f2721409a7763d0ab2b4c228ebea74';
const MAX_CODES = 100000;
const MAX_PER_HOUR = 200;

const codes = new Map(); // "1-3-4/ana" -> { id, at }
const codeOf = new Map(); // id -> "1-3-4/ana"
const uses = new Map(); // id -> { n, reset }

function keyOf(code, name) {
  const n = String(name || '').normalize('NFD').replace(/\p{Mn}/gu, '').toLowerCase().replace(/[\s/]+/g, ' ').trim().slice(0, 40);
  return /^(0|[1-9]\d{0,2})-[1-9]\d?-\d$/.test(code) && n ? code + '/' + n : '';
}
const sign = (key, id, at) => at + '.' + crypto.createHmac('sha256', KEY).update(`${key}|${id}|${at}`).digest('hex');

function signedAt(key, id, receipt) {
  const at = parseInt(receipt, 10);
  const good = Buffer.from(sign(key, id, at));
  const got = Buffer.from(String(receipt || ''));
  return good.length === got.length && crypto.timingSafeEqual(good, got) ? at : 0;
}

function tooMany(id) {
  const now = Date.now();
  let c = uses.get(id);
  if (!c || c.reset < now) {
    if (uses.size >= 5000) uses.delete(uses.keys().next().value);
    c = { n: 0, reset: now + 60 * 60 * 1000 };
    uses.set(id, c);
  }
  return ++c.n > MAX_PER_HOUR;
}

/** Devuelve { receipt, displaced } (a quién se le quita, si a alguien) o { error }. */
function claim(id, code, name, receipt) {
  const key = keyOf(String(code), name);
  if (!key) return { error: 'invalid' };
  if (tooMany(id)) return { error: 'limit' };
  if (String(code).startsWith('0-') && crypto.createHash('sha256').update(id).digest('hex') !== OWNER) return { error: 'taken' };
  const cur = codes.get(key);
  const mine = cur && cur.id === id;
  const at = signedAt(key, id, receipt) || (mine ? cur.at : Date.now());
  if (cur && !mine && cur.at <= at) return { error: 'taken' };
  const before = codeOf.get(id);
  if (before && before !== key) codes.delete(before);
  if (cur && !mine) codeOf.delete(cur.id);
  if (!cur && codes.size >= MAX_CODES) {
    const [k, v] = codes.entries().next().value;
    codes.delete(k);
    codeOf.delete(v.id);
  }
  codes.set(key, { id, at });
  codeOf.set(id, key);
  return { receipt: sign(key, id, at), displaced: cur && !mine ? cur.id : '' };
}

/** De quién es un código: { id } ('' si de nadie que se haya conectado) o { error }. */
function find(asker, code, name) {
  if (tooMany(asker)) return { error: 'limit' };
  const c = codes.get(keyOf(String(code), name));
  return { id: c ? c.id : '' };
}

/** Borra el código de quien borra sus datos. */
function forget(id) {
  const key = codeOf.get(id);
  if (key) codes.delete(key);
  codeOf.delete(id);
  uses.delete(id);
}

module.exports = { claim, find, forget };
