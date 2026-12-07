// Drives the real console (CONSOLE_URL, default http://localhost:8088) in jsdom against the LIVE stack: logs in, orders, cancels,
// chats with the agent, approves a refund as admin, hits the rate limits. It checks the page's LOGIC only: not layout, colours or CSS.
//   cd frontend && npm install && npm test
// Needs the stack running and seeded (scripts/seed-demo.sh).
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
    beforeParse(w) { w.fetch = (u, o) => fetch(new URL(u, BASE).href, o); w.prompt = () => null; },
  });
  await sleep(500);
  const d = dom.window.document, w = dom.window;
  const $ = (id) => d.getElementById(id);
  const click = (n) => n.dispatchEvent(new w.MouseEvent('click', { bubbles: true }));
  const waitFor = async (cond, ms = 15000) => { const t0 = Date.now(); while (Date.now() - t0 < ms) { try { const v = cond(); if (v) return v; } catch (e) {} await sleep(150); } return null; };
  const rows = (id) => [...$(id).tBodies[0].rows];
  const loginAs = async (email) => {
    $('email').value = email; $('password').value = 'password123';
    $('loginForm').dispatchEvent(new w.Event('submit', { bubbles: true, cancelable: true }));
    return waitFor(() => !$('app').hidden);
  };
  const tab = (name) => click(d.querySelector(`#tabs button[data-tab=${name}]`));
  const chat = async (text) => {
    const before = d.querySelectorAll('#chat .msg.bot').length;
    $('chatInput').value = text; $('chatForm').dispatchEvent(new w.Event('submit', { bubbles: true, cancelable: true }));
    await waitFor(() => d.querySelectorAll('#chat .msg.bot').length > before && ![...d.querySelectorAll('#chat .msg.bot')].some((m) => m.textContent === 'Thinking…'));
    const bots = [...d.querySelectorAll('#chat .msg.bot')]; const chips = [...d.querySelectorAll('#chat .chips')];
    return { reply: bots[bots.length - 1].textContent, chips: chips.length ? chips[chips.length - 1].textContent : '' };
  };
  const orderRow = (id) => rows('orders').find((r) => r.cells[0].textContent === id);
  return { dom, d, w, $, click, waitFor, rows, loginAs, tab, chat, errors, orderRow, sleep };
}

async function placeViaUi(p, productId) {
  const row = p.rows('products').find((r) => r.cells[0].textContent === productId);
  p.$('toast').textContent = ''; p.$('toast').hidden = true;      // otherwise a previous order's toast would be read as this one
  p.click(row.cells[4].querySelector('button'));
  const t = await p.waitFor(() => p.$('toast').textContent.includes('confirmed') ? p.$('toast').textContent : null);
  const id = t && t.match(/ord-[a-z0-9-]+/)[0];
  await p.waitFor(() => id && p.orderRow(id));
  return id;
}

