'use strict';
/* Bulwark demo console. No framework, no build step.
 * - Talks only to /api/* (the gateway, through nginx) and, for the bank switch, /dev/bank/*.
 * - Tokens live in memory only: reloading the page logs you out, and nothing sensitive is written to browser storage.
 * - Everything that comes from the server or the model is inserted as TEXT (never as HTML), so a hostile product name or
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
    for (const kid of kids.flat(Infinity)) if (kid != null && kid !== false) n.append(kid instanceof Node ? kid : document.createTextNode(String(kid)));
    return n;
  }
  const money = (v) => '₹' + Number(v).toLocaleString('en-IN', { maximumFractionDigits: 2 });
  const uuid = () => (window.crypto && window.crypto.randomUUID) ? window.crypto.randomUUID() : `${Date.now()}-${Math.random().toString(16).slice(2)}`;
  const natural = (a, b) => String(a).localeCompare(String(b), 'en', { numeric: true });   // p-2 before p-10
  const ago = (iso) => {
    if (!iso) return '';
    const s = Math.max(0, (Date.now() - new Date(iso).getTime()) / 1000);
    if (s < 60) return 'just now'; if (s < 3600) return `${Math.floor(s / 60)} min ago`;
    if (s < 86400) return `${Math.floor(s / 3600)} h ago`; return `${Math.floor(s / 86400)} d ago`;
  };

  // ------------------------------------------------------------------ session and API
  const S = { access: null, refresh: null, email: '', roles: [], conv: null, refreshing: null,
              products: [], byId: new Map(), stock: new Map(), cart: new Map(), checkoutKey: null, placing: false,
              category: 'all', openDetail: null, turns: [], selectedTurn: -1 };

  function parseJwt(token) {
    const b64 = token.split('.')[1].replace(/-/g, '+').replace(/_/g, '/');
    return JSON.parse(atob(b64 + '='.repeat((4 - (b64.length % 4)) % 4)));
  }
  function setTokens(t) {
    S.access = t.accessToken; S.refresh = t.refreshToken;
    S.roles = parseJwt(t.accessToken).roles || [];
  }

  async function raw(path, opts = {}) {
    const headers = Object.assign({}, opts.headers || {});
    if (opts.body !== undefined) headers['Content-Type'] = 'application/json';
    if (opts.auth !== false && S.access) headers['Authorization'] = 'Bearer ' + S.access;
    let res;
    try { res = await fetch(path, { method: opts.method || 'GET', headers, body: opts.body !== undefined ? JSON.stringify(opts.body) : undefined }); }
    catch (e) { return { status: 0, data: { message: 'network error: the server could not be reached' } }; }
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
      else logout('Your session expired. Please log in again.');
    }
    return r;
  }

  // Good news fades; bad news stays until dismissed, so it cannot be missed.
  let toastTimer = null;
  function toast(text, kind) {
    $('toastText').textContent = text; $('toast').className = kind || ''; $('toast').hidden = false;
    clearTimeout(toastTimer);
    if (kind !== 'bad') toastTimer = setTimeout(() => { $('toast').hidden = true; }, 5000);
  }
  const errText = (r) => (r.data && r.data.message) ? `${r.data.message}` : `request failed (${r.status})`;
  const REASONS = {
    PAYMENT_DECLINED: 'the bank declined the card',
    PAYMENT_UNAVAILABLE: 'the bank did not answer',
    INVENTORY_UNAVAILABLE: 'the stock service did not answer',
    RESERVATION_LOST: 'the stock hold expired before payment finished',
    SAGA_TIMED_OUT: 'the order took too long and was undone',
  };
  const reasonText = (code) => {
    if (!code) return 'unknown reason';
    const [head, detail] = String(code).split(':');
    if (head === 'OUT_OF_STOCK') return `${(S.byId.get(detail) || {}).name || detail || 'an item'} sold out before your order reached it`;
    return REASONS[head] ? `${REASONS[head]} (${code})` : code;
  };

  // ------------------------------------------------------------------ login / logout
  async function login(email, password) {
    $('loginBtn').disabled = true;
    const r = await raw('/api/auth/login', { method: 'POST', body: { email, password, clientId: 'ecommerce' }, auth: false });
    $('loginBtn').disabled = false;
    if (r.status === 429) return $('loginMsg').textContent = 'Too many attempts from this address. Wait a few seconds and try again.';
    if (r.status !== 200) return $('loginMsg').textContent = r.status === 0 || r.status >= 500 ? 'The shop is not reachable. Is the stack running?' : 'Wrong email or password.';
    setTokens(r.data); S.email = email; S.conv = null;
    $('loginMsg').textContent = '';
    $('login').hidden = true; $('app').hidden = false; $('session').hidden = false; $('tabs').hidden = false;
    $('who').textContent = email + (S.roles.includes('ADMIN') ? ' · admin' : '');
    $('adminTab').hidden = !S.roles.includes('ADMIN');
    showTab('shop');
    loadProducts(); loadOrders();
  }

  function logout(message) {
    S.access = S.refresh = null; S.roles = []; S.conv = null; S.cart.clear(); S.checkoutKey = null; S.turns = []; S.selectedTurn = -1;
    $('app').hidden = true; $('session').hidden = true; $('tabs').hidden = true; $('login').hidden = false;
    $('chat').replaceChildren(); renderTrace(); renderCart();
    $('loginMsg').textContent = message || '';
  }

  // ------------------------------------------------------------------ tabs
  function showTab(name) {
    for (const b of document.querySelectorAll('#tabs button')) { b.classList.toggle('active', b.dataset.tab === name); b.setAttribute('aria-selected', String(b.dataset.tab === name)); }
    for (const t of document.querySelectorAll('.tab')) t.hidden = t.id !== 'tab-' + name;
    if (name === 'admin') loadApprovals();
    if (name === 'shop') loadStock();
  }

  // ------------------------------------------------------------------ catalogue
  const ICONS = { accessories: '⌨️', audio: '🎧', electronics: '🖥️', wearables: '⌚', bags: '🎒', storage: '💾', networking: '📶', gaming: '🎮', power: '🔋' };
  const tint = (cat) => { let h = 0; for (const c of String(cat)) h = (h * 31 + c.charCodeAt(0)) >>> 0; return 'tint-' + (h % 8); };

  async function loadProducts() {
    const r = await raw('/api/products', { auth: false });
    if (r.status !== 200) { $('products').replaceChildren(el('p', { class: 'muted' }, `Could not load products: ${errText(r)}`)); return; }
    S.products = r.data.slice().sort((a, b) => natural(a.id, b.id));
    S.byId = new Map(S.products.map((p) => [p.id, p]));
    renderCategories();
    await loadStock();
  }

  async function loadStock() {
    const r = await raw('/api/stock', { auth: false });
    if (r.status === 200) S.stock = new Map(r.data.map((s) => [s.productId, s.available]));
    renderProducts(); renderCart();
  }

  function renderCategories() {
    const cats = ['all', ...new Set(S.products.map((p) => p.category))];
    $('cats').replaceChildren(...cats.map((c) => el('button', { type: 'button', class: 'pill' + (c === S.category ? ' on' : ''), 'data-cat': c,
      onclick: () => { S.category = c; renderCategories(); renderProducts(); } }, c === 'all' ? 'All' : c)));
  }

  const stockOf = (id) => (S.stock.has(id) ? S.stock.get(id) : null);
  const inCart = (id) => S.cart.get(id) || 0;

  function stockLabel(n) {
    if (n === null) return el('span', { class: 'stock' }, 'stock unknown');
    if (n <= 0) return el('span', { class: 'stock out' }, 'Sold out');
    if (n <= 5) return el('span', { class: 'stock low' }, `Only ${n} left`);
    return el('span', { class: 'stock ok' }, `In stock · ${n}`);
  }

  function renderProducts() {
    const q = $('search').value.trim().toLowerCase();
    const list = S.products.filter((p) => (S.category === 'all' || p.category === S.category)
      && (!q || `${p.name} ${p.description || ''} ${p.category} ${p.id}`.toLowerCase().includes(q)));
    if (!list.length) { $('products').replaceChildren(el('p', { class: 'muted' }, S.products.length ? 'Nothing matches.' : 'No products yet. Run ./scripts/seed-demo.sh to load the catalogue.')); return; }
    $('products').replaceChildren(...list.map((p) => {
      const n = stockOf(p.id); const left = n === null ? 20 : n - inCart(p.id);
      const add = el('button', { class: 'add', disabled: left <= 0, 'data-add': p.id, onclick: () => addToCart(p.id, 1) },
        n !== null && n <= 0 ? 'Sold out' : inCart(p.id) ? `Add another (${inCart(p.id)} in cart)` : 'Add to cart');
      return el('article', { class: 'product', 'data-id': p.id },
        el('div', { class: `pic ${tint(p.category)}`, 'aria-hidden': 'true' }, ICONS[p.category] || '📦'),
        el('div', { class: 'pbody' },
          el('div', { class: 'row between' }, el('span', { class: 'cat' }, p.category), el('span', { class: 'pid' }, p.id)),
          el('h3', {}, p.name),
          p.description ? el('p', { class: 'desc' }, p.description) : null,
          el('div', { class: 'row between' }, el('span', { class: 'price' }, money(p.price)), stockLabel(n)),
          add));
    }));
  }

  // ------------------------------------------------------------------ cart and checkout
  // One idempotency key per checkout INTENT: created on the first click, reused if that request has to be retried, and
  // dropped only when the cart changes or the server gives a final answer. A double click cannot make two orders.
  function addToCart(id, n) {
    const max = Math.min(20, Math.max(0, stockOf(id) === null ? 20 : stockOf(id)));
    const next = Math.min(Math.max(0, inCart(id) + n), max);
    if (next === inCart(id) && n > 0) return toast(max === 20 ? 'At most 20 of one product per order.' : `You have all ${max} available in your cart.`);
    if (next > 0) S.cart.set(id, next); else S.cart.delete(id);
    S.checkoutKey = null;
    renderCart(); renderProducts();
  }

  function cartTotal() { let t = 0; for (const [id, q] of S.cart) t += Number((S.byId.get(id) || {}).price || 0) * q; return t; }

  function renderCart() {
    const lines = [...S.cart].sort((a, b) => natural(a[0], b[0]));
    $('cart').replaceChildren(...(lines.length ? lines.map(([id, q]) => {
      const p = S.byId.get(id) || { name: id, price: 0 };
      return el('li', { 'data-id': id },
        el('span', { class: 'cname' }, p.name),
        el('span', { class: 'stepper' },
          el('button', { type: 'button', class: 'ghost tiny', 'aria-label': 'one fewer ' + p.name, onclick: () => addToCart(id, -1), disabled: S.placing }, '−'),
          el('b', {}, String(q)),
          el('button', { type: 'button', class: 'ghost tiny', 'aria-label': 'one more ' + p.name, onclick: () => addToCart(id, 1), disabled: S.placing }, '+')),
        el('span', { class: 'num' }, money(Number(p.price) * q)));
    }) : [el('li', { class: 'muted empty' }, 'Your cart is empty.')]));
    const count = lines.reduce((n, [, q]) => n + q, 0);
    $('cartCount').textContent = count ? `${count} item${count > 1 ? 's' : ''}` : '';
    $('cartTotal').textContent = money(cartTotal());
    $('checkout').disabled = !count || S.placing;
    $('checkout').textContent = S.placing ? 'Placing order…' : count ? `Place order · ${money(cartTotal())}` : 'Place order';
    $('checkout').title = 'Payment is simulated by the pretend bank: no card details, no real money';
    $('checkout').classList.toggle('busy', S.placing);
  }

  async function checkout() {
    if (S.placing || !S.cart.size) return;                       // a second click while in flight does nothing
    S.placing = true; S.checkoutKey = S.checkoutKey || uuid(); renderCart();
    const items = [...S.cart].map(([productId, quantity]) => ({ productId, quantity }));
    const r = await api('/api/orders', { method: 'POST', headers: { 'Idempotency-Key': S.checkoutKey }, body: { items } });
    S.placing = false;
    const final = r.status === 201 || r.status === 202 || r.status === 409 || r.status === 400;
    if (final) S.checkoutKey = null;                             // the next click is a new intent; transient errors keep the key
    if (r.status === 201) { S.cart.clear(); toast(`Order ${r.data.id} confirmed · ${money(r.data.total)} charged by the pretend bank`, 'good'); S.openDetail = r.data.id; }
    else if (r.status === 202) { S.cart.clear(); toast(`Order ${r.data.id} is still being sorted out (${r.data.status}). It will settle by itself.`); }
    else if (r.status === 409) toast(`Order ${r.data.id} failed: ${reasonText(r.data.failureReason)}. You were not charged, and nothing was kept.`, 'bad');
    else if (r.status === 429) toast('Slow down: rate limit reached (429). Click again in a moment; it will be the same order, not a new one.', 'bad');
    else toast(`${errText(r)}. Click again to retry: it will be the same order, not a new one.`, 'bad');
    renderCart(); loadStock(); loadOrders();
  }

  // ------------------------------------------------------------------ orders
  const badge = (status) => el('span', { class: `badge s-${status}` }, String(status).replace(/_/g, ' ').toLowerCase());
  const itemsText = (o) => (o.items || []).map((i) => `${(S.byId.get(i.productId) || {}).name || i.productId} ×${i.quantity}`).join(', ');

  async function loadOrders() {
    const r = await api('/api/orders');
    const list = $('orders');
    if (r.status !== 200) { list.replaceChildren(el('li', { class: 'muted' }, `Could not load orders: ${errText(r)}`)); return; }
    if (!r.data.length) { list.replaceChildren(el('li', { class: 'muted empty' }, 'No orders yet.')); return; }
    list.replaceChildren(...r.data.slice(0, 20).map(orderRow));          // the API returns the newest first
    if (S.openDetail && r.data.some((o) => o.id === S.openDetail)) showDetail(S.openDetail);
  }

  function orderRow(o) {
    const actions = el('div', { class: 'actions' },
      el('button', { class: 'ghost small', 'data-act': 'details', onclick: () => toggleDetail(o.id) }, 'Details'));
    if (o.status === 'CONFIRMED') actions.append(el('button', { class: 'ghost small', 'data-act': 'cancel', onclick: (e) => cancelOrder(o.id, e.target) }, 'Cancel'));
    if (o.status === 'DELIVERED') actions.append(el('button', { class: 'ghost small', 'data-act': 'refund', onclick: () => openRefund(o) }, 'Refund'));
    return el('li', { class: 'order', 'data-id': o.id },
      el('div', { class: 'row between' }, el('span', { class: 'oid' }, o.id), badge(o.status)),
      el('div', { class: 'row between' }, el('span', { class: 'muted small' }, itemsText(o) || '—'), el('b', {}, money(o.total))),
      el('div', { class: 'row between' }, el('span', { class: 'muted small' }, ago(o.createdAt)), actions),
      el('div', { class: 'detail', hidden: true }));
  }
  const orderLi = (id) => [...$('orders').children].find((li) => li.dataset.id === id);

  function toggleDetail(id) {
    const li = orderLi(id); if (!li) return;
    const box = li.querySelector('.detail');
    if (!box.hidden) { box.hidden = true; S.openDetail = null; return; }
    S.openDetail = id; showDetail(id);
  }

  const STEP_WORDS = { RESERVE_INVENTORY: 'Hold the stock', CHARGE_PAYMENT: 'Charge the card', COMMIT_INVENTORY: 'Make the hold permanent',
    CONFIRM_ORDER: 'Confirm the order', RELEASE_INVENTORY: 'Give the held stock back', VOID_PAYMENT: 'Void the charge',
    CANCEL_ORDER: 'Cancel the order', REFUND_PAYMENT: 'Refund the card', RESTOCK_INVENTORY: 'Put the stock back on the shelf',
    CANCEL_CLEANUP: 'Finish the clean-up later', RECOVERY: 'Recovery job' };
  const outcomeClass = (s) => /DECLINED|REJECTED|UNAVAILABLE|FAILED|LOST|GAVE_UP/.test(s.outcome) ? 'bad'
    : /RELEASE|VOID|REFUND|RESTOCK|CANCEL|RECOVERY/.test(s.step) ? 'undo' : 'ok';

  async function showDetail(id) {
    const li = orderLi(id); if (!li) return;
    const box = li.querySelector('.detail');
    const r = await api('/api/orders/' + encodeURIComponent(id));
    box.replaceChildren(); box.hidden = false;
    if (r.status !== 200) { box.append(errText(r)); return; }
    const o = r.data;
    if (o.failureReason) box.append(el('p', { class: 'why' }, 'Why it failed: ' + reasonText(o.failureReason)));
    box.append(el('p', { class: 'muted small' }, 'What the order saga did, step by step:'),
      el('ol', { class: 'saga' }, (o.saga || []).map((s) => el('li', { class: outcomeClass(s) },
        el('b', {}, STEP_WORDS[s.step] || s.step), ' ', el('code', {}, s.step), ' → ', s.outcome, s.detail ? el('span', { class: 'muted' }, ` (${s.detail})`) : null))));
  }

  async function cancelOrder(id, btn) {
    if (btn) btn.disabled = true;
    const r = await api(`/api/orders/${encodeURIComponent(id)}/cancel`, { method: 'POST' });
    toast(r.status === 200 ? `Order ${id} cancelled. The refund is on its way and the stock is back on the shelf.` : errText(r), r.status === 200 ? 'good' : 'bad');
    loadOrders(); loadStock();
  }

  function openRefund(o) {
    const li = orderLi(o.id); if (!li) return;
    const box = li.querySelector('.detail'); box.hidden = false;
    const key = uuid();                                            // one key for this refund form, so a retry cannot refund twice
    const amount = el('input', { type: 'number', min: '0.01', step: '0.01', max: String(o.total), value: String(o.total), class: 'amount', 'aria-label': 'refund amount' });
    const go = el('button', { class: 'small' }, 'Refund');
    const msg = el('span', { class: 'muted small' });
    go.addEventListener('click', async () => {
      const value = Number(amount.value);
      if (!(value > 0)) { msg.textContent = 'Enter an amount above zero.'; return; }
      go.disabled = true; msg.textContent = 'Refunding…';
      const r = await api(`/api/orders/${encodeURIComponent(o.id)}/refunds`, { method: 'POST', headers: { 'Idempotency-Key': key }, body: { amount: value, reason: 'requested in the console' } });
      go.disabled = false;
      if (r.status === 200) { toast(`Refunded ${money(r.data.refunded)}.`, 'good'); loadOrders(); }
      else msg.textContent = errText(r);
    });
    box.replaceChildren(el('div', { class: 'row' }, el('span', {}, 'Refund ₹'), amount, go, msg));
  }

  // ------------------------------------------------------------------ support agent
  const EXAMPLES = ['How long do I have to return something?', 'What are my orders?', 'Cancel my order', 'Refund ₹12,000 for order ord-1234'];

  function addMessage(kind, text) { const m = el('div', { class: `msg ${kind}` }, text); $('chat').append(m); $('chat').scrollTop = $('chat').scrollHeight; return m; }

  async function sendChat(text) {
    if (!text.trim() || $('chatSend').disabled) return;
    addMessage('user', text); $('chatInput').value = ''; $('chatSend').disabled = true;
    const thinking = addMessage('bot thinking', 'Thinking…');
    const t0 = performance.now();
    const r = await api('/api/agent/chat', { method: 'POST', body: { conversationId: S.conv, message: text, dryRun: $('dryRun').checked } });
    thinking.remove(); $('chatSend').disabled = false;
    if (r.status !== 200) { addMessage('bot', r.status === 429 ? 'Slow down: the agent allows a few messages per second (429).' : errText(r)); return; }
    S.conv = r.data.conversationId;
    const turn = Object.assign({ question: text, wallMs: Math.round(performance.now() - t0) }, r.data);
    S.turns.push(turn); const idx = S.turns.length - 1;
    addMessage('bot', r.data.reply);
    const steps = r.data.steps || [];
    const meta = el('div', { class: 'meta' },
      steps.length ? el('span', { class: 'chips' }, steps.map((s) => el('span', { class: `chip d-${s.decision}`, title: s.message || '' }, `${s.tool} → `, el('b', {}, s.decision)))) : el('span', { class: 'muted' }, 'no tool calls'),
      el('button', { class: 'linkish', type: 'button', 'data-turn': String(idx), onclick: () => selectTurn(idx) }, 'view trace'),
      el('span', { class: 'muted' }, `${r.data.model}${r.data.dryRun ? ' · dry run' : ''}${r.data.stepLimitReached ? ' · stopped at the step limit' : ''}`));
    $('chat').append(meta);
    $('chat').scrollTop = $('chat').scrollHeight;
    selectTurn(idx);
    $('auditBtn').hidden = false; $('audit').hidden = true;
    if (steps.some((s) => s.decision === 'ALLOW' && /cancelOrder|requestRefund/.test(s.tool))) { loadOrders(); loadStock(); }
  }

  function selectTurn(i) {
    S.selectedTurn = i;
    for (const b of document.querySelectorAll('#chat [data-turn]')) b.classList.toggle('on', Number(b.dataset.turn) === i);
    renderTrace();
  }

  const DECISION_WORDS = { ALLOW: 'allowed and done', DENY: 'refused by code', NEEDS_APPROVAL: 'sent to a person', DRY_RUN: 'allowed, but not carried out (dry run)', ERROR: 'failed' };
  const CODE_WORDS = {
    OK: 'All guards passed.',
    NOT_FOUND: 'Ownership guard: the order is not on your account (or does not exist). The model learns nothing more.',
    INVALID_ARGUMENT: 'Argument guard: the input was malformed, or you never typed that order id yourself.',
    INVALID_AMOUNT: 'Argument guard: the amount is not a valid positive number.',
    UNKNOWN_TOOL: 'The model asked for a tool that does not exist.',
    NOT_DELIVERED: 'Refund policy: only delivered orders can be refunded.',
    RETURN_WINDOW_EXPIRED: 'Refund policy: delivered more than 30 days ago.',
    REFUND_EXCEEDS_ORDER_TOTAL: 'Refund policy: more than was paid for the order.',
    NOT_CANCELLABLE: 'Cancel policy: only confirmed orders that have not shipped can be cancelled.',
    ALREADY_CANCELLED: 'Already cancelled; nothing to do.',
    NEEDS_APPROVAL: 'Above ₹5,000: queued for an admin. No money has moved yet.',
    DRY_RUN: 'Dry run: every guard passed, but nothing was changed.',
    TOOL_BUDGET_EXHAUSTED: 'Budget guard: this conversation has used its 20 actions.',
    ERROR: 'A service the tool needed did not answer.',
  };

  function kv(args) {
    const keys = Object.keys(args || {});
    if (!keys.length) return el('span', { class: 'muted' }, '(no arguments)');
    return el('dl', { class: 'args' }, keys.flatMap((k) => [el('dt', {}, k), el('dd', {}, typeof args[k] === 'object' ? JSON.stringify(args[k]) : String(args[k]))]));
  }

  function renderTrace() {
    const box = $('trace'); const t = S.turns[S.selectedTurn];
    if (!t) { box.replaceChildren(el('p', { class: 'muted empty' }, 'Send a message and each tool call will appear here: the arguments the model chose, which guard ruled on it, and what came back.')); $('traceWhich').textContent = ''; return; }
    $('traceWhich').textContent = S.turns.length > 1 ? `message ${S.selectedTurn + 1} of ${S.turns.length}` : '';
    const steps = t.steps || []; const rounds = t.rounds || [];
    const llmMs = rounds.reduce((n, r) => n + (r.ms || 0), 0); const toolMs = steps.reduce((n, s) => n + (s.ms || 0), 0);
    const counts = {}; for (const s of steps) counts[s.decision] = (counts[s.decision] || 0) + 1;
    const out = [
      el('div', { class: 'q' }, el('span', { class: 'muted small' }, 'You asked'), el('div', {}, t.question)),
      el('div', { class: 'stats' },
        el('span', {}, el('b', {}, t.model || '?'), ' model'),
        el('span', {}, el('b', {}, String(rounds.length)), ' model turns'),
        el('span', {}, el('b', {}, String(steps.length)), ' tool calls'),
        el('span', {}, el('b', {}, `${(llmMs / 1000).toFixed(1)} s`), ' thinking'),
        el('span', {}, el('b', {}, `${toolMs} ms`), ' in tools'),
        t.dryRun ? el('span', { class: 'flag' }, 'dry run') : null,
        t.stepLimitReached ? el('span', { class: 'flag bad' }, 'step limit reached') : null),
      Object.keys(counts).length ? el('div', { class: 'row' }, Object.entries(counts).map(([d, n]) => el('span', { class: `chip d-${d}` }, `${n} × `, el('b', {}, d)))) : null,
    ];
    const timeline = el('ol', { class: 'timeline' });
    const byRound = (n) => steps.filter((s) => s.round === n);
    for (const r of rounds) {
      const mine = byRound(r.round);
      if (r.rejected) {
        timeline.append(el('li', { class: 'turn rejected' },
          el('div', { class: 'who model' }, 'Model', el('span', { class: 'muted small' }, ` · turn ${r.round} · ${(r.ms / 1000).toFixed(1)} s`)),
          el('div', { class: 'what' }, 'wrote an answer, but ', el('span', { class: 'who code' }, 'Code'), ' rejected it: ', el('b', {}, r.rejected), '. You never saw it.'),
          el('details', { class: 'data' }, el('summary', {}, 'The rejected draft'), el('pre', {}, r.said || ''))));
      } else {
        timeline.append(el('li', { class: 'turn' },
          el('div', { class: 'who model' }, 'Model', el('span', { class: 'muted small' }, ` · turn ${r.round} · ${(r.ms / 1000).toFixed(1)} s`)),
          el('div', { class: 'what' }, r.toolCalls ? `proposed ${r.toolCalls} tool call${r.toolCalls > 1 ? 's' : ''}` : 'wrote the answer you see in the chat'),
          r.said ? el('div', { class: 'said' }, `“${r.said}”`) : null));
      }
      for (const s of mine) {
        const data = s.data == null ? null : JSON.stringify(s.data, null, 2);
        timeline.append(el('li', { class: `step d-${s.decision}` },
          el('div', { class: 'row between' },
            el('span', {}, el('span', { class: 'who code' }, 'Code'), ' ran ', el('code', { class: 'tool' }, s.tool)),
            el('span', { class: `dec d-${s.decision}` }, s.decision)),
          kv(s.args),
          el('div', { class: 'ruling' }, el('b', {}, DECISION_WORDS[s.decision] || s.decision), ' · ', el('code', {}, s.code || '?'), ' · ', CODE_WORDS[s.code] || ''),
          s.message ? el('div', { class: 'tmsg' }, el('span', { class: 'muted small' }, 'Told the model: '), s.message) : null,
          data ? el('details', { class: 'data' }, el('summary', {}, `Data handed back to the model (${data.length} chars)`), el('pre', {}, data)) : el('div', { class: 'muted small' }, 'No data handed back.'),
          el('div', { class: 'muted small' }, `${s.ms} ms · written to the audit log`)));
      }
    }
    if (!rounds.length && steps.length) for (const s of steps) timeline.append(el('li', { class: `step d-${s.decision}` }, `${s.tool} → ${s.decision}`));   // older server without rounds
    out.push(timeline);
    box.replaceChildren(...out.filter(Boolean));
  }

  async function showAudit() {
    if (!S.conv) return;
    const box = $('audit');
    if (!box.hidden) { box.hidden = true; return; }
    const r = await api('/api/agent/conversations/' + encodeURIComponent(S.conv));
    box.hidden = false;
    if (r.status !== 200) { box.replaceChildren(errText(r)); return; }
    const rows = r.data.audit || [];
    box.replaceChildren(el('p', { class: 'muted small' }, `Read back from the audit_log table for ${S.conv}: every tool call in this conversation, allowed or not.`),
      rows.length ? el('div', { class: 'tablewrap' }, el('table', {}, el('thead', {}, el('tr', {}, ['#', 'tool', 'decision', 'code', 'when'].map((h) => el('th', {}, h)))),
        el('tbody', {}, rows.map((a) => el('tr', {}, el('td', {}, String(a.step)), el('td', {}, el('code', {}, a.tool)), el('td', {}, el('span', { class: `dec d-${a.decision}` }, a.decision)),
          el('td', {}, a.code || ''), el('td', { class: 'muted small' }, ago(a.created_at))))))) : el('p', { class: 'muted' }, 'No tool calls yet.'));
  }

  // ------------------------------------------------------------------ admin
  async function loadApprovals() {
    const r = await api('/api/agent/approvals?status=' + encodeURIComponent($('apprStatus').value));
    const body = $('approvals').tBodies[0]; body.replaceChildren();
    if (r.status !== 200) return body.append(el('tr', {}, el('td', { colspan: 6 }, `Could not load: ${errText(r)}`)));
    if (!r.data.length) return body.append(el('tr', {}, el('td', { colspan: 6, class: 'muted' }, 'Nothing here.')));
    for (const a of r.data) {
      const cell = el('td', { class: 'actions' });
      if (a.status === 'PENDING') cell.append(el('button', { class: 'small', onclick: (e) => decide(a.id, 'approve', e.target) }, 'Approve'), el('button', { class: 'ghost small', onclick: (e) => decide(a.id, 'reject', e.target) }, 'Reject'));
      body.append(el('tr', {}, el('td', {}, a.id), el('td', {}, a.orderId), el('td', { class: 'num' }, money(a.amount)), el('td', {}, a.reason || ''), el('td', {}, badge(a.status)), cell));
    }
  }
  async function decide(id, action, btn) {
    if (btn) for (const b of btn.parentElement.querySelectorAll('button')) b.disabled = true;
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

  // ------------------------------------------------------------------ demo lab
  const BANK = { healthy: { latencyMs: 20 }, decline: { latencyMs: 20, declineRate: 1.0 }, down: { latencyMs: 20, down: true } };
  const BANK_WORDS = { decline: 'Demo: the pretend bank is declining every card. Switch it back in the Demo lab.', down: 'Demo: the pretend bank is down. Switch it back in the Demo lab.' };
  async function setBank(mode) {
    const r = await raw('/dev/bank/chaos', { method: 'POST', body: BANK[mode], auth: false });
    const ok = r.status === 200 || r.status === 204;
    $('bankMsg').textContent = ok ? `Bank is now: ${mode}` : `Could not change the bank (${r.status})`;
    for (const b of document.querySelectorAll('[data-bank]')) b.classList.toggle('on', ok && b.dataset.bank === mode);
    if (ok) { $('bankBanner').hidden = mode === 'healthy'; $('bankBanner').textContent = BANK_WORDS[mode] || ''; }
  }

  async function burst(n, makeRequest) {
    const results = await Promise.all(Array.from({ length: n }, () => makeRequest().then((r) => r.status).catch(() => 0)));
    const count = {}; for (const s of results) count[s] = (count[s] || 0) + 1;
    return Object.entries(count).sort().map(([s, c]) => `${c} × ${s}`).join(', ');
  }
  async function hammerUser() { $('userOut').textContent = 'sending…'; $('userOut').textContent = await burst(80, () => raw('/api/orders')); }
  async function hammerLogin() {
    $('loginOut').textContent = 'sending…';
    $('loginOut').textContent = await burst(25, () => raw('/api/auth/login', { method: 'POST', auth: false, body: { email: S.email || 'alice@shop.test', password: 'definitely-wrong', clientId: 'ecommerce' } }));
  }

  // ------------------------------------------------------------------ wiring
  $('loginForm').addEventListener('submit', (e) => { e.preventDefault(); login($('email').value.trim(), $('password').value); });
  for (const b of document.querySelectorAll('#quickLogin [data-user]')) b.addEventListener('click', () => { $('email').value = b.dataset.user; $('password').value = 'password123'; login(b.dataset.user, 'password123'); });
  $('logout').addEventListener('click', async () => { if (S.refresh) await raw('/api/auth/logout', { method: 'POST', body: { refreshToken: S.refresh }, auth: false }); logout(''); });
  for (const b of document.querySelectorAll('#tabs button')) b.addEventListener('click', () => showTab(b.dataset.tab));
  for (const b of document.querySelectorAll('[data-bank]')) b.addEventListener('click', () => setBank(b.dataset.bank));
  $('search').addEventListener('input', renderProducts);
  $('checkout').addEventListener('click', checkout);
  $('reloadOrders').addEventListener('click', () => { loadOrders(); loadStock(); });
  $('chatForm').addEventListener('submit', (e) => { e.preventDefault(); sendChat($('chatInput').value); });
  $('newConv').addEventListener('click', () => { S.conv = null; S.turns = []; S.selectedTurn = -1; $('chat').replaceChildren(); renderTrace(); $('auditBtn').hidden = true; $('audit').hidden = true; });
  $('auditBtn').addEventListener('click', showAudit);
  for (const text of EXAMPLES) $('examples').append(el('button', { class: 'pill', type: 'button', onclick: () => sendChat(text) }, text));
  $('reloadAppr').addEventListener('click', loadApprovals); $('apprStatus').addEventListener('change', loadApprovals);
  for (const b of document.querySelectorAll('[data-lc]')) b.addEventListener('click', () => lifecycle(b.dataset.lc));
  $('hammerUser').addEventListener('click', hammerUser); $('hammerLogin').addEventListener('click', hammerLogin);
  $('toastClose').addEventListener('click', () => { $('toast').hidden = true; });
  renderCart();
})();
