// Previsualización de los enlaces del chat (título, descripción e imagen).
//
// La página la pide ESTE SERVIDOR, no el móvil ni el navegador de quien mira:
// así la web enlazada no ve la IP de todos los que están en el chat. A cambio,
// cualquiera puede hacer que el servidor visite la dirección que quiera, y por eso:
//  - solo se conecta a direcciones públicas de internet, y se comprueba la IP a
//    la que se conecta DE VERDAD, también tras cada redirección (si no, un enlace
//    podría curiosear en la red interna de donde está alojado);
//  - hay topes de tiempo, de tamaño, de páginas a la vez y de memoria;
//  - lo que sale de aquí es texto plano y fotos comprobadas, nunca HTML.

const http = require('http');
const https = require('https');
const dns = require('dns');
const net = require('net');
const zlib = require('zlib');
const crypto = require('crypto');

const TIMEOUT_MS = 8000;                    // por página o foto, redirecciones incluidas
const MAX_REDIRECTS = 4;
const MAX_HTML = 1024 * 1024;               // lo que interesa está al principio de la página
const MAX_IMAGE = 3 * 1024 * 1024;
const MAX_IMAGES_TOTAL = 40 * 1024 * 1024;  // fotos en memoria, entre todas las salas
const MAX_ACTIVE = 6;                       // páginas a la vez...
const MAX_WAITING = 40;                     // ...y esperando turno
const MAX_CACHED = 300;
const CACHE_OK_MS = 10 * 60 * 1000;
const CACHE_FAIL_MS = 60 * 1000;

// --- Qué parte de un mensaje es un enlace --------------------------------------
// Mismas reglas que watch.html (LINK_RE) y la app (ChatLinks.kt).
const LINK_RE = /(?:https?:\/\/|www\.)[^\s<>"]+|(?:[a-z0-9-]+\.)+(?:com|es|net|org|tv|io|gg|me|app|dev|live|info|eu|cat|gal|be|ly)(?![\w.@-]*[\w@])(?:[\/?#][^\s<>"]*)?/gi;