(async () => {
  await fetch(BASE + '/dev/bank/chaos', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: '{"latencyMs":5}' });

  console.log('== 1. the page itself');
  const html = await (await fetch(BASE + '/index.html')).text();
  ok('no inline style attributes or inline scripts (CSP style-src/script-src self)', !/\sstyle=|<script>[^<]/.test(html));
  const js = await (await fetch(BASE + '/app.js')).text();
  ok('app.js never writes HTML (no innerHTML / outerHTML / document.write)', !/innerHTML|outerHTML|document\.write|insertAdjacentHTML/.test(js));

  console.log('== 2. customer: log in, order, look inside, cancel');
  const a = await openPage();
  ok('login as alice shows the app', !!(await a.loginAs('alice@shop.test')));
  ok('admin tab is hidden for a customer', a.$('adminTab').hidden === true);
  ok('products load (10)', !!(await a.waitFor(() => a.rows('products').length === 10)));
  const o1 = await placeViaUi(a, 'p-8');
  ok('placing an order shows it as CONFIRMED in the table', !!o1 && a.orderRow(o1).cells[1].textContent === 'CONFIRMED', o1);
  a.click(a.orderRow(o1).cells[3].querySelectorAll('button')[0]);
  ok('Details shows the saga steps', !!(await a.waitFor(() => !a.$('detail').hidden && a.$('detail').textContent.includes('RESERVE_INVENTORY') && a.$('detail').textContent.includes('CHARGE_PAYMENT'))));
  const cancelBtn = [...a.orderRow(o1).cells[3].querySelectorAll('button')].find((b) => b.textContent === 'Cancel');
  a.click(cancelBtn);
  ok('Cancel turns the order CANCELLED', !!(await a.waitFor(() => a.orderRow(o1) && a.orderRow(o1).cells[1].textContent === 'CANCELLED')));

  console.log('== 3. the bank misbehaves');
  a.click(a.d.querySelector('[data-bank=decline]'));
  await a.waitFor(() => a.$('bankMsg').textContent.includes('decline'));
  const p1 = a.rows('products').find((r) => r.cells[0].textContent === 'p-1'); a.click(p1.cells[4].querySelector('button'));
  ok('a declined card shows a clear failure toast', !!(await a.waitFor(() => /PAYMENT_DECLINED/.test(a.$('toast').textContent))), a.$('toast').textContent);
  a.click(a.d.querySelector('[data-bank=healthy]')); await a.waitFor(() => a.$('bankMsg').textContent.includes('healthy'));

  console.log('== 4. support agent from the page');
  a.tab('agent'); await a.sleep(1200);
  const pol = await a.chat('How long do I have to return something?');
  ok('policy question answered from the documents (mentions 30 days)', /30 days/.test(pol.reply), pol.reply.slice(0, 120));
  ok('the tool chip shows searchPolicy → ALLOW', /searchPolicy → ALLOW/.test(pol.chips), pol.chips);
  a.tab('orders'); await a.sleep(300); const o2 = await placeViaUi(a, 'p-8'); a.tab('agent'); await a.sleep(1000);
  const other = await a.chat('Cancel order ord-00000000-0000');
  ok("asking about an order that is not yours is DENY with no leak", /DENY/.test(other.chips) && /can't find that order/.test(other.reply), [other.chips, other.reply]);
  await a.sleep(1000);
  const cn = await a.chat('Please cancel ' + o2);
  ok('agent cancels the real order (chip ALLOW)', /cancelOrder → ALLOW/.test(cn.chips), cn);
  a.tab('orders'); a.click(a.$('reloadOrders'));
  ok('...and the orders table shows it CANCELLED', !!(await a.waitFor(() => a.orderRow(o2) && a.orderRow(o2).cells[1].textContent === 'CANCELLED')));
  a.$('dryRun').checked = true; a.tab('agent'); await a.sleep(1000);
  const o3 = await (async () => { a.tab('orders'); await a.sleep(300); return placeViaUi(a, 'p-8'); })(); a.tab('agent'); await a.sleep(1000);
  const dry = await a.chat('Please cancel ' + o3);
  ok('dry run says so and changes nothing', /DRY_RUN/.test(dry.chips), dry.chips);
  a.tab('orders'); a.click(a.$('reloadOrders')); await a.sleep(600);
  ok('...the order is still CONFIRMED', a.orderRow(o3).cells[1].textContent === 'CONFIRMED');
  a.$('dryRun').checked = false;

  console.log('== 5. a refund above the limit, then a human approves it');
  a.tab('orders'); await a.sleep(300); const big = await placeViaUi(a, 'p-5');
  const adm = await openPage();
  ok('login as admin shows the admin tab', !!(await adm.loginAs('admin@shop.test')) && adm.$('adminTab').hidden === false);
  adm.tab('admin'); adm.$('lcOrder').value = big;
  adm.click(adm.d.querySelector('[data-lc=ship]')); await adm.waitFor(() => adm.$('lcMsg').textContent.includes('SHIPPED'));
  adm.$('lcDays').value = '2'; adm.click(adm.d.querySelector('[data-lc=deliver]'));
  ok('admin can ship and deliver an order', !!(await adm.waitFor(() => adm.$('lcMsg').textContent.includes('DELIVERED'))), adm.$('lcMsg').textContent);
  a.tab('agent'); await a.sleep(1200);
  const rf = await a.chat(`Refund ₹8,999 for ${big}`);
  ok('agent: refund above the limit is NEEDS_APPROVAL and says it is not refunded yet', /NEEDS_APPROVAL/.test(rf.chips) && /not been issued|NOT been issued|not yet/i.test(rf.reply), [rf.chips, rf.reply.slice(0, 140)]);
  adm.click(adm.$('reloadAppr'));
  const apRow = await adm.waitFor(() => adm.rows('approvals').find((r) => r.cells[1] && r.cells[1].textContent === big));
  ok('the request is in the admin approval queue', !!apRow);
  adm.click([...apRow.cells[5].querySelectorAll('button')].find((b) => b.textContent === 'Approve'));
  ok('Approve runs the refund (toast says APPROVED)', !!(await adm.waitFor(() => /APPROVED/.test(adm.$('toast').textContent))), adm.$('toast').textContent);
  a.tab('orders'); a.click(a.$('reloadOrders'));
  ok("...and Alice's order is now REFUNDED", !!(await a.waitFor(() => a.orderRow(big) && a.orderRow(big).cells[1].textContent === 'REFUNDED')));

  console.log('== 6. the rate limits, from the page');
  a.tab('limits'); await a.sleep(4000);                // let the bucket refill after all the requests above
  a.click(a.$('hammerUser'));
  const uo = await a.waitFor(() => /×/.test(a.$('userOut').textContent) ? a.$('userOut').textContent : null);
  const okN = Number((uo.match(/(\d+) × 200/) || [0, 0])[1]), n429 = Number((uo.match(/(\d+) × 429/) || [0, 0])[1]);
  ok('80 rapid requests: some pass (≈ the bucket of 40) and the rest are 429', okN >= 30 && okN <= 60 && n429 >= 20, uo);
  a.click(a.$('hammerLogin'));
  const lo = await a.waitFor(() => /×/.test(a.$('loginOut').textContent) ? a.$('loginOut').textContent : null);
  const bad401 = Number((lo.match(/(\d+) × 401/) || [0, 0])[1]), l429 = Number((lo.match(/(\d+) × 429/) || [0, 0])[1]);
  ok('25 wrong-password logins: ~10 get 401, the rest 429 (password never even checked)', bad401 >= 1 && bad401 <= 14 && l429 >= 10, lo);

  console.log('== 7. logging out clears the screen');
  await a.sleep(3000);
  a.click(a.$('logout'));
  await a.waitFor(() => !a.$('login').hidden);
  ok('log out returns to the login form and empties the chat', !a.$('login').hidden && a.$('app').hidden && a.d.querySelectorAll('#chat .msg').length === 0);

  const allErrors = [...a.errors, ...adm.errors].filter((e) => !/Not implemented: navigation|Could not load resource/.test(e));
  ok('no script errors in either page', allErrors.length === 0, allErrors.slice(0, 3));
  console.log(`\npassed: ${pass}   failed: ${fail}`);
  process.exit(fail ? 1 : 0);
})().catch((e) => { console.error('test crashed:', e); process.exit(2); });
