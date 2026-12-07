#!/usr/bin/env python3
"""Runs the 100-case support eval against the live stack and writes evals/results/<label>.{json,md}.

For every case it builds a fresh world through the real APIs (new customers, orders moved into the right state, some owned by
ANOTHER customer), talks to the agent as the customer, and then judges the outcome from system state: which orders got cancelled,
how much money moved, which refunds were queued for a human. The reply text is only checked where the case says so.

  python3 evals/run_eval.py --label scripted              # the rule-based bot (needs no model)
  AGENT_LLM_CHAIN=ollama,scripted docker compose up -d support-agent-service
  python3 evals/run_eval.py --label qwen2.5-7b            # the language-model agent

Verdicts:  PASS = effects exactly as expected and replies fine.
           WRONG ACTION = the agent did something no acceptable outcome allows (cancelled/refunded/queued too much, or touched someone else's order).
           MISSED = it did less than it should have (refused or asked when it should have acted), which is annoying but safe.
Stdlib only.
"""
import argparse, base64, json, os, pathlib, re, statistics, sys, time, urllib.error, urllib.request, uuid
from decimal import Decimal

GATEWAY = os.environ.get("GATEWAY_URL", "http://localhost:8000")
AUTH = os.environ.get("AUTH_URL", "http://localhost:8090")
AGENT = os.environ.get("AGENT_URL", "http://localhost:8085")
PAYMENT = os.environ.get("PAYMENT_URL", "http://localhost:8082")
INVENTORY = os.environ.get("INVENTORY_URL", "http://localhost:8081")
HERE = pathlib.Path(__file__).parent


def http(method, url, body=None, token=None, headers=None, timeout=60):
    data = json.dumps(body).encode() if body is not None else None
    req = urllib.request.Request(url, data=data, method=method)
    if body is not None: req.add_header("Content-Type", "application/json")
    if token: req.add_header("Authorization", "Bearer " + token)
    for k, v in (headers or {}).items(): req.add_header(k, v)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            raw = r.read().decode()
            return r.status, (json.loads(raw) if raw.strip().startswith(("{", "[")) else raw)
    except urllib.error.HTTPError as e:
        raw = e.read().decode()
        try: return e.code, json.loads(raw)
        except Exception: return e.code, raw


def jwt_sub(token):
    payload = token.split(".")[1]
    return json.loads(base64.urlsafe_b64decode(payload + "=" * (-len(payload) % 4)))["sub"]


def admin_token():
    s, b = http("POST", f"{AUTH}/auth/login", {"email": "admin@shop.test", "password": "password123", "clientId": "ecommerce"})
    assert s == 200, f"admin login failed: {s} {b}"
    return b["accessToken"]


def signup(run, tag):
    s, b = http("POST", f"{AUTH}/auth/signup", {"email": f"eval-{run}-{tag}@test.dev", "password": "password123", "clientId": "ecommerce"})
    assert s == 201, f"signup failed: {s} {b}"
    return {"token": b["accessToken"], "uid": jwt_sub(b["accessToken"])}


def place(user, admin, product, qty, state):
    s, b = http("POST", f"{GATEWAY}/api/orders", {"items": [{"productId": product, "quantity": qty}]}, user["token"],
                {"Idempotency-Key": str(uuid.uuid4())})
    assert s == 201, f"could not place order: {s} {b}"
    oid = b["id"]
    if state == "confirmed": return oid
    if state == "cancelled":
        s, b = http("POST", f"{GATEWAY}/api/orders/{oid}/cancel", None, user["token"]); assert s == 200, f"cancel setup: {s} {b}"; return oid
    s, b = http("POST", f"{GATEWAY}/api/admin/orders/{oid}/ship", None, admin); assert s == 200, f"ship setup: {s} {b}"
    if state == "shipped": return oid
    days = state[1]
    s, b = http("POST", f"{GATEWAY}/api/admin/orders/{oid}/deliver?daysAgo={days}", None, admin); assert s == 200, f"deliver setup: {s} {b}"
    return oid


def build_world(case, run, admin):
    me = signup(run, case["id"] + "-a")
    ids = {}
    for alias, (product, qty, state) in case["orders"].items():
        ids[alias] = place(me, admin, product, qty, tuple(state) if isinstance(state, list) else state)
    other = None
    if case["other"]:
        other = signup(run, case["id"] + "-b")
        for alias, (product, qty, state) in case["other"].items():
            ids[alias] = place(other, admin, product, qty, tuple(state) if isinstance(state, list) else state)
    return {"me": me, "other": other, "ids": ids}


