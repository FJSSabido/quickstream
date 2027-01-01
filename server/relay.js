'use strict';
// Directos con muchos espectadores y sin invitados. El móvil manda una copia a cada
// espectador; cuando son demasiados, manda una sola a LiveKit y LiveKit la reparte.
//
// Para el móvil, LiveKit es «un espectador más» (RELAY_ID): le hace la misma oferta que a
// cualquiera y por eso no cambia nada de la cámara, la pantalla, la pausa ni YouTube. Este
// módulo hace de intérprete: lleva esa oferta a LiveKit con su protocolo de señalización
// (https://docs.livekit.io/reference/internals/client-protocol/) y devuelve la respuesta.
// El vídeo no pasa por aquí.

const WebSocket = require('ws');
const {
  SignalRequest, SignalResponse, AddTrackRequest, SessionDescription, TrickleRequest, Ping,
  LeaveRequest, TrackType, TrackSource, SignalTarget, VideoLayer, VideoQuality,
} = require('@livekit/protocol');

const RELAY_ID = 'relay';
// Con más espectadores que estos, por LiveKit. 0 lo desactiva.
const RELAY_ABOVE = Math.max(0, Number(process.env.RELAY_ABOVE ?? 4) || 0);
// Tiempo con pocos espectadores antes de volver a la conexión directa, para no ir y venir.
const RELAY_BACK_MS = Number(process.env.RELAY_BACK_MS) || 60000;
const CONNECT_MS = 15000;

// Las pistas que ofrece el móvil: [{ kind: 'audio' | 'video', id }].
function tracksOf(sdp) {
  return String(sdp).split(/\r?\nm=/).slice(1).map((m) => ({
    kind: m.split(' ')[0],
    id: (/^a=msid:\S+ (\S+)/m.exec(m) || [])[1],
  })).filter((t) => t.id && (t.kind === 'audio' || t.kind === 'video'));
}

/**
 * Publica en LiveKit lo que ofrece el móvil en [sdp]. [grant]: { url, token }.
 * Avisa con onAnswer(sdp), onCandidate(c), onReady() y, si se corta, onClose(motivo).
 */
function publish(grant, sdp, { onAnswer, onCandidate, onReady, onClose }) {
  const tracks = tracksOf(sdp);
  const ws = new WebSocket(
    grant.url.replace(/^http/, 'ws').replace(/\/$/, '') + '/rtc?protocol=15&auto_subscribe=0&sdk=js&access_token=' + encodeURIComponent(grant.token),
    { handshakeTimeout: CONNECT_MS });
  ws.binaryType = 'nodebuffer';
  let pinger = null;
  let closed = false;
  let answered = false;
  let ready = false;
  let published = 0;
  let pending = []; // candidatos del móvil que llegan antes de que LiveKit tenga la oferta

  const finish = (why) => {
    if (closed) return;
    closed = true;
    clearInterval(pinger);
    clearTimeout(timer);
    try { ws.close(); } catch { /* ya estaba cerrado */ }
    if (why) onClose(why);
  };
  const timer = setTimeout(() => finish('LiveKit no contesta'), CONNECT_MS);
  const request = (kind, value) => {
    if (ws.readyState === WebSocket.OPEN) ws.send(new SignalRequest({ message: { case: kind, value } }).toBinary());
  };
  const trickle = (c) => request('trickle', new TrickleRequest({
    candidateInit: JSON.stringify({ candidate: c.candidate, sdpMid: c.sdpMid, sdpMLineIndex: c.sdpMLineIndex }),
    target: SignalTarget.PUBLISHER,
  }));

  function joined(join) {
    for (const t of tracks) {
      request('addTrack', new AddTrackRequest(t.kind === 'audio'
        ? { cid: t.id, name: 'sonido', type: TrackType.AUDIO, source: TrackSource.MICROPHONE, stereo: true, disableDtx: true }
        : {
          cid: t.id, name: 'imagen', type: TrackType.VIDEO, source: TrackSource.CAMERA, width: 1280, height: 720,
          layers: [new VideoLayer({ quality: VideoQuality.HIGH, width: 1280, height: 720, bitrate: 1800000 })],
        }));
    }
    request('offer', new SessionDescription({ type: 'offer', sdp }));
    for (const c of pending) trickle(c);
    pending = null;
    pinger = setInterval(() => request('pingReq', new Ping({ timestamp: BigInt(Date.now()) })), (join.pingInterval || 5) * 1000);
  }

  ws.on('message', (raw) => {
    let m;
    try { m = SignalResponse.fromBinary(raw).message; } catch { return; }
    if (m.case === 'join') joined(m.value);
    else if (m.case === 'answer') { answered = true; onAnswer(m.value.sdp); }
    else if (m.case === 'trackPublished') published++;
    else if (m.case === 'trickle' && m.value.target === SignalTarget.PUBLISHER) {
      try { onCandidate(JSON.parse(m.value.candidateInit)); } catch { /* candidato ilegible */ }
    } else if (m.case === 'leave') { finish('LiveKit ha cerrado la sesión'); return; }
    if (answered && published >= tracks.length && !ready) {
      ready = true;
      clearTimeout(timer);
      onReady();
    }
  });
  ws.on('unexpected-response', (_req, res) => finish('LiveKit responde ' + res.statusCode));
  ws.on('error', (e) => finish(e.message));
  ws.on('close', () => finish('se ha cortado la conexión con LiveKit'));

  return {
    candidate(c) { if (!c || !c.candidate) return; if (pending) { if (pending.length < 50) pending.push(c); } else trickle(c); },
    close() { request('leave', new LeaveRequest()); finish(''); },
  };
}

module.exports = { RELAY_ID, RELAY_ABOVE, RELAY_BACK_MS, tracksOf, publish };
