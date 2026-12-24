// Testes da sinalização do DaniLiv (node --test).
'use strict';
const { test, before, after } = require('node:test');
const assert = require('node:assert');
const WebSocket = require('ws');
process.env.HOST_GRACE_MS = '800';
const { server, closeAll } = require('../server.js');

let base, port;
before(async () => {
  await new Promise((r) => server.listen(0, '127.0.0.1', r));
  port = server.address().port;
  base = 'http://127.0.0.1:' + port;
});
after(() => { closeAll(); server.close(); });

function client() {
  const ws = new WebSocket('ws://127.0.0.1:' + port + '/ws');
  ws.q = [];
  ws.waiters = [];
  ws.on('message', (d) => {
    const m = JSON.parse(d.toString());
    const i = ws.waiters.findIndex((w) => w.pred(m));
    if (i >= 0) { const w = ws.waiters.splice(i, 1)[0]; clearTimeout(w.t); w.res(m); }
    else ws.q.push(m);
  });
  ws.next = (pred, ms = 2000) => new Promise((res, rej) => {
    const p = typeof pred === 'string' ? (m) => m.type === pred : pred;
    const i = ws.q.findIndex(p);
    if (i >= 0) return res(ws.q.splice(i, 1)[0]);
    const t = setTimeout(() => rej(new Error('timeout esperando mensagem')), ms);
    ws.waiters.push({ pred: p, res, t });
  });
  ws.closed = new Promise((res) => ws.on('close', (c) => res(c)));
  return new Promise((res) => ws.on('open', () => res(ws)));
}
const send = (ws, o) => ws.send(JSON.stringify(o));
let n = 0;
const newCode = () => 'sa' + 'bcdefghjkmnpqrstuvwxyz'[(++n)-1] + 'xyz'.slice(0, 2) + 'km';
const SECRET = 'segredo-do-host-1234567890';

async function host(code) {
  const h = await client();
  send(h, { type: 'hello', role: 'host', code, hostSecret: SECRET });
  await h.next('hosted');
  return h;
}
async function viewer(code) {
  const v = await client();
  send(v, { type: 'hello', role: 'viewer', code });
  return v;
}

test('rotas HTTP', async () => {
  let r = await fetch(base + '/healthz');
  assert.equal(r.status, 200);
  assert.deepEqual(await r.json(), { ok: true });
  r = await fetch(base + '/');
  assert.equal(r.status, 200);
  assert.match(await r.text(), /DaniLiv/);
  r = await fetch(base + '/v/abcd2345km');
  assert.equal(r.status, 200);
  assert.match(await r.text(), /viewer\.js/);
  r = await fetch(base + '/api/ice');
  const ice = await r.json();
  assert.ok(ice.iceServers.length >= 1);
  assert.equal(ice.turn, false);
  r = await fetch(base + '/nao-existe');
  assert.equal(r.status, 404);
});

test('criação da sa e entrada de espectador', async () => {
  const code = newCode();
  const h = await host(code);
  const v = await viewer(code);
  const j = await v.next('joined');
  assert.equal(j.count, 1);
  assert.equal(j.max, 3);
  const vj = await h.next('viewer_joined');
  assert.equal(vj.viewerId, j.viewerId);
  const c = await h.next('viewer_count');
  assert.equal(c.count, 1);
  h.close(); v.close();
});

test('repasse de offer/answer/ICE entre host e espectador', async () => {
  const code = newCode();
  const h = await host(code);
  const v = await viewer(code);
  const j = await v.next('joined');
  await h.next('viewer_joined');
  send(h, { type: 'signal', to: j.viewerId, data: { kind: 'offer', sdp: 'OFFER' } });
  let m = await v.next('signal');
  assert.equal(m.data.sdp, 'OFFER');
  send(v, { type: 'signal', data: { kind: 'answer', sdp: 'ANSWER' } });
  m = await h.next('signal');
  assert.equal(m.from, j.viewerId);
  assert.equal(m.data.sdp, 'ANSWER');
  send(v, { type: 'signal', data: { kind: 'ice', candidate: { candidate: 'c1' } } });
  m = await h.next('signal');
  assert.equal(m.data.candidate.candidate, 'c1');
  h.close(); v.close();
});

