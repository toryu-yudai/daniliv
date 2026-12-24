// DaniLiv — servidor de sinalização + visualizador web.
// Node.js nativo (http) + ws. As salas vivem só na memória: nada é gravado em disco.
'use strict';
const http = require('node:http');
const fs = require('node:fs');
const path = require('node:path');
const crypto = require('node:crypto');
const { WebSocketServer } = require('ws');

const PUBLIC = path.join(__dirname, 'public');
const MAX_VIEWERS = 3;
// Alfabeto sem caracteres ambíguos (0/o, 1/l/i).
const CODE_RE = /^[a-hjkmnp-z2-9]{6,16}$/;
// Se o host cair (troca de rede, app em segundo plano), a sala fica reservada por este tempo
// para ele voltar com o mesmo hostSecret. Depois disso a sala é encerrada.
const HOST_GRACE_MS = Number(process.env.HOST_GRACE_MS || 60000);

const ICE_SERVERS = [
  { urls: ['stun:stun.l.google.com:19302', 'stun:stun1.l.google.com:19302'] },
  { urls: ['stun:stun.cloudflare.com:3478'] },
];
// Opcional: TURN configurado só por variáveis de ambiente do servidor (credenciais nunca ficam no código).
// Sem essas variáveis (caso atual em produção), só STUN é usado.
if (process.env.TURN_URLS) {
  ICE_SERVERS.push({
    urls: process.env.TURN_URLS.split(',').map((s) => s.trim()).filter(Boolean),
    username: process.env.TURN_USERNAME || '',
    credential: process.env.TURN_CREDENTIAL || '',
  });
}

/** @type {Map<string, Room>} */
const rooms = new Map();

const MIME = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
  '.ico': 'image/x-icon',
  '.json': 'application/json; charset=utf-8',
  '.webmanifest': 'application/manifest+json',
};

function send(res, status, body, type = 'text/plain; charset=utf-8', extra = {}) {
  res.writeHead(status, {
    'Content-Type': type,
    'Cache-Control': 'no-store',
    'X-Content-Type-Options': 'nosniff',
    'Referrer-Policy': 'no-referrer',
    'X-Robots-Tag': 'noindex, nofollow',
    ...extra,
  });
  res.end(body);
}

function serveFile(res, name) {
  const file = path.join(PUBLIC, name);
  fs.readFile(file, (err, data) => {
    if (err) return send(res, 404, 'Não encontrado');
    send(res, 200, data, MIME[path.extname(file)] || 'application/octet-stream');
  });
}

const server = http.createServer((req, res) => {
  const url = new URL(req.url, 'http://x');
  const p = url.pathname;
  if (req.method !== 'GET' && req.method !== 'HEAD') return send(res, 405, 'Método não permitido');
  if (p === '/healthz') return send(res, 200, JSON.stringify({ ok: true }), MIME['.json']);
  if (p === '/api/ice') return send(res, 200, JSON.stringify({ iceServers: ICE_SERVERS, turn: ICE_SERVERS.some((s) => [].concat(s.urls).some((u) => u.startsWith('turn'))) }), MIME['.json']);
  if (p === '/' || p === '/index.html') return serveFile(res, 'index.html');
  if (p === '/viewer.js') return serveFile(res, 'viewer.js');
  if (p === '/style.css') return serveFile(res, 'style.css');
  if (p === '/favicon.svg') return serveFile(res, 'favicon.svg');
  const m = p.match(/^\/v\/([^/]+)\/?$/);
  if (m) {
    // A página é a mesma para qualquer código; quem valida o código é a sinalização.
    return serveFile(res, 'viewer.html');
  }
  return send(res, 404, 'Não encontrado');
});

// ---------- Sinalização ----------
const wss = new WebSocketServer({ noServer: true, maxPayload: 256 * 1024 });

server.on('upgrade', (req, socket, head) => {
  const url = new URL(req.url, 'http://x');
  if (url.pathname !== '/ws') {
    socket.write('HTTP/1.1 404 Not Found\r\n\r\n');
    socket.destroy();
    return;
  }
  wss.handleUpgrade(req, socket, head, (ws) => wss.emit('connection', ws, req));
});

