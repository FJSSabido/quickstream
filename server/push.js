'use strict';
// Llamadas de amigos con la app cerrada: el aviso va por Firebase Cloud Messaging
// (FCM), que despierta a QuickStream en el móvil del amigo para que suene.
//
// Usa la cuenta de servicio del proyecto de Firebase (variable de entorno
// FIREBASE_SERVICE_ACCOUNT, el JSON completo). Con ella se firma un permiso de
// Google de una hora y con ese permiso se manda cada aviso. Nada sale de aquí salvo
// el propio aviso. Sin la variable, todo queda desactivado.

const crypto = require('crypto');

let account = null;
try {
  const raw = (process.env.FIREBASE_SERVICE_ACCOUNT || '').trim();
  if (raw) {
    const a = JSON.parse(raw);
    if (a.client_email && a.private_key && a.project_id) account = a;
  }
} catch (e) {
  console.warn('[push] FIREBASE_SERVICE_ACCOUNT no es un JSON válido');
}

let cached = { token: '', expires: 0 };

function configured() {
  return !!account;
}

function b64url(buf) {
  return Buffer.from(buf).toString('base64').replace(/=+$/, '').replace(/\+/g, '-').replace(/\//g, '_');
}

async function accessToken() {
  const now = Math.floor(Date.now() / 1000);
  if (cached.token && cached.expires - 60 > now) return cached.token;
  const head = b64url(JSON.stringify({ alg: 'RS256', typ: 'JWT' }));
  const body = b64url(JSON.stringify({
    iss: account.client_email,
    scope: 'https://www.googleapis.com/auth/firebase.messaging',
    aud: 'https://oauth2.googleapis.com/token',
    iat: now,
    exp: now + 3600,
  }));
  const sig = b64url(crypto.createSign('RSA-SHA256').update(head + '.' + body).sign(account.private_key));
  const res = await fetch('https://oauth2.googleapis.com/token', {
    method: 'POST',
    headers: { 'Content-Type': 'application/x-www-form-urlencoded' },
    body: new URLSearchParams({
      grant_type: 'urn:ietf:params:oauth:grant-type:jwt-bearer',
      assertion: head + '.' + body + '.' + sig,
    }),
  });
  const data = await res.json().catch(() => ({}));
  if (!res.ok || !data.access_token) throw new Error('Google no dio permiso: ' + res.status);
  cached = { token: data.access_token, expires: now + (Number(data.expires_in) || 3600) };
  return cached.token;
}

// Comprueba al arrancar que la cuenta de servicio sirve (sin mandar nada a nadie).
async function selfTest() {
  if (!account) return 'sin configurar';
  try { await accessToken(); return 'ok'; } catch (e) { return e.message; }
}

/**
 * Manda un aviso de datos (sin notificación: la dibuja la app) de alta prioridad.
 * [ttl]: cuánto lo guarda Firebase si el móvil está apagado (las llamadas caducan
 * enseguida; los mensajes, en días). [to]: la dirección de un móvil o { topic }. Devuelve 'ok', 'gone' (ese móvil ya no existe para Firebase) o 'error'.
 */
async function sendData(to, data, ttl = '45s') {
  if (!account || !to) return 'error';
  try {
    const strings = {};
    for (const [k, v] of Object.entries(data)) strings[k] = String(v);
    const res = await fetch(`https://fcm.googleapis.com/v1/projects/${account.project_id}/messages:send`, {
      method: 'POST',
      headers: { Authorization: 'Bearer ' + (await accessToken()), 'Content-Type': 'application/json' },
      body: JSON.stringify({ message: { ...(to.topic ? { topic: to.topic } : { token: to }), data: strings, android: { priority: 'HIGH', ttl } } }),
    });
    if (res.ok) return 'ok';
    const text = await res.text();
    if (res.status === 404 || /UNREGISTERED|INVALID_ARGUMENT/.test(text)) return 'gone';
    console.warn('[push] FCM respondió', res.status, text.slice(0, 200));
    return 'error';
  } catch (e) {
    console.warn('[push] fallo al enviar:', e.message);
    return 'error';
  }
}

/**
 * El canal propio de cada persona. Este servidor olvida las direcciones de los móviles al
 * reiniciarse, pero Firebase recuerda quién está en cada canal: así se le puede avisar
 * siempre. El nombre sale de la clave de la cuenta y solo se le dice a su dueño, porque
 * quien lo supiera podría apuntarse y leer sus avisos.
 */
function topicFor(id) {
  if (!account) return '';
  return 'u_' + crypto.createHmac('sha256', account.private_key).update('canal:' + id).digest('hex');
}

module.exports = { configured, topicFor, sendData, selfTest };
