/* Tiny animation toolkit: a step Player + a sequence-diagram renderer. No dependencies, works offline. */
(function (global) {
  'use strict';

  function Player(opts) {
    // opts: { steps: [...], onStep(step, i, total), mount: element for controls }
    var self = this, i = 0, timer = null, speed = 1600;
    self.steps = opts.steps;
    var bar = document.createElement('div');
    bar.className = 'controls';
    bar.innerHTML =
      '<button class="btn" data-a="reset" aria-label="Back to start">⟲ Reset</button>' +
      '<button class="btn" data-a="prev" aria-label="Previous step">◀ Back</button>' +
      '<button class="btn primary" data-a="play" aria-label="Play or pause">▶ Play</button>' +
      '<button class="btn" data-a="next" aria-label="Next step">Next ▶</button>' +
      '<span class="label" style="margin-left:8px">Speed</span>' +
      '<span class="seg" role="group" aria-label="Speed">' +
        '<button data-s="2600" aria-pressed="false">Slow</button>' +
        '<button data-s="1600" aria-pressed="true">Normal</button>' +
        '<button data-s="800" aria-pressed="false">Fast</button></span>' +
      '<span class="stepinfo" aria-live="off"></span>';
    opts.mount.innerHTML = '';
    opts.mount.appendChild(bar);
    var playBtn = bar.querySelector('[data-a=play]'), info = bar.querySelector('.stepinfo');

    function render() {
      info.textContent = 'Step ' + (i + 1) + ' of ' + self.steps.length;
      bar.querySelector('[data-a=prev]').disabled = i === 0;
      bar.querySelector('[data-a=next]').disabled = i === self.steps.length - 1;
      opts.onStep(self.steps[i], i, self.steps.length);
    }
    function pause() { if (timer) { clearInterval(timer); timer = null; } playBtn.textContent = '▶ Play'; }
    function play() {
      if (i >= self.steps.length - 1) i = 0;
      render();
      playBtn.textContent = '❚❚ Pause';
      timer = setInterval(function () {
        if (i >= self.steps.length - 1) { pause(); return; }
        i++; render();
      }, speed);
    }
    bar.addEventListener('click', function (e) {
      var b = e.target.closest('button'); if (!b) return;
      if (b.dataset.s) {
        speed = +b.dataset.s;
        bar.querySelectorAll('[data-s]').forEach(function (x) { x.setAttribute('aria-pressed', x === b ? 'true' : 'false'); });
        if (timer) { pause(); play(); }
        return;
      }
      var a = b.dataset.a;
      if (a === 'play') { timer ? pause() : play(); }
      else if (a === 'next') { pause(); if (i < self.steps.length - 1) i++; render(); }
      else if (a === 'prev') { pause(); if (i > 0) i--; render(); }
      else if (a === 'reset') { pause(); i = 0; render(); }
    });
    document.addEventListener('keydown', function (e) {
      if (/INPUT|TEXTAREA/.test(document.activeElement.tagName)) return;
      if (e.key === 'ArrowRight') { pause(); if (i < self.steps.length - 1) i++; render(); }
      if (e.key === 'ArrowLeft') { pause(); if (i > 0) i--; render(); }
      if (e.key === ' ' && document.activeElement.tagName !== 'BUTTON') { e.preventDefault(); timer ? pause() : play(); }
    });
    self.destroy = function () { pause(); bar.remove(); };
    self.reset = function () { pause(); i = 0; render(); };
    render();
  }

  /* ---- Sequence diagram -------------------------------------------------
     scenario = { participants: ['Client', ...], steps: [
        { from: 0, to: 1, text: 'POST /login', kind: 'req'|'ok'|'err'|'warn'|'note',
          title: 'short heading', caption: 'plain-language explanation', panel: '<html>' } ] }
     A step with from === to draws a note box. */
  var SVGNS = 'http://www.w3.org/2000/svg';
  function el(name, attrs, text) {
    var n = document.createElementNS(SVGNS, name);
    for (var k in attrs) n.setAttribute(k, attrs[k]);
    if (text != null) n.textContent = text;
    return n;
  }
  function wrap(text, max) {
    var words = text.split(' '), lines = [], cur = '';
    words.forEach(function (w) { if ((cur + ' ' + w).trim().length > max) { lines.push(cur); cur = w; } else cur = (cur + ' ' + w).trim(); });
    if (cur) lines.push(cur);
    return lines;
  }
  function drawSequence(svg, scenario, upto) {
    var P = scenario.participants, W = 900, left = 90, right = W - 90;
    var gap = (right - left) / (P.length - 1), x = P.map(function (_, i) { return left + gap * i; });
    var rowH = 52, top = 64, H = top + (upto + 1) * rowH + 24;
    svg.setAttribute('viewBox', '0 0 ' + W + ' ' + H);
    svg.innerHTML = '';
    var defs = el('defs', {});
    ['req', 'ok', 'err', 'warn'].forEach(function (k) {
      var m = el('marker', { id: 'ah-' + k, viewBox: '0 0 10 10', refX: 9, refY: 5, markerWidth: 7, markerHeight: 7, orient: 'auto-start-reverse' });
      var p = el('path', { d: 'M0,0 L10,5 L0,10 z' }); p.setAttribute('class', 't-' + k); m.appendChild(p); defs.appendChild(m);
    });
    svg.appendChild(defs);
    P.forEach(function (name, i) {
      svg.appendChild(el('line', { x1: x[i], y1: 44, x2: x[i], y2: H - 8, class: 'life' }));
      svg.appendChild(el('rect', { x: x[i] - 62, y: 8, width: 124, height: 32, rx: 8, class: 'pbox' }));
      svg.appendChild(el('text', { x: x[i], y: 29, 'text-anchor': 'middle', class: 'ptext' }, name));
    });
    for (var i = 0; i <= upto; i++) {
      var s = scenario.steps[i], y = top + i * rowH + 20, g = el('g', { class: i === upto ? 'cur' : 'past' });
      var kind = s.kind || 'req';
      if (s.from === s.to || kind === 'note') {
        var lines = wrap(s.text, 34), w = 250, h = 14 * lines.length + 12, cx = x[s.from];
        var nx = Math.min(Math.max(cx - w / 2, 8), W - w - 8);
        var ng = el('g', { class: 'note' });
        ng.appendChild(el('rect', { x: nx, y: y - h / 2 - 2, width: w, height: h, rx: 8 }));
        lines.forEach(function (ln, li) { ng.appendChild(el('text', { x: nx + w / 2, y: y - h / 2 + 12 + li * 14, 'text-anchor': 'middle' }, ln)); });
        g.appendChild(ng);
      } else {
        var dir = x[s.to] > x[s.from] ? 1 : -1, x1 = x[s.from] + 4 * dir, x2 = x[s.to] - 4 * dir;
        var line = el('line', { x1: x1, y1: y, x2: x2, y2: y, class: 'msg ' + kind, 'marker-end': 'url(#ah-' + kind + ')' });
        if (kind === 'err' || kind === 'warn') line.setAttribute('stroke-dasharray', kind === 'err' ? '0' : '5 3');
        g.appendChild(line);
        var mid = (x1 + x2) / 2, lines2 = wrap(s.text, Math.max(18, Math.floor(Math.abs(x2 - x1) / 6.6)));
        lines2.forEach(function (ln, li) {
          g.appendChild(el('text', { x: mid, y: y - 7 - (lines2.length - 1 - li) * 13, 'text-anchor': 'middle', class: 't-' + kind }, ln));
        });
      }
      svg.appendChild(g);
    }
  }

  /* Wires a full sequence page: scenario buttons + player + diagram + caption + side panel. */
  function sequencePage(cfg) {
    // cfg: { scenarios: {id:{label, ...}}, order: [ids], root: element, defaultId }
    var root = cfg.root, current = null, player = null;
    root.innerHTML =
      '<div class="row" style="margin-bottom:6px"><span class="label">Scenario</span><span class="seg" id="scn" role="group" aria-label="Scenario"></span></div>' +
      '<div id="ctl"></div>' +
      '<div class="caption" id="cap" aria-live="polite"></div>' +
      '<div class="grid2" style="grid-template-columns: 1.6fr 1fr">' +
        '<div class="card"><svg class="seq" id="svg" role="img" aria-label="Sequence diagram"></svg></div>' +
        '<div class="card panel" id="panel"></div></div>';
    var scn = root.querySelector('#scn');
    cfg.order.forEach(function (id) {
      var b = document.createElement('button'); b.textContent = cfg.scenarios[id].label; b.dataset.id = id; b.setAttribute('aria-pressed', 'false'); scn.appendChild(b);
    });
    function select(id) {
      current = cfg.scenarios[id];
      scn.querySelectorAll('button').forEach(function (b) { b.setAttribute('aria-pressed', b.dataset.id === id ? 'true' : 'false'); });
      if (player) player.destroy();
      player = new Player({
        steps: current.steps, mount: root.querySelector('#ctl'),
        onStep: function (s, i) {
          drawSequence(root.querySelector('#svg'), current, i);
          root.querySelector('#cap').innerHTML = '<b>' + (s.title || '') + '</b>' + s.caption;
          root.querySelector('#panel').innerHTML = s.panel || '';
        }
      });
    }
    scn.addEventListener('click', function (e) { var b = e.target.closest('button'); if (b) select(b.dataset.id); });
    select(cfg.defaultId || cfg.order[0]);
  }

  global.Anim = { Player: Player, drawSequence: drawSequence, sequencePage: sequencePage };
})(window);