function jsend(ws, obj) {
  if (process.env.TRACE) console.log('->', ws && ws.role, ws && (ws.viewerId || ''), JSON.stringify(obj).slice(0, 400));
  if (ws && ws.readyState === ws.OPEN) ws.send(JSON.stringify(obj));
}

function safeEqual(a, b) {
  const ba = Buffer.from(String(a));
  const bb = Buffer.from(String(b));
  return ba.length === bb.length && crypto.timingSafeEqual(ba, bb);
}

function viewerCount(room) {
  return room.viewers.size;
}

function broadcastViewers(room) {
  const n = viewerCount(room);
  jsend(room.host, { type: 'viewer_count', count: n, max: MAX_VIEWERS });
  for (const v of room.viewers.values()) jsend(v.ws, { type: 'viewer_count', count: n, max: MAX_VIEWERS });
}

function closeRoom(room, reason) {
  if (room.graceTimer) clearTimeout(room.graceTimer);
  rooms.delete(room.code);
  for (const v of room.viewers.values()) {
    jsend(v.ws, { type: 'stream_ended', reason });
    try { v.ws.close(4000, 'ended'); } catch {}
  }
  room.viewers.clear();
  if (room.host) {
    jsend(room.host, { type: 'stream_ended', reason });
    try { room.host.close(4000, 'ended'); } catch {}
  }
  room.host = null;
}

