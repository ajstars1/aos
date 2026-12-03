// The bridge's own web page: the same reacting GUI as the Android app, for
// trying the cast from a laptop. Uses the browser's speech recognition when
// it has one (Chrome), else the text box. All server text is set with
// textContent, never as HTML.

export const PAGE_HTML = `<!DOCTYPE html>
<html lang="en">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>aos cast</title>
<style>
  :root { --accent: #8a8a8a; --bg: #0e0f12; --fg: #e9e7e2; --dim: #8b8f98; }
  * { box-sizing: border-box; }
  body { margin: 0; min-height: 100vh; background: var(--bg); color: var(--fg);
    font: 16px/1.45 ui-sans-serif, system-ui, -apple-system, "Segoe UI", sans-serif;
    display: flex; flex-direction: column; align-items: center; }
  main { width: min(560px, 100%); padding: 28px 20px 40px; display: flex; flex-direction: column; gap: 22px; flex: 1; }
  header { display: flex; justify-content: space-between; align-items: baseline; }
  h1 { font-size: 15px; letter-spacing: .08em; text-transform: uppercase; margin: 0; color: var(--dim); font-weight: 600; }
  #cast { display: flex; gap: 8px; flex-wrap: wrap; }
  .chip { display: inline-flex; align-items: center; gap: 6px; padding: 5px 11px; border-radius: 999px;
    border: 1px solid #2a2d33; font-size: 13px; color: var(--dim); transition: all .25s; }
  .chip i { width: 8px; height: 8px; border-radius: 50%; background: var(--c); display: inline-block; }
  .chip.on { color: var(--fg); border-color: var(--c); background: color-mix(in srgb, var(--c) 18%, transparent); }
  #stage { display: flex; flex-direction: column; align-items: center; gap: 14px; padding: 18px 0 6px; }
  #orb { width: 148px; height: 148px; border-radius: 50%; border: 0; cursor: pointer; position: relative;
    background: radial-gradient(circle at 35% 30%, color-mix(in srgb, var(--accent) 70%, white), var(--accent) 60%, color-mix(in srgb, var(--accent) 50%, black));
    box-shadow: 0 0 0 0 color-mix(in srgb, var(--accent) 50%, transparent); transition: background .4s, transform .2s; }
  #orb:active { transform: scale(.97); }
  body.listening #orb { animation: pulse 1.1s ease-out infinite; }
  body.thinking #orb { animation: breathe 1.4s ease-in-out infinite; }
  body.speaking #orb { animation: talk .35s ease-in-out infinite alternate; }
  @keyframes pulse { to { box-shadow: 0 0 0 28px transparent; } }
  @keyframes breathe { 50% { transform: scale(.92); filter: brightness(.8); } }
  @keyframes talk { to { transform: scale(1.05); } }
  #state { font-size: 14px; color: var(--dim); min-height: 20px; letter-spacing: .02em; }
  #heard { font-size: 18px; text-align: center; min-height: 26px; color: var(--fg); opacity: .8; }
  #who { display: none; align-items: center; gap: 10px; }
  #who.show { display: flex; }
  #who b { font-size: 20px; }
  #dot { width: 10px; height: 10px; border-radius: 50%; background: var(--accent); display: inline-block; }
  #who span { font-size: 12px; color: var(--dim); border: 1px solid #2a2d33; padding: 2px 8px; border-radius: 6px; }
  #reply { font-size: 19px; line-height: 1.5; min-height: 60px; white-space: pre-wrap; }
  #why { font-size: 12px; color: var(--dim); }
  form { display: flex; gap: 8px; }
  input { flex: 1; background: #16181c; border: 1px solid #2a2d33; color: var(--fg); padding: 11px 13px; border-radius: 10px; font: inherit; }
  button.s { background: #1d2025; color: var(--fg); border: 1px solid #2a2d33; padding: 0 16px; border-radius: 10px; font: inherit; cursor: pointer; }
  #settings { display: none; gap: 8px; flex-direction: column; }
  body.nokey #settings { display: flex; }
  footer { font-size: 12px; color: var(--dim); }
</style>
</head>
<body class="nokey">
<main>
  <header><h1>aos · <span id="flavor">cast</span></h1><a href="#" id="key" style="color:var(--dim);font-size:12px">token</a></header>
  <div id="settings">
    <input id="token" type="password" placeholder="Bridge token (from the bridge's terminal)" autocomplete="off">
    <button class="s" id="save" type="button" style="padding:10px">Save</button>
  </div>
  <div id="cast"></div>
  <div id="stage">
    <button id="orb" aria-label="Tap to talk"></button>
    <div id="state">Tap to talk</div>
    <div id="heard"></div>
  </div>
  <div id="who"><i id="dot"></i><b id="name"></b><span id="tier"></span></div>
  <div id="reply"></div>
  <div id="why"></div>
  <form id="f"><input id="text" placeholder="Or type here" maxlength="1000"><button class="s">Send</button></form>
  <footer id="foot"></footer>
</main>
<script>
const $ = (id) => document.getElementById(id);
let token = localStorage.getItem('aos-voice-token') || '';
let cast = [];
const setState = (s, label) => { document.body.classList.remove('listening','thinking','speaking'); if (s) document.body.classList.add(s); $('state').textContent = label; };
const accent = (c) => document.documentElement.style.setProperty('--accent', c || '#8a8a8a');

async function loadCast() {
  if (!token) return;
  const r = await fetch('/v1/cast', { headers: { authorization: 'Bearer ' + token } });
  if (r.status === 401) { document.body.classList.add('nokey'); setState('', 'Wrong token'); return; }
  document.body.classList.remove('nokey');
  const j = await r.json();
  cast = j.agents; $('flavor').textContent = j.flavor;
  $('cast').replaceChildren(...cast.map((a) => { const c = document.createElement('span'); c.className = 'chip'; c.id = 'chip-' + a.id; c.style.setProperty('--c', a.color); const i = document.createElement('i'); c.append(i, a.name); c.title = a.job; return c; }));
  $('foot').textContent = 'Today: $' + j.budget.spentTodayUsd.toFixed(3) + ' of $' + j.budget.dailyUsd + (j.warnings.length ? ' · ' + j.warnings.join(' · ') : '');
}

function speak(text, voice) {
  if (!('speechSynthesis' in window)) { setState('', 'Tap to talk'); return; }
  const u = new SpeechSynthesisUtterance(text);
  u.lang = voice.locale; u.pitch = voice.pitch; u.rate = voice.rate;
  u.onend = () => setState('', 'Tap to talk');
  setState('speaking', 'Speaking');
  speechSynthesis.cancel(); speechSynthesis.speak(u);
}

async function turn(text) {
  $('heard').textContent = '“' + text + '”';
  $('reply').textContent = ''; $('why').textContent = ''; $('who').classList.remove('show');
  document.querySelectorAll('.chip').forEach((c) => c.classList.remove('on'));
  setState('thinking', 'Thinking');
  const r = await fetch('/v1/turn', { method: 'POST', headers: { authorization: 'Bearer ' + token, 'content-type': 'application/json' }, body: JSON.stringify({ text }) });
  if (!r.ok) { const j = await r.json().catch(() => ({})); setState('', j.message || j.error || ('Error ' + r.status)); return; }
  const reader = r.body.getReader(); const dec = new TextDecoder(); let buf = ''; let agent = null;
  for (;;) {
    const { value, done } = await reader.read(); if (done) break;
    buf += dec.decode(value, { stream: true });
    let n; while ((n = buf.indexOf('\\n')) >= 0) {
      const line = buf.slice(0, n); buf = buf.slice(n + 1); if (!line) continue;
      const m = JSON.parse(line);
      if (m.type === 'route') {
        agent = m.agent; accent(agent.color);
        $('name').textContent = agent.name; $('tier').textContent = m.tier + ' · ' + m.model;
        $('who').classList.add('show'); $('chip-' + agent.id)?.classList.add('on');
        $('why').textContent = m.reasons.join(' · ');
        setState('thinking', agent.name + ' is thinking');
      } else if (m.type === 'reply') {
        $('reply').textContent = m.text;
        $('foot').textContent = 'Today: $' + m.spentTodayUsd.toFixed(3) + (m.ms ? ' · ' + (m.ms / 1000).toFixed(1) + ' s' : '');
        speak(m.text, agent.voice);
      } else if (m.type === 'error') { setState('', m.message); }
    }
  }
}

const SR = window.SpeechRecognition || window.webkitSpeechRecognition;
$('orb').onclick = () => {
  if (!token) { setState('', 'Add the token first'); return; }
  if (!SR) { setState('', 'No speech recognition here: type below'); $('text').focus(); return; }
  speechSynthesis?.cancel();
  const rec = new SR(); rec.lang = 'en-IN'; rec.interimResults = true;
  let final = '';
  rec.onresult = (e) => { let s = ''; for (const r of e.results) { s += r[0].transcript; if (r.isFinal) final = s; } $('heard').textContent = s; };
  rec.onerror = (e) => setState('', 'Mic: ' + e.error);
  rec.onend = () => { if (final.trim()) turn(final.trim()); else if (document.body.classList.contains('listening')) setState('', 'Did not catch that'); };
  setState('listening', 'Listening'); accent(null); rec.start();
};
$('f').onsubmit = (e) => { e.preventDefault(); const t = $('text').value.trim(); if (t && token) { $('text').value = ''; turn(t); } };
$('save').onclick = () => { token = $('token').value.trim(); localStorage.setItem('aos-voice-token', token); loadCast(); };
$('key').onclick = (e) => { e.preventDefault(); document.body.classList.toggle('nokey'); };
loadCast();
</script>
</body>
</html>`