test('limite de 3 espectadores: o 4º recebe room_full; vaga liberada aceita outro', async () => {
  const code = newCode();
  const h = await host(code);
  const vs = [];
  for (let i = 0; i < 3; i++) { const v = await viewer(code); await v.next('joined'); vs.push(v); }
  const v4 = await viewer(code);
  const full = await v4.next('room_full');
  assert.equal(full.max, 3);
  vs[0].close();
  await h.next('viewer_left');
  const v5 = await viewer(code);
  const j = await v5.next('joined');
  assert.equal(j.count, 3);
  h.close(); vs.forEach((v) => v.close()); v5.close();
});

test('pausa e retomada chegam aos espectadores e a quem entra depois', async () => {
  const code = newCode();
  const h = await host(code);
  const v = await viewer(code);
  await v.next('joined');
  send(h, { type: 'pause' });
  await v.next('paused');
  const v2 = await viewer(code);
  const j = await v2.next('joined');
  assert.equal(j.paused, true);
  send(h, { type: 'resume' });
  await v.next('resumed');
  await v2.next('resumed');
  h.close(); v.close(); v2.close();
});

test('espectador não consegue pausar nem encerrar a sa', async () => {
  const code = newCode();
  const h = await host(code);
  const v = await viewer(code);
  await v.next('joined');
  const v2 = await viewer(code);
  await v2.next('joined');
  send(v, { type: 'pause' });
  send(v, { type: 'end' });
  await assert.rejects(v2.next('paused', 300));
  const v3 = await viewer(code);
  await v3.next('joined');
  h.close(); [v, v2, v3].forEach((x) => x.close());
});

test('encerramento pelo host avisa os espectadores', async () => {
  const code = newCode();
  const h = await host(code);
  const v = await viewer(code);
  await v.next('joined');
  send(h, { type: 'end' });
  const e = await v.next('stream_ended');
  assert.equal(e.reason, 'host_ended');
  const v2 = await viewer(code);
  await v2.next('room_not_found');
});

test('queda do host: espectadores são avisados e a sa fecha após a tolerância', async () => {
  const code = newCode();
  const h = await host(code);
  const v = await viewer(code);
  await v.next('joined');
  h.close();
  await v.next('host_away');
  const e = await v.next('stream_ended', 3000);
  assert.equal(e.reason, 'host_disconnected');
});

test('host volta dentro da tolerância com o mesmo segredo', async () => {
  const code = newCode();
  const h = await host(code);
  const v = await viewer(code);
  await v.next('joined');
  h.close();
  await v.next('host_away');
  const h2 = await client();
  send(h2, { type: 'hello', role: 'host', code, hostSecret: SECRET });
  const m = await h2.next('hosted');
  assert.equal(m.resumed, true);
  assert.equal(m.viewers.length, 1);
  await v.next('host_back');
  h2.close(); v.close();
});

test('outro host não toma a sa (hostSecret diferente)', async () => {
  const code = newCode();
  const h = await host(code);
  const x = await client();
  send(x, { type: 'hello', role: 'host', code, hostSecret: 'outro-segredo-abcdefghijk' });
  const e = await x.next('error');
  assert.equal(e.error, 'sala_em_uso');
  // Espectador tentando virar host também falha.
  const y = await client();
  send(y, { type: 'hello', role: 'host', code, hostSecret: code + code + code });
  assert.equal((await y.next('error')).error, 'sala_em_uso');
  h.close();
});

test('código inexistente e código inválido', async () => {
  const v = await viewer('ausente2345');
  await v.next('room_not_found');
  const v2 = await viewer('ab!');
  await v2.next('invalid_code');
  const v3 = await viewer('0000oooo');
  await v3.next('invalid_code');
});

test('ping/pong (JSON e protocolo)', async () => {
  const c = await client();
  send(c, { type: 'ping', t: 42 });
  const p = await c.next('pong');
  assert.equal(p.t, 42);
  const pong = new Promise((r) => c.on('pong', r));
  c.ping();
  await pong;
  c.close();
});