wss.on('connection', (ws) => {
  ws.isAlive = true;
  ws.role = null;
  ws.on('pong', () => { ws.isAlive = true; });

  // Quem não se identificar em 15 s é desconectado.
  const helloTimer = setTimeout(() => { if (!ws.role) ws.close(4001, 'hello timeout'); }, 15000);

  ws.on('message', (raw) => {
    let msg;
    try { msg = JSON.parse(raw.toString()); } catch { return jsend(ws, { type: 'error', error: 'json_invalido' }); }
    if (process.env.TRACE) console.log('<-', ws.role, ws.viewerId || '', JSON.stringify(msg).slice(0, 400));
    if (!msg || typeof msg.type !== 'string') return;

    if (msg.type === 'ping') { ws.isAlive = true; return jsend(ws, { type: 'pong', t: msg.t }); }

    if (msg.type === 'hello') {
      if (ws.role) return jsend(ws, { type: 'error', error: 'ja_identificado' });
      const code = typeof msg.code === 'string' ? msg.code.toLowerCase() : '';
      if (!CODE_RE.test(code)) {
        jsend(ws, { type: 'invalid_code' });
        return ws.close(4002, 'invalid code');
      }
      clearTimeout(helloTimer);

      if (msg.role === 'host') {
        const secret = typeof msg.hostSecret === 'string' ? msg.hostSecret : '';
        if (secret.length < 16 || secret.length > 128) {
          jsend(ws, { type: 'error', error: 'host_secret_invalido' });
          return ws.close(4003, 'bad secret');
        }
        let room = rooms.get(code);
        if (room) {
          if (!safeEqual(room.hostSecret, secret)) {
            // Um espectador (ou qualquer outra pessoa) não pode tomar o lugar do host.
            jsend(ws, { type: 'error', error: 'sala_em_uso' });
            return ws.close(4004, 'room in use');
          }
          // Host voltando (reconexão) com o mesmo segredo.
          if (room.graceTimer) { clearTimeout(room.graceTimer); room.graceTimer = null; }
          if (room.host && room.host !== ws) { try { room.host.close(4005, 'replaced'); } catch {} }
          room.host = ws;
          ws.role = 'host';
          ws.room = room;
          jsend(ws, {
            type: 'hosted', code, resumed: true, paused: room.paused,
            viewers: [...room.viewers.keys()], max: MAX_VIEWERS,
          });
          for (const v of room.viewers.values()) jsend(v.ws, { type: 'host_back' });
          broadcastViewers(room);
          return;
        }
        room = { code, hostSecret: secret, host: ws, viewers: new Map(), paused: false, graceTimer: null, seq: 0 };
        rooms.set(code, room);
        ws.role = 'host';
        ws.room = room;
        jsend(ws, { type: 'hosted', code, resumed: false, paused: false, viewers: [], max: MAX_VIEWERS });
        return;
      }

      if (msg.role === 'viewer') {
        const room = rooms.get(code);
        if (!room) {
          jsend(ws, { type: 'room_not_found' });
          return ws.close(4006, 'not found');
        }
        if (room.viewers.size >= MAX_VIEWERS) {
          jsend(ws, { type: 'room_full', max: MAX_VIEWERS });
          return ws.close(4007, 'full');
        }
        const id = 'v' + (++room.seq) + '-' + crypto.randomBytes(3).toString('hex');
        room.viewers.set(id, { ws });
        ws.role = 'viewer';
        ws.room = room;
        ws.viewerId = id;
        jsend(ws, {
          type: 'joined', viewerId: id, paused: room.paused, hostOnline: !!room.host,
          count: room.viewers.size, max: MAX_VIEWERS,
        });
        jsend(room.host, { type: 'viewer_joined', viewerId: id });
        broadcastViewers(room);
        return;
      }
      jsend(ws, { type: 'error', error: 'papel_invalido' });
      return ws.close(4008, 'bad role');
    }

    const room = ws.room;
    if (!room) return;

    if (ws.role === 'host') {
      if (msg.type === 'signal') {
        const v = room.viewers.get(msg.to);
        if (v) jsend(v.ws, { type: 'signal', from: 'host', data: msg.data });
        return;
      }
      if (msg.type === 'pause' || msg.type === 'resume') {
        room.paused = msg.type === 'pause';
        for (const v of room.viewers.values()) jsend(v.ws, { type: room.paused ? 'paused' : 'resumed' });
        return;
      }
      if (msg.type === 'kick') {
        const v = room.viewers.get(msg.viewerId);
        if (v) {
          jsend(v.ws, { type: 'signal', from: 'host', data: { kind: 'closed' } });
          room.viewers.delete(msg.viewerId);
          broadcastViewers(room);
        }
        return;
      }
      if (msg.type === 'end') {
        closeRoom(room, 'host_ended');
        return;
      }
      return;
    }

    if (ws.role === 'viewer') {
      if (msg.type === 'signal') {
        jsend(room.host, { type: 'signal', from: ws.viewerId, data: msg.data });
      }
    }
  });

  ws.on('close', () => {
    clearTimeout(helloTimer);
    const room = ws.room;
    if (!room) return;
    if (ws.role === 'host' && room.host === ws) {
      room.host = null;
      for (const v of room.viewers.values()) jsend(v.ws, { type: 'host_away' });
      room.graceTimer = setTimeout(() => closeRoom(room, 'host_disconnected'), HOST_GRACE_MS);
      return;
    }
    if (ws.role === 'viewer' && room.viewers.get(ws.viewerId)?.ws === ws) {
      room.viewers.delete(ws.viewerId);
      jsend(room.host, { type: 'viewer_left', viewerId: ws.viewerId });
      broadcastViewers(room);
    }
  });
});

// Ping/pong do protocolo WebSocket: derruba conexões mortas.
const heartbeat = setInterval(() => {
  for (const ws of wss.clients) {
    if (ws.isAlive === false) { ws.terminate(); continue; }
    ws.isAlive = false;
    try { ws.ping(); } catch {}
  }
}, 30000);
heartbeat.unref();

const PORT = Number(process.env.PORT || 10000);
if (require.main === module) {
  server.listen(PORT, '0.0.0.0', () => console.log('DaniLiv ouvindo na porta ' + PORT));
}

module.exports = { server, rooms, MAX_VIEWERS, closeAll: () => { for (const r of [...rooms.values()]) closeRoom(r, 'shutdown'); clearInterval(heartbeat); wss.close(); } };
