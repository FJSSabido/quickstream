'use strict';
// Fotos y audios que se mandan los amigos. La app los sube aquí, manda el mensaje con
// el identificador que recibe y el móvil del otro los descarga y se los queda. Solo
// están en memoria: se borran al poco de descargarlos (o a los 7 días) y si el
// servidor se reinicia antes, se pierden. Solo los puede pedir quien los manda o a
// quien van.
const crypto = require('crypto');

const MAX_BYTES = 8 * 1024 * 1024;             // 5 minutos de audio de sobra
const MAX_FROM_USER = 30 * 1024 * 1024;        // de una persona, sin descargar todavía
const MAX_TOTAL = 100 * 1024 * 1024;           // entre todas: al pasarse se borran los más antiguos
const TTL_MS = 7 * 24 * 60 * 60 * 1000;        // lo mismo que esperan los mensajes
const UNSENT_MS = 2 * 60 * 1000;               // subido, pero sin mandar el mensaje
const AFTER_DOWNLOAD_MS = 10 * 60 * 1000;      // margen por si la descarga no se guardó bien
const USER_ID = /^[a-km-np-z2-9]{12}$/;

/**
 * kindOf(datos) -> { kind: 'image' | 'audio', type } o null, por su contenido.
 * userOf(req) -> id de quien hace la petición, o ''.
 */
module.exports = function createFriendFiles({ kindOf, userOf, rateLimited, headers }) {
  const files = new Map(); // id -> { from, to, kind, type, data, sent, expires }, de más antiguo a más nuevo

  function store(from, to, kind, type, data) {
    const id = crypto.randomBytes(16).toString('hex');
    files.set(id, { from, to, kind, type, data, sent: false, expires: Date.now() + UNSENT_MS });
    let total = 0;
    let mine = 0;
    for (const f of files.values()) {
      total += f.data.length;
      if (f.from === from) mine += f.data.length;
    }
    for (const [oldId, f] of files) {
      if (total <= MAX_TOTAL && mine <= MAX_FROM_USER) break;
      if (total <= MAX_TOTAL && f.from !== from) continue;
      files.delete(oldId);
      total -= f.data.length;
      if (f.from === from) mine -= f.data.length;
    }
    return id;
  }

  function reply(res, status, body) {
    res.writeHead(status, { ...headers, 'Content-Type': 'application/json', 'Cache-Control': 'no-store' });
    res.end(JSON.stringify(body));
  }

  /** POST /friend-file, con quién lo manda (X-QuickStream-User) y para quién (X-QuickStream-To). */
  function upload(req, res) {
    const refuse = (status, error) => {
      res.setHeader('Connection', 'close'); // no se lee el resto
      reply(res, status, { error });
    };
    const from = userOf(req);
    const to = String(req.headers['x-quickstream-to'] || '');
    if (!from || !USER_ID.test(to)) { refuse(403, 'forbidden'); return; }
    if (rateLimited(req)) { refuse(429, 'rate_limited'); return; }
    if (Number(req.headers['content-length']) > MAX_BYTES) { refuse(413, 'too_big'); return; }
    const chunks = [];
    let size = 0;
    req.on('data', (c) => {
      size += c.length;
      if (size > MAX_BYTES) { chunks.length = 0; req.destroy(); return; }
      chunks.push(c);
    });
    req.on('error', () => { /* se cortó la subida */ });
    req.on('end', () => {
      const data = Buffer.concat(chunks);
      // Cifrado por la app: aquí no se puede saber qué es, solo lo sabe a quien va.
      const sealed = req.headers['x-quickstream-encrypted'] === '1' && data.length > 28;
      const what = sealed ? { kind: 'enc', type: 'application/octet-stream' } : kindOf(data);
      if (!what) { reply(res, 415, { error: 'bad_type' }); return; }
      reply(res, 200, { id: store(from, to, what.kind, what.type, data) });
    });
  }

  /** GET /friend-file/<id>. */
  function download(req, res, id) {
    const file = files.get(id);
    const user = userOf(req);
    if (!file || !user || (user !== file.to && user !== file.from)) { reply(res, 404, { error: 'not_found' }); return; }
    res.writeHead(200, {
      ...headers, 'Content-Type': file.type, 'Content-Length': file.data.length, 'Cache-Control': 'private, no-store',
    });
    res.end(file.data, () => {
      if (user === file.to) file.expires = Math.min(file.expires, Date.now() + AFTER_DOWNLOAD_MS);
    });
  }

  /** Un archivo subido por esa persona para ese amigo y sin usar: devuelve qué es, o ''. */
  function take(id, from, to) {
    const file = files.get(id);
    if (!file || file.sent || file.from !== from || file.to !== to) return '';
    file.sent = true;
    file.expires = Date.now() + TTL_MS;
    return file.kind;
  }

  setInterval(() => {
    const now = Date.now();
    for (const [id, f] of files) if (now >= f.expires) files.delete(id);
  }, 60000).unref();

  /** Borra lo mandado por esa persona o para ella. */
  function forget(user) {
    for (const [id, f] of files) if (f.from === user || f.to === user) files.delete(id);
  }

  return { upload, download, take, forget };
};
