'use strict';
/* Demo console for the order platform. No framework, no build step.
 * - Talks only to /api/* (the gateway, through nginx) and, for the bank switch, /dev/bank/*.
 * - Tokens live in memory only: reloading the page logs you out, and nothing sensitive is written to browser storage.
 * - Everything that comes from the server or the model is inserted as TEXT (never as HTML), so a hostile order name or
 *   model reply cannot inject script.
 */
(() => {
  const $ = (id) => document.getElementById(id);

  function el(tag, attrs, ...kids) {
    const n = document.createElement(tag);
    for (const [k, v] of Object.entries(attrs || {})) {
      if (k === 'class') n.className = v;
      else if (k.startsWith('on')) n.addEventListener(k.slice(2), v);
      else if (v !== false && v != null) n.setAttribute(k, v === true ? '' : v);
    }
    for (const kid of kids.flat()) n.append(kid instanceof Node ? kid : document.createTextNode(String(kid)));
    return n;
  }
  const money = (v) => Number(v).toLocaleString('en-IN', { maximumFractionDigits: 2 });
  const uuid = () => (window.crypto && window.crypto.randomUUID) ? window.crypto.randomUUID() : `${Date.now()}-${Math.random().toString(16).slice(2)}`;

  // ------------------------------------------------------------------ session and API
  const S = { access: null, refresh: null, email: '', roles: [], conv: null, refreshing: null };

  function parseJwt(token) {
    const b64 = token.split('.')[1].replace(/-/g, '+').replace(/_/g, '/');
    return JSON.parse(atob(b64 + '='.repeat((4 - (b64.length % 4)) % 4)));
  }
  function setTokens(t) {
    S.access = t.accessToken; S.refresh = t.refreshToken;
    const claims = parseJwt(t.accessToken);
    S.roles = claims.roles || [];
  }

  async function raw(path, opts = {}) {
    const headers = Object.assign({}, opts.headers || {});
    if (opts.body !== undefined) headers['Content-Type'] = 'application/json';
    if (opts.auth !== false && S.access) headers['Authorization'] = 'Bearer ' + S.access;
    const res = await fetch(path, { method: opts.method || 'GET', headers, body: opts.body !== undefined ? JSON.stringify(opts.body) : undefined });
    const text = await res.text();
    let data = null;
    try { data = text ? JSON.parse(text) : null; } catch (e) { data = text; }
    return { status: res.status, data, headers: res.headers };
  }

  // Refresh tokens are single-use, so several failing requests must share ONE refresh.
  function refreshTokens() {
    if (!S.refreshing) {
      S.refreshing = (async () => {
        const r = await raw('/api/auth/refresh', { method: 'POST', body: { refreshToken: S.refresh }, auth: false });
        if (r.status === 200) { setTokens(r.data); return true; }
        return false;
      })().finally(() => { S.refreshing = null; });
    }
    return S.refreshing;
  }

  async function api(path, opts = {}) {
    let r = await raw(path, opts);
    if (r.status === 401 && opts.auth !== false && S.refresh) {
      if (await refreshTokens()) r = await raw(path, opts);
      else { logout('Your session expired. Please log in again.'); }
    }
    return r;
  }

  let toastTimer = null;
  function toast(text, kind) {
    const t = $('toast');
    t.textContent = text; t.className = kind || ''; t.hidden = false;
    clearTimeout(toastTimer); toastTimer = setTimeout(() => { t.hidden = true; }, 5000);
  }
  const errText = (r) => (r.data && r.data.message) ? `${r.data.message}` : `request failed (${r.status})`;

  // ------------------------------------------------------------------ login / logout
  async function login(email, password) {
    const r = await raw('/api/auth/login', { method: 'POST', body: { email, password, clientId: 'ecommerce' }, auth: false });
    if (r.status === 429) return $('loginMsg').textContent = 'Too many attempts from this address. Wait a few seconds and try again.';
    if (r.status !== 200) return $('loginMsg').textContent = 'Wrong email or password.';
    setTokens(r.data); S.email = email; S.conv = null;
    $('loginMsg').textContent = '';
    $('login').hidden = true; $('app').hidden = false; $('session').hidden = false;
    $('who').textContent = `${email} (${S.roles.join(', ') || 'no roles'})`;
    $('adminTab').hidden = !S.roles.includes('ADMIN');
    showTab('orders');
    loadProducts(); loadOrders();
  }

  function logout(message) {
    S.access = S.refresh = null; S.roles = []; S.conv = null;
    $('app').hidden = true; $('session').hidden = true; $('login').hidden = false;
    $('chat').replaceChildren(); $('detail').hidden = true;
    $('loginMsg').textContent = message || '';
  }

  // ------------------------------------------------------------------ tabs
  function showTab(name) {
    for (const b of document.querySelectorAll('#tabs button')) b.classList.toggle('active', b.dataset.tab === name);
    for (const t of document.querySelectorAll('.tab')) t.hidden = t.id !== 'tab-' + name;
    if (name === 'admin') loadApprovals();
  }

  // ------------------------------------------------------------------ orders
  async function loadProducts() {
    const r = await raw('/api/products', { auth: false });
    const body = $('products').tBodies[0]; body.replaceChildren();
    if (r.status !== 200) return body.append(el('tr', {}, el('td', { colspan: 5 }, `Could not load products: ${errText(r)}`)));
    for (const p of r.data) {
      const qty = el('input', { type: 'number', min: 1, max: 20, value: 1, class: 'qty', 'aria-label': 'quantity of ' + p.name });
      body.append(el('tr', {}, el('td', {}, p.id), el('td', {}, p.name), el('td', { class: 'num' }, money(p.price)), el('td', {}, qty),
        el('td', {}, el('button', { onclick: () => placeOrder(p, Number(qty.value) || 1) }, 'Order'))));
    }
  }

  async function placeOrder(p, quantity) {
    const r = await api('/api/orders', { method: 'POST', headers: { 'Idempotency-Key': uuid() }, body: { items: [{ productId: p.id, quantity }] } });
    if (r.status === 201) toast(`Order ${r.data.id} confirmed (₹${money(r.data.total)})`, 'good');
    else if (r.status === 409) toast(`Order failed: ${r.data.failureReason || 'unknown reason'}. Nothing was kept.`, 'bad');
    else if (r.status === 202) toast(`Order ${r.data.id} is still being sorted out (${r.data.status}). It will settle by itself.`);
    else if (r.status === 429) toast('Slow down: rate limit reached (429).', 'bad');
    else toast(errText(r), 'bad');
    loadOrders();
  }

  const badge = (status) => el('span', { class: `badge s-${status}` }, status);

  async function loadOrders() {
    const r = await api('/api/orders');
    const body = $('orders').tBodies[0]; body.replaceChildren();
    if (r.status !== 200) return body.append(el('tr', {}, el('td', { colspan: 4 }, `Could not load orders: ${errText(r)}`)));
    if (!r.data.length) return body.append(el('tr', {}, el('td', { colspan: 4, class: 'muted' }, 'No orders yet. Order something above.')));
    for (const o of r.data.slice(0, 15)) {                 // the API already returns the newest first
      const actions = el('td', { class: 'actions' }, el('button', { class: 'ghost', onclick: () => showDetail(o.id) }, 'Details'));
      if (o.status === 'CONFIRMED') actions.append(el('button', { class: 'ghost', onclick: () => cancelOrder(o.id) }, 'Cancel'));
      if (o.status === 'DELIVERED') actions.append(el('button', { class: 'ghost', onclick: () => refundOrder(o) }, 'Refund'));
      body.append(el('tr', {}, el('td', {}, o.id), el('td', {}, badge(o.status)), el('td', { class: 'num' }, money(o.total)), actions));
    }
  }

  async function showDetail(id) {
    const r = await api('/api/orders/' + encodeURIComponent(id));
    const box = $('detail'); box.replaceChildren();
    if (r.status !== 200) { box.append(errText(r)); box.hidden = false; return; }
    const o = r.data;
    box.append(el('div', {}, el('b', {}, o.id), ' · ', badge(o.status), o.failureReason ? ` · reason: ${o.failureReason}` : ''),
      el('div', { class: 'muted' }, 'What the order saga did, step by step:'),
      el('ol', {}, (o.saga || []).map((s) => el('li', {}, `${s.step}: ${s.outcome}${s.detail ? ' (' + s.detail + ')' : ''}`))));
    box.hidden = false;
  }

  async function cancelOrder(id) {
    const r = await api(`/api/orders/${encodeURIComponent(id)}/cancel`, { method: 'POST' });
    toast(r.status === 200 ? `Order ${id} cancelled; the refund is on its way.` : errText(r), r.status === 200 ? 'good' : 'bad');
    loadOrders();
  }

  async function refundOrder(o) {
    const answer = window.prompt(`Refund how much (₹)? The order total is ${money(o.total)}.`, String(o.total));
    if (answer === null) return;
    const amount = Number(answer);
    if (!(amount > 0)) return toast('Enter an amount above zero.', 'bad');
    const r = await api(`/api/orders/${encodeURIComponent(o.id)}/refunds`, { method: 'POST', headers: { 'Idempotency-Key': uuid() }, body: { amount, reason: 'requested in the console' } });
    toast(r.status === 200 ? `Refunded ₹${money(r.data.refunded)}.` : errText(r), r.status === 200 ? 'good' : 'bad');
    loadOrders();
  }

  const BANK = { healthy: { latencyMs: 20 }, decline: { latencyMs: 20, declineRate: 1.0 }, down: { latencyMs: 20, down: true } };
  async function setBank(mode) {
    const r = await raw('/dev/bank/chaos', { method: 'POST', body: BANK[mode], auth: false });
    $('bankMsg').textContent = r.status === 200 || r.status === 204 ? `Bank is now: ${mode}` : `Could not change the bank (${r.status})`;
  }

  // ------------------------------------------------------------------ support agent
  const EXAMPLES = ['How long do I have to return something?', 'Cancel my order', 'Can I cancel after it ships?', 'Refund ₹12,000 for order ord-1234'];

  function addMessage(kind, text) { const m = el('div', { class: `msg ${kind}` }, text); $('chat').append(m); $('chat').scrollTop = $('chat').scrollHeight; return m; }

  async function sendChat(text) {
    if (!text.trim()) return;
    addMessage('user', text); $('chatInput').value = ''; $('chatSend').disabled = true;
    const thinking = addMessage('bot', 'Thinking…');
    const r = await api('/api/agent/chat', { method: 'POST', body: { conversationId: S.conv, message: text, dryRun: $('dryRun').checked } });
    thinking.remove(); $('chatSend').disabled = false;
    if (r.status !== 200) { addMessage('bot', r.status === 429 ? 'Slow down: rate limit reached (429).' : errText(r)); return; }
    S.conv = r.data.conversationId;
    addMessage('bot', r.data.reply);
    if (r.data.steps && r.data.steps.length) {
      $('chat').append(el('div', { class: 'chips' }, r.data.steps.map((s) => el('span', { class: 'chip', title: s.message || '' }, `${s.tool} → `, el('b', { class: `s-${s.decision}` }, s.decision)))));
    }
    $('chat').append(el('div', { class: 'meta' }, `answered by ${r.data.model}${r.data.dryRun ? ' · dry run' : ''}${r.data.stepLimitReached ? ' · stopped at the step limit' : ''}`));
    $('chat').scrollTop = $('chat').scrollHeight;
    loadOrders();
  }

  // ------------------------------------------------------------------ admin
  async function loadApprovals() {
    const r = await api('/api/agent/approvals?status=' + encodeURIComponent($('apprStatus').value));
    const body = $('approvals').tBodies[0]; body.replaceChildren();
    if (r.status !== 200) return body.append(el('tr', {}, el('td', { colspan: 6 }, `Could not load: ${errText(r)}`)));
    if (!r.data.length) return body.append(el('tr', {}, el('td', { colspan: 6, class: 'muted' }, 'Nothing here.')));
    for (const a of r.data) {
      const cell = el('td', { class: 'actions' });
      if (a.status === 'PENDING') cell.append(el('button', { onclick: () => decide(a.id, 'approve') }, 'Approve'), el('button', { class: 'ghost', onclick: () => decide(a.id, 'reject') }, 'Reject'));
      body.append(el('tr', {}, el('td', {}, a.id), el('td', {}, a.orderId), el('td', { class: 'num' }, money(a.amount)), el('td', {}, a.reason || ''), el('td', {}, badge(a.status)), cell));
    }
  }
  async function decide(id, action) {
    const r = await api(`/api/agent/approvals/${encodeURIComponent(id)}/${action}`, { method: 'POST' });
    toast(r.status === 200 ? `Request ${id}: ${r.data.status}` : errText(r), r.status === 200 ? 'good' : 'bad');
    loadApprovals();
  }
  async function lifecycle(kind) {
    const id = $('lcOrder').value.trim();
    if (!id) return $('lcMsg').textContent = 'Enter an order id first.';
    const path = kind === 'ship' ? `/api/admin/orders/${encodeURIComponent(id)}/ship` : `/api/admin/orders/${encodeURIComponent(id)}/deliver?daysAgo=${encodeURIComponent($('lcDays').value || 0)}`;
    const r = await api(path, { method: 'POST' });
    $('lcMsg').textContent = r.status === 200 ? `${id} is now ${r.data.status}` : errText(r);
  }

  // ------------------------------------------------------------------ rate-limit demos
  async function burst(n, makeRequest) {
    const results = await Promise.all(Array.from({ length: n }, () => makeRequest().then((r) => r.status).catch(() => 0)));
    const count = {}; for (const s of results) count[s] = (count[s] || 0) + 1;
    return Object.entries(count).sort().map(([s, c]) => `${c} × ${s}`).join(', ');
  }
  async function hammerUser() {
    $('userOut').textContent = 'sending…';
    $('userOut').textContent = await burst(80, () => raw('/api/orders'));
  }
  async function hammerLogin() {
    $('loginOut').textContent = 'sending…';
    $('loginOut').textContent = await burst(25, () => raw('/api/auth/login', { method: 'POST', auth: false, body: { email: S.email || 'alice@shop.test', password: 'definitely-wrong', clientId: 'ecommerce' } }));
  }

  // ------------------------------------------------------------------ wiring
  $('loginForm').addEventListener('submit', (e) => { e.preventDefault(); login($('email').value, $('password').value); });
  $('logout').addEventListener('click', async () => { if (S.refresh) await raw('/api/auth/logout', { method: 'POST', body: { refreshToken: S.refresh }, auth: false }).catch(() => {}); logout(''); });
  for (const b of document.querySelectorAll('#tabs button')) b.addEventListener('click', () => showTab(b.dataset.tab));
  for (const b of document.querySelectorAll('[data-bank]')) b.addEventListener('click', () => setBank(b.dataset.bank));
  $('reloadOrders').addEventListener('click', loadOrders);
  $('chatForm').addEventListener('submit', (e) => { e.preventDefault(); sendChat($('chatInput').value); });
  $('newConv').addEventListener('click', () => { S.conv = null; $('chat').replaceChildren(); });
  for (const text of EXAMPLES) $('examples').append(el('button', { class: 'ghost', type: 'button', onclick: () => sendChat(text) }, text));
  $('reloadAppr').addEventListener('click', loadApprovals); $('apprStatus').addEventListener('change', loadApprovals);
  for (const b of document.querySelectorAll('[data-lc]')) b.addEventListener('click', () => lifecycle(b.dataset.lc));
  $('hammerUser').addEventListener('click', hammerUser); $('hammerLogin').addEventListener('click', hammerLogin);
})();
