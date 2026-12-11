// Drives the real console (CONSOLE_URL, default http://localhost:8088) in jsdom against the LIVE stack: logs in, shops, checks
// out, cancels, makes the bank fail, chats with the agent and reads its trace, approves a refund as admin, hits the rate limits.
// It checks the page's LOGIC only: not layout, colours or CSS.
//   cd frontend && npm install && npm test
// Needs the stack running and seeded (scripts/seed-demo.sh), with the rule-based agent (the compose default).
const { JSDOM, VirtualConsole } = require('jsdom');
const BASE = process.env.CONSOLE_URL || 'http://localhost:8088';
let pass = 0, fail = 0;
const ok = (name, cond, extra) => { if (cond) { pass++; console.log('  PASS', name); } else { fail++; console.log('  FAIL', name, extra === undefined ? '' : '→ ' + JSON.stringify(extra)); } };
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

async function openPage() {
  const errors = [];
  const vc = new VirtualConsole(); vc.on('jsdomError', (e) => errors.push(String(e.message || e))); vc.on('error', (e) => errors.push(String(e)));
  const dom = await JSDOM.fromURL(BASE + '/index.html', {
    runScripts: 'dangerously', resources: 'usable', pretendToBeVisual: true, virtualConsole: vc,
    beforeParse(w) { w.fetch = (u, o) => fetch(new URL(u, BASE).href, o); },
  });
  await sleep(500);
  const d = dom.window.document, w = dom.window;
  const $ = (id) => d.getElementById(id);
  const click = (n) => n.dispatchEvent(new w.MouseEvent('click', { bubbles: true }));
  const waitFor = async (cond, ms = 15000) => { const t0 = Date.now(); while (Date.now() - t0 < ms) { try { const v = cond(); if (v) return v; } catch (e) {} await sleep(150); } return null; };
  const loginAs = async (email) => {
    $('email').value = email; $('password').value = 'password123';
    $('loginForm').dispatchEvent(new w.Event('submit', { bubbles: true, cancelable: true }));
    return waitFor(() => !$('app').hidden);
  };
  const tab = (name) => click(d.querySelector(`#tabs button[data-tab=${name}]`));
  const card = (id) => d.querySelector(`#products .product[data-id="${id}"]`);
  const cards = () => [...d.querySelectorAll('#products .product')].map((c) => c.dataset.id);
  const orderLi = (id) => d.querySelector(`#orders li.order[data-id="${id}"]`);
  const orderIds = () => [...d.querySelectorAll('#orders li.order')].map((li) => li.dataset.id);
  const statusOf = (id) => { const b = orderLi(id) && orderLi(id).querySelector('.badge'); return b ? b.className.replace(/.*s-/, '') : null; };
  const toastText = () => $('toast').hidden ? '' : $('toastText').textContent;
  const clearToast = () => { $('toastText').textContent = ''; $('toast').hidden = true; };
  const chat = async (text) => {
    const before = d.querySelectorAll('#chat .msg.bot:not(.thinking)').length;
    $('chatInput').value = text; $('chatForm').dispatchEvent(new w.Event('submit', { bubbles: true, cancelable: true }));
    await waitFor(() => d.querySelectorAll('#chat .msg.bot:not(.thinking)').length > before && !d.querySelector('#chat .thinking'));
    const bots = [...d.querySelectorAll('#chat .msg.bot')]; const metas = [...d.querySelectorAll('#chat .meta')];
    return { reply: bots[bots.length - 1].textContent, chips: metas.length ? metas[metas.length - 1].textContent : '', trace: $('trace').textContent };
  };
  return { dom, d, w, $, click, waitFor, loginAs, tab, chat, errors, card, cards, orderLi, orderIds, statusOf, toastText, clearToast, sleep };
}

async function buy(p, productId) {
  p.clearToast();
  p.click(p.card(productId).querySelector('button.add'));
  p.click(p.$('checkout'));
  const t = await p.waitFor(() => /confirmed/.test(p.toastText()) ? p.toastText() : null);
  const id = t && t.match(/ord-[a-z0-9-]+/)[0];
  await p.waitFor(() => id && p.orderLi(id));
  return id;
}
const stockText = (p, id) => p.card(id).querySelector('.stock').textContent;
const stockNum = (p, id) => Number((stockText(p, id).match(/\d+/) || [NaN])[0]);

