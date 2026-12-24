// DaniLiv — visualizador. Recebe a tela do celular por WebRTC (P2P).
(() => {
  'use strict';
  const $ = (id) => document.getElementById(id);
  const video = $('video'), overlay = $('overlay'), spinner = $('spinner');
  const overlayTitle = $('overlayTitle'), overlayText = $('overlayText'), retryBtn = $('retryBtn');
  const dot = $('dot'), statusText = $('statusText'), countPill = $('countPill'), audioPill = $('audioPill');
  const soundBtn = $('soundBtn'), muteBtn = $('muteBtn'), volume = $('volume'), fsBtn = $('fsBtn');
  const badgePause = $('badgePause'), stage = $('stage');

  const code = (location.pathname.match(/^\/v\/([^/]+)/) || [])[1] || '';
  const CODE_RE = /^[a-hjkmnp-z2-9]{6,16}$/;

  let ws = null, pc = null, iceServers = null;
  let state = 'connecting'; // connecting | waiting_host | live | paused | full | ended | notfound | invalid
  let paused = false, ended = false, attempts = 0, retryTimer = null, wakeTimer = null;
  let soundOn = false;
  const remote = new MediaStream();

  function setOverlay(show, title, text, opts = {}) {
    overlay.classList.toggle('hidden', !show);
    spinner.classList.toggle('hidden', !opts.spinner);
    retryBtn.classList.toggle('hidden', !opts.retry);
    overlayTitle.textContent = title || '';
    overlayText.textContent = text || '';
  }

  function setStatus(s) {
    state = s;
    dot.className = 'dot';
    const map = {
      waking: ['Aguardando servidor', ''],
      connecting: ['Conectando', ''],
      waiting_host: ['Aguardando quem transmite', ''],
      live: ['Ao vivo', 'live'],
      paused: ['Pausado', 'paused'],
      full: ['Sala cheia', 'ended'],
      ended: ['Encerrada', 'ended'],
      notfound: ['Encerrada', 'ended'],
      invalid: ['Link inválido', 'ended'],
    };
    const [txt, cls] = map[s] || ['', ''];
    statusText.textContent = txt;
    if (cls) dot.classList.add(cls);
    badgePause.classList.toggle('hidden', s !== 'paused');
  }

  function updateAudioPill() {
    const hasAudio = remote.getAudioTracks().length > 0;
    if (!hasAudio) audioPill.textContent = '🔇 sem áudio';
    else if (paused) audioPill.textContent = '🔇 áudio pausado';
    else if (!soundOn || video.muted) audioPill.textContent = '🔇 som desligado';
    else audioPill.textContent = '🔊 com som';
    soundBtn.classList.toggle('hidden', !(hasAudio && (!soundOn || video.muted) && (state === 'live')));
  }

  function clearVideo() {
    // Não deixa o último quadro congelado na tela.
    for (const t of remote.getTracks()) remote.removeTrack(t);
    video.srcObject = null;
  }

  async function loadIce() {
    try {
      const r = await fetch('/api/ice', { cache: 'no-store' });
      const j = await r.json();
      iceServers = j.iceServers;
    } catch {
      iceServers = [{ urls: ['stun:stun.l.google.com:19302'] }];
    }
  }

  // Acorda o Render (plano grátis hiberna) antes de abrir o WebSocket.
  async function wake() {
    setStatus('waking');
    setOverlay(true, 'Aguardando servidor acordar…', 'O servidor gratuito pode levar até um minuto para ligar. Tentando de novo automaticamente.', { spinner: true });
    const start = Date.now();
    while (!ended) {
      try {
        const ctl = new AbortController();
        const t = setTimeout(() => ctl.abort(), 15000);
        const r = await fetch('/healthz', { cache: 'no-store', signal: ctl.signal });
        clearTimeout(t);
        if (r.ok) return true;
      } catch {}
      if (Date.now() - start > 4000) {
        setStatus('waking');
        setOverlay(true, 'Aguardando servidor acordar…', 'O servidor gratuito pode levar até um minuto para ligar. Tentando de novo automaticamente.', { spinner: true });
      }
      await new Promise((res) => setTimeout(res, 2500));
    }
    return false;
  }

  function wsUrl() {
    return (location.protocol === 'https:' ? 'wss://' : 'ws://') + location.host + '/ws';
  }

  async function connect() {
    if (ended) return;
    if (!CODE_RE.test(code.toLowerCase())) {
      ended = true;
      setStatus('invalid');
      setOverlay(true, 'Link inválido', 'Confira se o link foi copiado inteiro.');
      return;
    }
    await wake();
    if (ended) return;
    await loadIce();
    setStatus('connecting');
    setOverlay(true, 'Conectando…', '', { spinner: true });
    try { ws && ws.close(); } catch {}
    ws = new WebSocket(wsUrl());
    ws.onopen = () => { attempts = 0; ws.send(JSON.stringify({ type: 'hello', role: 'viewer', code: code.toLowerCase() })); startPing(); };
    ws.onmessage = (ev) => { let m; try { m = JSON.parse(ev.data); } catch { return; } onMessage(m); };
    ws.onclose = () => {
      stopPing();
      if (ended) return;
      scheduleReconnect();
    };
    ws.onerror = () => {};
  }

  let pingTimer = null;
  function startPing() { stopPing(); pingTimer = setInterval(() => { if (ws && ws.readyState === 1) ws.send(JSON.stringify({ type: 'ping', t: Date.now() })); }, 25000); }
  function stopPing() { if (pingTimer) clearInterval(pingTimer); pingTimer = null; }

  function scheduleReconnect() {
    attempts++;
    closePc();
    setStatus('connecting');
    setOverlay(true, 'Conectando…', 'A conexão caiu. Tentando de novo.', { spinner: true });
    clearTimeout(retryTimer);
    retryTimer = setTimeout(connect, Math.min(1000 * attempts, 6000));
  }

  function closePc() {
    if (pc) { try { pc.close(); } catch {} pc = null; }
    clearVideo();
  }

  function newPc() {
    closePc();
    pc = new RTCPeerConnection({ iceServers: iceServers || [] });
    pc.ontrack = (ev) => {
      remote.addTrack(ev.track);
      video.srcObject = remote;
      video.play().catch(() => {});
      updateAudioPill();
    };
    pc.onicecandidate = (ev) => {
      if (ev.candidate && ws && ws.readyState === 1) {
        ws.send(JSON.stringify({ type: 'signal', data: { kind: 'ice', candidate: ev.candidate.toJSON() } }));
      }
    };
    pc.onconnectionstatechange = () => {
      if (!pc) return;
      if (pc.connectionState === 'connected') showStreaming();
      if (pc.connectionState === 'failed') {
        setOverlay(true, 'Não foi possível conectar o vídeo', 'A rede pode estar bloqueando a conexão direta (comum em algumas redes 4G/5G). Tente outra rede ou Wi-Fi.', { retry: true });
      }
    };
    return pc;
  }

  function showStreaming() {
    if (ended) return;
    if (paused) {
      setStatus('paused');
      setOverlay(false);
    } else {
      setStatus('live');
      setOverlay(false);
    }
    updateAudioPill();
  }

  async function onMessage(m) {
    switch (m.type) {
      case 'joined':
        paused = !!m.paused;
        countPill.textContent = m.count + ' / ' + m.max + ' assistindo';
        if (!m.hostOnline) { setStatus('waiting_host'); setOverlay(true, 'Aguardando quem transmite voltar…', '', { spinner: true }); }
        else { setStatus('connecting'); setOverlay(true, 'Conectando…', '', { spinner: true }); }
        break;
      case 'viewer_count':
        countPill.textContent = m.count + ' / ' + m.max + ' assistindo';
        break;
      case 'signal': {
        const d = m.data || {};
        if (d.kind === 'offer') {
          const p = newPc();
          await p.setRemoteDescription({ type: 'offer', sdp: d.sdp });
          const ans = await p.createAnswer();
          await p.setLocalDescription(ans);
          ws.send(JSON.stringify({ type: 'signal', data: { kind: 'answer', sdp: ans.sdp } }));
        } else if (d.kind === 'ice' && pc && d.candidate) {
          try { await pc.addIceCandidate(d.candidate); } catch {}
        } else if (d.kind === 'closed') {
          closePc();
        }
        break;
      }
      case 'paused':
        paused = true;
        setStatus('paused');
        setOverlay(false);
        updateAudioPill();
        break;
      case 'resumed':
        paused = false;
        if (pc && pc.connectionState === 'connected') showStreaming();
        updateAudioPill();
        break;
      case 'host_away':
        closePc();
        setStatus('waiting_host');
        setOverlay(true, 'Aguardando quem transmite voltar…', 'A conexão de quem transmite caiu por um momento.', { spinner: true });
        break;
      case 'host_back':
        setStatus('connecting');
        setOverlay(true, 'Conectando…', '', { spinner: true });
        break;
      case 'room_full':
        ended = true;
        setStatus('full');
        setOverlay(true, 'Sala cheia', 'O limite de 3 espectadores foi atingido. Tente de novo quando alguém sair.', { retry: true });
        retryBtn.textContent = 'Tentar de novo';
        break;
      case 'room_not_found':
        ended = true;
        setStatus('notfound');
        setOverlay(true, 'Transmissão encerrada', 'Esta transmissão não está ativa. O link pode ter expirado ou o código estar errado. Peça um link novo.', { retry: true });
        retryBtn.textContent = 'Verificar de novo';
        break;
      case 'invalid_code':
        ended = true;
        setStatus('invalid');
        setOverlay(true, 'Link inválido', 'Confira se o link foi copiado inteiro.');
        break;
      case 'stream_ended':
        ended = true;
        closePc();
        setStatus('ended');
        setOverlay(true, 'Transmissão encerrada', 'Quem transmitia encerrou a sala.');
        countPill.textContent = '—';
        updateAudioPill();
        break;
    }
  }

  retryBtn.onclick = () => { ended = false; attempts = 0; retryBtn.textContent = 'Tentar de novo'; connect(); };

  soundBtn.onclick = () => { soundOn = true; video.muted = false; video.play().catch(() => {}); updateAudioPill(); };
  muteBtn.onclick = () => {
    if (video.muted || !soundOn) { soundOn = true; video.muted = false; muteBtn.textContent = 'Mudo'; }
    else { video.muted = true; muteBtn.textContent = 'Ativar som'; }
    video.play().catch(() => {});
    updateAudioPill();
  };
  volume.oninput = () => { video.volume = Number(volume.value); if (video.volume > 0 && soundOn) video.muted = false; updateAudioPill(); };
  fsBtn.onclick = () => {
    const el = stage;
    if (document.fullscreenElement) document.exitFullscreen().catch(() => {});
    else if (el.requestFullscreen) el.requestFullscreen().catch(() => {});
    else if (video.webkitEnterFullscreen) video.webkitEnterFullscreen();
  };
  video.addEventListener('volumechange', updateAudioPill);

  // Estado exposto só para os testes automatizados.
  window.__daniliv = { get state() { return state; }, get paused() { return paused; }, get pc() { return pc; }, video };

  connect();
})();