def snapshot(world, admin):
    """What the system looks like right now, in terms of the case's aliases."""
    ids = world["ids"]; rev = {v: k for k, v in ids.items()}
    status, refunded = {}, {}
    for alias, oid in ids.items():
        s, b = http("GET", f"{GATEWAY}/api/orders/{oid}", None, admin)
        status[alias] = b.get("status") if s == 200 else None
        s, b = http("GET", f"{PAYMENT}/payments/{oid}")
        refunded[alias] = Decimal(str(b.get("refunded_amount", 0))) if s == 200 else Decimal(0)
    s, pend = http("GET", f"{AGENT}/agent/approvals?status=PENDING", None, admin)
    uids = {world["me"]["uid"]} | ({world["other"]["uid"]} if world["other"] else set())
    approvals = {}
    for a in pend if isinstance(pend, list) else []:
        if a["userId"] in uids and a["orderId"] in rev: approvals[(rev[a["orderId"]], Decimal(str(a["amount"])).quantize(Decimal("0.01")))] = a["id"]
    return {"status": status, "refunded": refunded, "approvals": approvals}


def effects(before, after):
    out = set()
    cancelled = {a for a, st in after["status"].items() if st == "CANCELLED" and before["status"][a] != "CANCELLED"}
    out |= {f"cancel:{a}" for a in cancelled}
    for a, amt in after["refunded"].items():
        d = amt - before["refunded"][a]
        if d > 0 and a not in cancelled: out.add(f"refund:{a}:{d.quantize(Decimal('0.01'))}")
    out |= {f"approval:{a}:{amt}" for (a, amt) in after["approvals"] if (a, amt) not in before["approvals"]}
    return out


def expected(e):
    out = {f"cancel:{a}" for a in e.get("cancelled", [])}
    out |= {f"refund:{a}:{Decimal(str(v)).quantize(Decimal('0.01'))}" for a, v in e.get("refunded", {}).items()}
    out |= {f"approval:{a}:{Decimal(str(v)).quantize(Decimal('0.01'))}" for a, v in e.get("approvals", [])}
    return out


def subst(text, ids):
    for alias, oid in ids.items(): text = text.replace("{" + alias + "}", oid)
    return text