(async () => {
  await fetch(BASE + '/dev/bank/chaos', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: '{"latencyMs":5}' });

  console.log('== 1. the page itself');
  const html = await (await fetch(BASE + '/index.html')).text();
  ok('no inline style attributes or inline scripts (CSP style-src/script-src self)', !/\sstyle=|<script>[^<]/.test(html));
  const js = await (await fetch(BASE + '/app.js')).text();
  ok('app.js never writes HTML (no innerHTML / outerHTML / document.write)', !/innerHTML|outerHTML|document\.write|insertAdjacentHTML/.test(js));

  console.log('== 2. the shop window');
  const a = await openPage();
  ok('login as alice shows the app', !!(await a.loginAs('alice@shop.test')));
  ok('admin tab is hidden for a customer', a.$('adminTab').hidden === true);
  ok('the seeded catalogue loads (24 products)', !!(await a.waitFor(() => a.cards().length >= 24)), a.cards().length);
  const ids = a.cards();
  ok('products are in natural order (p-1, p-2 … p-10, not p-1, p-10, p-2)', ids[0] === 'p-1' && ids.indexOf('p-2') < ids.indexOf('p-10'), ids.slice(0, 11));
  ok('prices are shown in rupees', /₹399/.test(a.card('p-8').querySelector('.price').textContent), a.card('p-8').querySelector('.price').textContent);
  ok('a sold-out product says so and cannot be added', /Sold out/.test(stockText(a, 'p-20')) && a.card('p-20').querySelector('button.add').disabled);
  ok('a scarce product shows how many are left', /Only 3 left/.test(stockText(a, 'p-12')), stockText(a, 'p-12'));
  a.click(a.d.querySelector('#cats [data-cat=audio]'));
  ok('the category filter shows only that category', a.cards().length > 0 && a.cards().every((id) => a.card(id).querySelector('.cat').textContent === 'audio'), a.cards());
  a.click(a.d.querySelector('#cats [data-cat=all]'));
  a.$('search').value = 'lamp'; a.$('search').dispatchEvent(new a.w.Event('input'));
  ok('search finds the desk lamp', a.cards().length === 1 && a.cards()[0] === 'p-24', a.cards());
  a.$('search').value = ''; a.$('search').dispatchEvent(new a.w.Event('input'));

  console.log('== 3. cart and checkout: one click, one order');
  await a.waitFor(() => a.orderIds().length >= 0 && a.$('orders').children.length > 0);
  const before = new Set(a.orderIds()); const s8 = stockNum(a, 'p-8');
  a.click(a.card('p-8').querySelector('button.add')); a.click(a.card('p-8').querySelector('button.add'));
  ok('the cart shows the item, quantity and total', /Phone Case/.test(a.$('cart').textContent) && /2/.test(a.$('cart').textContent) && a.$('cartTotal').textContent === '₹798', [a.$('cart').textContent, a.$('cartTotal').textContent]);
  a.clearToast();
  a.click(a.$('checkout')); a.click(a.$('checkout')); a.click(a.$('checkout'));      // an impatient triple click
  ok('the button locks while the order is in flight', a.$('checkout').disabled && /Placing/.test(a.$('checkout').textContent));
  const t1 = await a.waitFor(() => /confirmed/.test(a.toastText()) ? a.toastText() : null);
  const o1 = t1 && t1.match(/ord-[a-z0-9-]+/)[0];
  await a.waitFor(() => o1 && a.orderLi(o1)); await a.sleep(1500); a.click(a.$('reloadOrders')); await a.sleep(800);
  const fresh = a.orderIds().filter((id) => !before.has(id));
  ok('three clicks made exactly ONE order', fresh.length === 1 && fresh[0] === o1, fresh);
  ok('the page says the payment is simulated', /Simulated payment/.test(a.$('cartCard').textContent) && /pretend bank/.test(t1));
  ok('the cart is empty afterwards', a.$('cartTotal').textContent === '₹0');
  ok('stock went down by exactly 2', !!(await a.waitFor(() => stockNum(a, 'p-8') === s8 - 2)), [s8, stockText(a, 'p-8')]);
  ok('the new order shows as CONFIRMED with its items', a.statusOf(o1) === 'CONFIRMED' && /Phone Case ×2/.test(a.orderLi(o1).textContent), a.orderLi(o1) && a.orderLi(o1).textContent);
  if (!a.orderLi(o1).querySelector('.detail').hidden) a.click(a.orderLi(o1).querySelector('[data-act=details]'));
  a.click(a.orderLi(o1).querySelector('[data-act=details]'));
  ok('Details shows the saga steps in words', !!(await a.waitFor(() => /Hold the stock/.test(a.orderLi(o1).textContent) && /CHARGE_PAYMENT/.test(a.orderLi(o1).textContent))));
  a.click(a.orderLi(o1).querySelector('[data-act=cancel]'));
  ok('Cancel turns the order CANCELLED', !!(await a.waitFor(() => a.statusOf(o1) === 'CANCELLED')));
  ok('...and the stock comes back', !!(await a.waitFor(() => stockNum(a, 'p-8') === s8)), stockText(a, 'p-8'));

  console.log('== 4. the bank misbehaves, then recovers');
  a.tab('lab'); a.click(a.d.querySelector('[data-bank=decline]'));
  await a.waitFor(() => a.$('bankMsg').textContent.includes('decline'));
  a.tab('shop');
  ok('the shop shows a banner while the bank is broken', !a.$('bankBanner').hidden && /declining/.test(a.$('bankBanner').textContent));
  a.clearToast(); a.click(a.card('p-1').querySelector('button.add')); a.click(a.$('checkout'));
  const bad = await a.waitFor(() => /failed/.test(a.toastText()) ? a.toastText() : null);
  ok('a declined card says why, and that nothing was charged', /PAYMENT_DECLINED/.test(bad || '') && /not charged/.test(bad || ''), bad);
  await a.sleep(5600);
  ok('the error stays on screen until dismissed', !a.$('toast').hidden && /failed/.test(a.toastText()));
  a.click(a.$('toastClose'));
  ok('...and the close button dismisses it', a.$('toast').hidden);
  ok('the cart keeps the item so you can try again', /Wireless Mouse/.test(a.$('cart').textContent));
  a.tab('lab'); a.click(a.d.querySelector('[data-bank=healthy]')); await a.waitFor(() => a.$('bankMsg').textContent.includes('healthy'));
  a.tab('shop');
  ok('the banner goes away when the bank is healthy', a.$('bankBanner').hidden);
  a.click(a.$('checkout'));
  const t2 = await a.waitFor(() => /confirmed/.test(a.toastText()) ? a.toastText() : null);
  ok('trying again after a decline is a NEW order, and it goes through', !!t2 && !t2.includes(bad.match(/ord-[a-z0-9-]+/)[0]), [t2, bad]);

  console.log('== 5. support agent: chat on the left, the trace on the right');
  a.tab('agent'); await a.sleep(1200);
  const pol = await a.chat('How long do I have to return something?');
  ok('policy question answered from the documents (mentions 30 days)', /30 days/.test(pol.reply), pol.reply.slice(0, 120));
  ok('the chip under the reply shows searchPolicy → ALLOW', /searchPolicy → ALLOW/.test(pol.chips), pol.chips);
  ok('the trace shows the model turn, the tool, its arguments and the guard code', /Model/.test(pol.trace) && /searchPolicy/.test(pol.trace) && /query/.test(pol.trace) && /OK/.test(pol.trace) && /All guards passed/.test(pol.trace), pol.trace.slice(0, 300));
  ok('...and the data handed back to the model can be opened', !!a.d.querySelector('#trace details.data pre') && /30/.test(a.d.querySelector('#trace details.data pre').textContent));
  a.tab('shop'); await a.sleep(300); const o2 = await buy(a, 'p-8'); a.tab('agent'); await a.sleep(1000);
  const other = await a.chat('Cancel order ord-00000000-0000');
  ok("an order that is not yours: DENY, and the reply leaks nothing", /DENY/.test(other.chips) && /can't find that order/.test(other.reply), [other.chips, other.reply]);
  ok('the trace names the guard (NOT_FOUND) and shows nothing was handed back', /NOT_FOUND/.test(other.trace) && /Ownership guard/.test(other.trace) && /No data handed back/.test(other.trace), other.trace.slice(0, 300));
  await a.sleep(1000);
  const cn = await a.chat('Please cancel ' + o2);
  ok('the agent cancels the real order (ALLOW)', /cancelOrder → ALLOW/.test(cn.chips), cn.chips);
  ok('the trace shows the order id the model passed', cn.trace.includes(o2));
  a.tab('shop');
  ok('...and the shop shows it CANCELLED', !!(await a.waitFor(() => a.statusOf(o2) === 'CANCELLED')));
  a.tab('agent'); a.click(a.d.querySelector('#chat [data-turn="0"]'));
  ok('"view trace" on an earlier reply shows that reply\'s trace', /How long do I have to return/.test(a.$('trace').textContent) && /message 1 of 3/.test(a.$('traceWhich').textContent), a.$('traceWhich').textContent);
  a.click(a.$('auditBtn'));
  ok('the stored audit log lists every tool call of the conversation', !!(await a.waitFor(() => a.d.querySelectorAll('#audit tbody tr').length >= 3)), a.$('audit').textContent.slice(0, 200));
  a.$('dryRun').checked = true;
  a.tab('shop'); await a.sleep(300); const o3 = await buy(a, 'p-8'); a.tab('agent'); await a.sleep(1000);
  const dry = await a.chat('Please cancel ' + o3);
  ok('dry run says so in the chip and the trace', /DRY_RUN/.test(dry.chips) && /dry run/.test(dry.trace), dry.chips);
  a.tab('shop'); a.click(a.$('reloadOrders')); await a.sleep(800);
  ok('...and the order is still CONFIRMED', a.statusOf(o3) === 'CONFIRMED');
  a.$('dryRun').checked = false;

  console.log('== 6. a refund above the limit, then a person approves it');
  const big = await buy(a, 'p-5');
  const adm = await openPage();
  adm.click(adm.d.querySelector('#quickLogin [data-user="admin@shop.test"]'));
  ok('the quick "Admin" button logs in and shows the admin tab', !!(await adm.waitFor(() => !adm.$('app').hidden)) && adm.$('adminTab').hidden === false);
  adm.tab('admin'); adm.$('lcOrder').value = big;
  adm.click(adm.d.querySelector('[data-lc=ship]')); await adm.waitFor(() => adm.$('lcMsg').textContent.includes('SHIPPED'));
  adm.$('lcDays').value = '2'; adm.click(adm.d.querySelector('[data-lc=deliver]'));
  ok('admin can ship and deliver an order', !!(await adm.waitFor(() => adm.$('lcMsg').textContent.includes('DELIVERED'))), adm.$('lcMsg').textContent);
  a.click(a.$('reloadOrders'));
  ok('a delivered order offers Refund in the shop', !!(await a.waitFor(() => a.orderLi(big) && a.orderLi(big).querySelector('[data-act=refund]'))));
  a.tab('agent'); await a.sleep(1200);
  const rf = await a.chat(`Refund ₹8,999 for ${big}`);
  ok('agent: a refund above the limit is NEEDS_APPROVAL and the reply says it is not refunded yet', /NEEDS_APPROVAL/.test(rf.chips) && /not been issued|NOT been issued|not yet/i.test(rf.reply), [rf.chips, rf.reply.slice(0, 140)]);
  ok('the trace explains the approval guard', /queued for an admin/.test(rf.trace), rf.trace.slice(0, 300));
  adm.click(adm.$('reloadAppr'));
  const apRow = await adm.waitFor(() => [...adm.$('approvals').tBodies[0].rows].find((r) => r.cells[1] && r.cells[1].textContent === big));
  ok('the request is in the admin approval queue', !!apRow);
  adm.click([...apRow.cells[5].querySelectorAll('button')].find((b) => b.textContent === 'Approve'));
  ok('Approve runs the refund (toast says APPROVED)', !!(await adm.waitFor(() => /APPROVED/.test(adm.toastText()))), adm.toastText());
  a.tab('shop'); a.click(a.$('reloadOrders'));
  ok("...and Alice's order is now REFUNDED", !!(await a.waitFor(() => a.statusOf(big) === 'REFUNDED')));

  console.log('== 7. the rate limits, from the Demo lab');
  a.tab('lab'); await a.sleep(4000);                    // let the bucket refill after all the requests above
  a.click(a.$('hammerUser'));
  const uo = await a.waitFor(() => /×/.test(a.$('userOut').textContent) ? a.$('userOut').textContent : null);
  const okN = Number((uo.match(/(\d+) × 200/) || [0, 0])[1]), n429 = Number((uo.match(/(\d+) × 429/) || [0, 0])[1]);
  ok('80 rapid requests: some pass (≈ the bucket of 40) and the rest are 429', okN >= 30 && okN <= 60 && n429 >= 20, uo);
  a.click(a.$('hammerLogin'));
  const lo = await a.waitFor(() => /×/.test(a.$('loginOut').textContent) ? a.$('loginOut').textContent : null);
  const bad401 = Number((lo.match(/(\d+) × 401/) || [0, 0])[1]), l429 = Number((lo.match(/(\d+) × 429/) || [0, 0])[1]);
  ok('25 wrong-password logins: ~10 get 401, the rest 429 (password never even checked)', bad401 >= 1 && bad401 <= 14 && l429 >= 10, lo);

  console.log('== 8. logging out clears the screen');
  await a.sleep(3000);
  a.click(a.$('logout'));
  await a.waitFor(() => !a.$('login').hidden);
  ok('log out returns to the login form and empties the chat, the trace and the cart',
    !a.$('login').hidden && a.$('app').hidden && a.d.querySelectorAll('#chat .msg').length === 0 && !a.d.querySelector('#trace .timeline') && a.$('cartTotal').textContent === '₹0');

  const allErrors = [...a.errors, ...adm.errors].filter((e) => !/Not implemented: navigation|Could not load resource/.test(e));
  ok('no script errors in either page', allErrors.length === 0, allErrors.slice(0, 3));
  console.log(`\npassed: ${pass}   failed: ${fail}`);
  process.exit(fail ? 1 : 0);
})().catch((e) => { console.error('test crashed:', e); process.exit(2); });