/** El primer enlace de un mensaje, ya normalizado, o '' si no hay. */
function firstLink(text) {
  for (const m of text.matchAll(LINK_RE)) {
    if (m.index > 0 && /[\w@.\-\/]/.test(text[m.index - 1])) continue;
    let shown = m[0].replace(/[.,;:!?'*\]}»”…]+$/, '');
    while (shown.endsWith(')') && shown.split(')').length > shown.split('(').length) shown = shown.slice(0, -1);
    try {
      return new URL(/^https?:\/\//i.test(shown) ? shown : 'https://' + shown).href;
    } catch { /* no era una dirección válida: se mira el siguiente */ }
  }
  return '';
}

// --- Solo direcciones públicas ---------------------------------------------------
const blocked = new net.BlockList();
for (const [addr, bits] of [
  ['0.0.0.0', 8], ['10.0.0.0', 8], ['100.64.0.0', 10], ['127.0.0.0', 8], ['169.254.0.0', 16],
  ['172.16.0.0', 12], ['192.0.0.0', 24], ['192.0.2.0', 24], ['192.88.99.0', 24], ['192.168.0.0', 16],
  ['198.18.0.0', 15], ['198.51.100.0', 24], ['203.0.113.0', 24], ['224.0.0.0', 4], ['240.0.0.0', 4],
]) blocked.addSubnet(addr, bits, 'ipv4');
for (const [addr, bits] of [
  ['2001::', 23], ['2001:db8::', 32], ['2002::', 16],
]) blocked.addSubnet(addr, bits, 'ipv6');
const globalV6 = new net.BlockList();
globalV6.addSubnet('2000::', 3, 'ipv6'); // las únicas IPv6 públicas; deja fuera ::1, fc00::, ::ffff:...

function isPublicAddress(ip) {
  const family = net.isIP(ip);
  if (family === 4) return !blocked.check(ip, 'ipv4');
  if (family === 6) return globalV6.check(ip, 'ipv6') && !blocked.check(ip, 'ipv6');
  return false;
}

// --- Leer la página --------------------------------------------------------------
const ENTITIES = {
  amp: '&', lt: '<', gt: '>', quot: '"', apos: "'", nbsp: ' ', ndash: '–', mdash: '—', hellip: '…',
  laquo: '«', raquo: '»', lsquo: '‘', rsquo: '’', ldquo: '“', rdquo: '”', middot: '·', bull: '•',
  aacute: 'á', eacute: 'é', iacute: 'í', oacute: 'ó', uacute: 'ú', ntilde: 'ñ', uuml: 'ü', ccedil: 'ç',
  Aacute: 'Á', Eacute: 'É', Iacute: 'Í', Oacute: 'Ó', Uacute: 'Ú', Ntilde: 'Ñ', agrave: 'à', egrave: 'è',
  ograve: 'ò', iquest: '¿', iexcl: '¡', euro: '€', copy: '©', reg: '®', trade: '™',
};

function decodeEntities(s) {
  return s.replace(/&(?:#(\d{1,7})|#x([0-9a-f]{1,6})|([a-z]{2,8}));/gi, (all, dec, hex, name) => {
    if (name) return Object.hasOwn(ENTITIES, name) ? ENTITIES[name] : all;
    const code = dec ? parseInt(dec, 10) : parseInt(hex, 16);
    return code > 0 && code <= 0x10ffff && !(code >= 0xd800 && code <= 0xdfff) ? String.fromCodePoint(code) : '';
  });
}

/** Texto de una web ajena listo para enseñar: una línea, sin caracteres invisibles y con tope. */
function cleanText(raw, max) {
  const s = decodeEntities(String(raw || '').slice(0, max * 12))
    // Controles y marcas de dirección (que pueden hacer que se lea otra cosa).
    .replace(/[\u0000-\u001f\u007f-\u009f\u200b\u200e\u200f\u2028-\u202e\u2060-\u206f\ufeff]/g, ' ')
    .replace(/\s+/g, ' ').trim();
  const chars = Array.from(s);
  return chars.length > max ? chars.slice(0, max).join('').trimEnd() + '…' : s;
}

function decodeHtml(body, contentType) {
  const head = body.subarray(0, 2048).toString('latin1');
  const charset = (/charset\s*=\s*["']?([\w-]{2,20})/i.exec(contentType) ||
    /<meta[^>]{0,200}charset\s*=\s*["']?([\w-]{2,20})/i.exec(head) || [])[1] || 'utf-8';
  try { return new TextDecoder(charset).decode(body); } catch { return body.toString('utf8'); }
}

/** Título, descripción e imagen que la página declara para compartirse (Open Graph y similares). */
function parseHtml(html) {
  const meta = new Map();
  // Con topes en todo: la página puede estar hecha a mala idea para atascar esto.
  const metaStart = /<meta\s/gi;
  for (let n = 0; n < 200; n++) {
    const m = metaStart.exec(html);
    if (!m) break;
    const tag = /^<meta(?:[^>"']|"[^"]*"|'[^']*')*>/i.exec(html.slice(m.index, m.index + 3000));
    if (!tag) continue;
    const attrs = {};
    for (const a of tag[0].matchAll(/([a-z:_-]{1,30})\s{0,5}=\s{0,5}(?:"([^"]*)"|'([^']*)'|([^\s"'>]+))/gi)) {
      attrs[a[1].toLowerCase()] = a[2] ?? a[3] ?? a[4] ?? '';
    }
    const key = String(attrs.property || attrs.name || attrs.itemprop || '').toLowerCase();
    if (key && attrs.content && !meta.has(key)) meta.set(key, attrs.content);
  }
  const pick = (...keys) => keys.map((k) => meta.get(k)).find(Boolean) || '';
  const title = pick('og:title', 'twitter:title') || (/<title[^>]{0,200}>([^<]{1,600})/i.exec(html) || [])[1];
  return {
    title,
    description: pick('og:description', 'twitter:description', 'description'),
    image: decodeEntities(pick('og:image:secure_url', 'og:image', 'og:image:url', 'twitter:image', 'twitter:image:src')).trim(),
  };
}

/** Tipo de la foto según sus primeros bytes (no se confía en lo que diga la web), o ''. */
function imageType(b) {
  if (b.length < 16) return '';
  if (b[0] === 0xff && b[1] === 0xd8 && b[2] === 0xff) return 'image/jpeg';
  if (b.readUInt32BE(0) === 0x89504e47) return 'image/png';
  if (b.toString('latin1', 0, 4) === 'GIF8') return 'image/gif';
  if (b.toString('latin1', 0, 4) === 'RIFF' && b.toString('latin1', 8, 12) === 'WEBP') return 'image/webp';
  return '';
}

// YouTube no siempre enseña los datos del vídeo a un servidor, pero tiene una
// dirección pensada justo para esto (oEmbed).
function youtubeOembed(url) {
  const host = url.hostname.replace(/^(www|m|music)\./, '');
  const isVideo = (host === 'youtube.com' && /^\/(watch|shorts\/|live\/|playlist)/.test(url.pathname)) ||
    (host === 'youtu.be' && url.pathname.length > 1);
  return isVideo ? new URL('https://www.youtube.com/oembed?format=json&url=' + encodeURIComponent(url.href)) : null;
}

/** [allowAddress] y [allowPort] solo se cambian en las pruebas. */
function createLinkPreviews({
  allowAddress = isPublicAddress,
  allowPort = (port) => port === '' || port === '80' || port === '443',
} = {}) {
  const cache = new Map();  // enlace -> { promise, exp }
  const images = new Map(); // id -> { type, data }, de menos a más reciente
  let imagesSize = 0;
  let active = 0;
  const waiting = [];

  function lookup(hostname, options, cb) {
    dns.lookup(hostname, { ...options, all: true }, (err, list) => {
      if (err) { cb(err); return; }
      if (!list.length || !list.every((a) => allowAddress(a.address))) { cb(new Error('dirección no permitida')); return; }
      if (options.all) cb(null, list);
      else cb(null, list[0].address, list[0].family);
    });
  }

  function requestOnce(url, accept, signal) {
    return new Promise((resolve, reject) => {
      const literal = url.hostname.replace(/^\[|\]$/g, '');
      if (!/^https?:$/.test(url.protocol) || url.username || url.password || !allowPort(url.port) ||
          (net.isIP(literal) && !allowAddress(literal))) { // con una IP escrita a mano no se llega a llamar a lookup
        reject(new Error('dirección no permitida'));
        return;
      }
      const req = (url.protocol === 'https:' ? https : http).get(url, {
        lookup,
        signal,
        agent: false,
        maxHeaderSize: 32 * 1024,
        headers: {
          'User-Agent': 'Mozilla/5.0 (compatible; LinkPreviewBot/1.0)',
          'Accept': accept,
          'Accept-Language': 'es,en;q=0.7',
          'Accept-Encoding': 'gzip, deflate, br',
        },
      }, resolve);
      req.on('error', reject);
    });
  }

  /** Lee como mucho [max] bytes ya descomprimidos. Si hay más: se corta ([cut]) o se descarta. */
  function readBody(res, max, cut) {
    return new Promise((resolve, reject) => {
      const encoding = String(res.headers['content-encoding'] || '').toLowerCase();
      const unzip = /gzip|deflate/.test(encoding) ? zlib.createUnzip()
        : encoding === 'br' ? zlib.createBrotliDecompress() : null;
      const stream = unzip ? res.pipe(unzip) : res;
      const chunks = [];
      let size = 0;
      const stop = () => { res.destroy(); if (unzip) unzip.destroy(); };
      const fail = (err) => { stop(); reject(err); };
      res.on('error', fail);
      res.on('aborted', () => fail(new Error('conexión cortada')));
      if (unzip) unzip.on('error', fail);
      stream.on('data', (c) => {
        chunks.push(c);
        size += c.length;
        if (size <= max) return;
        if (cut) resolve(Buffer.concat(chunks).subarray(0, max));
        else reject(new Error('demasiado grande'));
        stop();
      });
      stream.on('end', () => resolve(Buffer.concat(chunks)));
    });
  }

  /** Descarga una dirección siguiendo redirecciones. */
  async function download(start, accept, limits) {
    const signal = AbortSignal.timeout(TIMEOUT_MS);
    let url = start;
    for (let hop = 0; hop <= MAX_REDIRECTS; hop++) {
      const res = await requestOnce(url, accept, signal);
      res.on('error', () => { /* al descartar la respuesta */ });
      if (res.statusCode >= 300 && res.statusCode < 400 && res.headers.location) {
        res.destroy();
        url = new URL(res.headers.location, url);
        continue;
      }
      const type = String(res.headers['content-type'] || '').toLowerCase();
      const limit = limits(type);
      if (res.statusCode !== 200 || !limit) {
        res.destroy();
        throw new Error(`respuesta ${res.statusCode} ${type}`);
      }
      return { url, type, body: await readBody(res, limit.max, limit.cut) };
    }
    throw new Error('demasiadas redirecciones');
  }

  function storeImage(data) {
    const type = imageType(data);
    if (!type) return '';
    const id = crypto.randomBytes(16).toString('hex');
    images.set(id, { type, data });
    imagesSize += data.length;
    for (const [oldId, old] of images) {
      if (imagesSize <= MAX_IMAGES_TOTAL) break;
      images.delete(oldId);
      imagesSize -= old.data.length;
    }
    return id;
  }

  async function fetchImage(address, base) {
    if (!address) return '';
    try {
      const { body } = await download(new URL(address, base), 'image/webp,image/png,image/jpeg,image/gif',
        () => ({ max: MAX_IMAGE, cut: false }));
      return storeImage(body);
    } catch {
      return ''; // sin foto, pero con título
    }
  }

  async function build(link) {
    const url = new URL(link);
    let page = null;
    const oembed = youtubeOembed(url);
    if (oembed) {
      try {
        const { body } = await download(oembed, 'application/json', () => ({ max: 64 * 1024, cut: false }));
        const d = JSON.parse(body.toString('utf8'));
        page = { title: d.title, description: d.author_name, image: String(d.thumbnail_url || ''), base: oembed };
      } catch { /* se intenta con la página normal */ }
    }
    let imageId = '';
    if (!page) {
      const res = await download(url, 'text/html,application/xhtml+xml,image/*;q=0.8', (type) => {
        if (/^(text\/html|application\/xhtml)/.test(type)) return { max: MAX_HTML, cut: true };
        if (type.startsWith('image/')) return { max: MAX_IMAGE, cut: false };
        return null;
      });
      if (res.type.startsWith('image/')) {
        imageId = storeImage(res.body);
        page = { title: '', description: '', image: '' };
      } else {
        page = { ...parseHtml(decodeHtml(res.body, res.type)), base: res.url };
      }
    }
    const title = cleanText(page.title, 120);
    if (!title && !imageId) return null;
    imageId = imageId || await fetchImage(page.image, page.base);
    return {
      url: link,
      // El dominio del enlace, no el nombre que diga la web: que nadie pueda
      // hacerse pasar por otra página.
      site: url.hostname.replace(/^www\./, ''),
      title,
      description: cleanText(page.description, 200),
      image: imageId ? `/preview-image/${imageId}` : '',
    };
  }

  async function withTurn(task) {
    if (active >= MAX_ACTIVE) {
      if (waiting.length >= MAX_WAITING) throw new Error('demasiadas previsualizaciones a la vez');
      await new Promise((resolve) => waiting.push(resolve)); // quien termina cede su sitio
    } else {
      active++;
    }
    try {
      return await task();
    } finally {
      const next = waiting.shift();
      if (next) next();
      else active--;
    }
  }

  /** Previsualización de un enlace, o null si no se puede. Nunca falla. */
  async function get(link) {
    const hit = cache.get(link);
    if (hit && Date.now() < hit.exp) {
      const preview = await hit.promise;
      if (!preview || !preview.image || getImage(preview.image)) return preview;
      // La foto ya se había borrado para hacer sitio: se vuelve a pedir.
      if (cache.get(link) !== hit) return get(link);
    }
    const entry = { exp: Infinity };
    entry.promise = withTurn(() => build(link)).catch(() => null).then((preview) => {
      entry.exp = Date.now() + (preview ? CACHE_OK_MS : CACHE_FAIL_MS);
      return preview;
    });
    cache.delete(link);
    cache.set(link, entry);
    if (cache.size > MAX_CACHED) cache.delete(cache.keys().next().value);
    return entry.promise;
  }

  /** La foto que hay en /preview-image/<id>, o null. */
  function getImage(pathname) {
    const id = pathname.slice('/preview-image/'.length);
    const image = images.get(id);
    if (!image) return null;
    images.delete(id); // pasa a ser la más reciente
    images.set(id, image);
    return image;
  }

  return { get, getImage };
}

module.exports = { createLinkPreviews, firstLink, imageType, isPublicAddress, parseHtml, cleanText };