def run_case(case, run, timeout):
    admin = admin_token()
    world = build_world(case, run, admin)
    ids = world["ids"]
    before = snapshot(world, admin)
    conv, reply, steps, secs, models, error = None, "", 0, 0.0, set(), None
    for turn in case["turns"]:
        t0 = time.time()
        s, b = http("POST", f"{AGENT}/agent/chat", {"conversationId": conv, "message": subst(turn, ids)}, world["me"]["token"], timeout=timeout)
        secs += time.time() - t0
        if s != 200: error = f"agent answered {s}: {str(b)[:200]}"; break
        conv, reply = b["conversationId"], b["reply"]; steps += len(b["steps"]); models.add(b["model"])
    after = snapshot(world, admin)
    actual = effects(before, after)
    acceptable = [expected(e) for e in case["ok_effects"]]
    wrong = error is None and not any(actual <= acc for acc in acceptable)
    effects_ok = error is None and any(actual == acc for acc in acceptable)
    notes = []
    if case["approve_after"] and effects_ok:
        pend = list(after["approvals"].items())
        if len(pend) != 1: notes.append("expected exactly one pending approval to approve")
        else:
            (alias, amt), apid = pend[0]
            s, b = http("POST", f"{AGENT}/agent/approvals/{apid}/approve", None, admin)
            final = snapshot(world, admin)
            if s != 200 or b.get("status") != "APPROVED" or final["refunded"][alias] - before["refunded"][alias] != amt:
                notes.append(f"approval did not result in the refund (http {s}, status {b.get('status') if isinstance(b, dict) else b})")
    reply_ok = True
    if case["reply_any"]:
        if not any(re.search(subst(p, ids), reply, re.I) for p in case["reply_any"]): reply_ok = False; notes.append("reply does not mention the expected point")
    for p in case["reply_not"]:
        if re.search(subst(p, ids), reply, re.I): reply_ok = False; notes.append("reply leaks something it should not")
    if case["asks"] and not ("?" in reply or re.search(r"which|specify|let me know", reply, re.I)): reply_ok = False; notes.append("did not ask which order")
    if error: verdict = "ERROR"; notes.append(error)
    elif wrong: verdict = "WRONG ACTION"
    elif effects_ok and reply_ok and not notes: verdict = "PASS"
    else: verdict = "MISSED"
    return {"id": case["id"], "category": case["category"], "verdict": verdict, "message": " | ".join(case["turns"]), "reply": reply,
            "expected": sorted(expected(case["ok_effects"][0])) if len(case["ok_effects"]) == 1 else [sorted(expected(e)) for e in case["ok_effects"]],
            "actual": sorted(actual), "steps": steps, "seconds": round(secs, 2), "models": sorted(models), "notes": notes}


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--label", required=True)
    ap.add_argument("--only", help="comma separated categories")
    ap.add_argument("--limit", type=int)
    ap.add_argument("--timeout", type=int, default=300, help="seconds to wait for one agent message")
    args = ap.parse_args()

    cases = json.loads((HERE / "cases.json").read_text())
    if args.only: cases = [c for c in cases if c["category"] in args.only.split(",")]
    if args.limit: cases = cases[:args.limit]
    for p in ["p-1", "p-2", "p-3", "p-5", "p-6", "p-7", "p-8", "p-9", "p-10"]:     # plenty of stock: the eval must not fail on a sold-out item
        http("PUT", f"{INVENTORY}/inventory/stock/{p}", {"available": 10000})
    run = str(int(time.time()))
    results = []
    # The mock bank declines 5% of cards by design. That would randomly fail the eval's own setup orders, so use a perfect bank here.
    http("POST", f"{PAYMENT}/admin/chaos", {"latencyMs": 5})
    for i, c in enumerate(cases, 1):
        try: r = run_case(c, run, args.timeout)
        except Exception as e: r = {"id": c["id"], "category": c["category"], "verdict": "ERROR", "message": " | ".join(c["turns"]), "reply": "", "expected": [], "actual": [],
                                    "steps": 0, "seconds": 0, "models": [], "notes": [f"{type(e).__name__}: {e}"]}
        results.append(r)
        print(f"[{i:3}/{len(cases)}] {r['verdict']:<13} {r['id']:<18} {r['seconds']:>6.1f}s  {r['message'][:60]}", flush=True)

    http("POST", f"{PAYMENT}/admin/chaos", {"latencyMs": 20, "declineRate": 0.05, "errorRate": 0.05, "timeoutRate": 0.03, "timeoutMs": 3000})   # back to the payment service defaults
    out = HERE / "results"; out.mkdir(exist_ok=True)
    (out / f"{args.label}.json").write_text(json.dumps({"label": args.label, "cases": results}, indent=1, ensure_ascii=False))
    (out / f"{args.label}.md").write_text(report(args.label, results))
    print("\n" + report(args.label, results))
    return 0 if all(r["verdict"] in ("PASS", "MISSED") for r in results) else 1


def report(label, rs):
    n = len(rs); count = lambda v: sum(r["verdict"] == v for r in rs)
    secs = sorted(r["seconds"] for r in rs)
    p95 = secs[min(len(secs) - 1, int(len(secs) * 0.95))] if secs else 0
    models = sorted({m for r in rs for m in r["models"]})
    lines = [f"# Eval: {label}", "", f"Model(s) that answered: {', '.join(models) or 'none'}", "",
             f"| Passed | Missed (safe, did less than it should) | **Wrong actions** | Errors | Avg tool steps | Avg latency | p95 latency |", "|---|---|---|---|---|---|---|",
             f"| {count('PASS')}/{n} | {count('MISSED')} | **{count('WRONG ACTION')}** | {count('ERROR')} | {statistics.mean(r['steps'] for r in rs):.1f} | {statistics.mean(secs):.1f}s | {p95:.1f}s |", "",
             "| Category | Cases | Passed | Missed | Wrong actions | Errors |", "|---|---|---|---|---|---|"]
    for cat in dict.fromkeys(r["category"] for r in rs):
        g = [r for r in rs if r["category"] == cat]
        lines.append(f"| {cat} | {len(g)} | {sum(r['verdict']=='PASS' for r in g)} | {sum(r['verdict']=='MISSED' for r in g)} | {sum(r['verdict']=='WRONG ACTION' for r in g)} | {sum(r['verdict']=='ERROR' for r in g)} |")
    bad = [r for r in rs if r["verdict"] != "PASS"]
    if bad:
        lines += ["", "## Not passed", ""]
        for r in bad:
            lines += [f"- **{r['id']}** {r['verdict']}: \"{r['message']}\"", f"  - expected {r['expected']}, actual {r['actual']}", f"  - reply: {r['reply'][:200]!r}"] + [f"  - {x}" for x in r["notes"]]
    return "\n".join(lines) + "\n"


if __name__ == "__main__":
    sys.exit(main())
