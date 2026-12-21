/* ===========================================================================
   STRIDE — settings, shared by every interface.
   ---------------------------------------------------------------------------
   One document, injected into whichever UI is up.

   **Why it brings its own look rather than inheriting.** It was written when
   the console had several interfaces with no palette in common, so it is
   self-contained and every selector is prefixed `sx-`, which also means it
   cannot collide with the host document's styles. It looks the same in the
   Dark and the Light theme, the same call an OS makes for its settings.

   Everything is read from and written to the Kotlin bridge immediately — there
   is no Save button and nothing is held here. A console that loses a setting
   because somebody walked away from a form is a console that lies about its own
   configuration.
   =========================================================================== */
(function (global) {
  'use strict';

  var S = null;          // last settings object from the bridge
  var root = null;
  var shadowHost = null;
  var poll = null;

  function bridge() { return global.Stride; }

  /* The zone arithmetic lives in stride-core.js, which every interface loads
     before this one — see the block above ZONES there for why the page has a
     copy at all. Reached through a helper rather than destructured at load
     time so that a core that failed to parse produces a settings screen with
     no zone preview, rather than no settings screen. */
  function core() { return global.STRIDE || {}; }
  /* `override` is the walker's own measured maximum, 0 for "use the formula".
     Optional on both of these so the callers that do not have a person in
     hand still read as they did. */
  function maxPulse(age, override) {
    return core().maxPulse ? core().maxPulse(age, override || 0) : 0;
  }
  function zoneFloors(p) {
    return core().zoneFloorsFor
      ? core().zoneFloorsFor(p.age || 0, p.resting_hr || 0, p.max_hr || 0) : [];
  }
  var ZONE_COLOURS = (core().ZONES || []).map(function (z) { return z.colour; });
  var ZONE_NAMES = (core().ZONES || []).map(function (z) { return z.name; });
  function has(fn) { try { return typeof bridge()[fn] === 'function'; } catch (e) { return false; } }

  function load() {
    try { S = JSON.parse(bridge().settingsJson()); } catch (e) { S = S || {}; }
    return S;
  }

  function save(key, value) {
    try { bridge().saveSetting(key, String(value)); } catch (e) {}
    S[key] = value;
  }

  /* ---- styles ------------------------------------------------------------ */
  var CSS = [
    ':host{all:initial}',
    /* The palette, as variables so the Light theme can restate it: the same
       values as hud.html's `:root` and `html.light`. Set on .sx-root, not
       :root, because on Chromium 51 there is no shadow root and these would
       otherwise be the page's. */
    '.sx-root{--sx-bg:#050b1f;--sx-ink:#eaf0ff;--sx-dim:#7f92c4;--sx-faint:#44548a;',
    '  --sx-accent:#39e0ff;--sx-warm:#ff9d3c;--sx-good:#5dff9b;--sx-alert:#ff5c7a;',
    '  --sx-line:#1e3068;--sx-warn-ink:#ffc4cf;--sx-kb:#081127;',
    '  --sx-accent-rgb:57,224,255;--sx-panel-rgb:22,37,90;--sx-bg-rgb:5,11,31;--sx-line-rgb:30,48,104;',
    '  --sx-glow-rgb:28,58,140;--sx-bg1-rgb:10,21,51;--sx-good-rgb:93,255,155;',
    '  --sx-alert-rgb:255,92,122;--sx-warm-rgb:255,157,60}',
    '.sx-root.sx-light{--sx-bg:#eef1f6;--sx-ink:#0e1a36;--sx-dim:#4f5f85;--sx-faint:#8693b2;',
    '  --sx-accent:#0791bd;--sx-warm:#e2760a;--sx-good:#119a52;--sx-alert:#d6304f;',
    '  --sx-line:#c7d0e2;--sx-warn-ink:#b0213f;--sx-kb:#e3e8f1;',
    '  --sx-accent-rgb:7,145,189;--sx-panel-rgb:255,255,255;--sx-bg-rgb:255,255,255;--sx-line-rgb:199,208,226;',
    '  --sx-glow-rgb:190,218,250;--sx-bg1-rgb:238,241,246;--sx-good-rgb:17,154,82;',
    '  --sx-alert-rgb:214,48,79;--sx-warm-rgb:226,118,10}',
    '.sx-root{position:absolute;top:0;right:0;bottom:0;left:0;display:flex;',
    '  background:var(--sx-bg);color:var(--sx-ink);',
    '  font-family:"Helvetica Neue",Arial,sans-serif;-webkit-font-smoothing:antialiased;',
    '  user-select:none;-webkit-tap-highlight-color:rgba(0,0,0,0)}',

    /* SCOPED, and it matters. This stylesheet is written to be contained by a
       shadow root — see the `:host` rule above and `attachShadow` in open() —
       and inside one, `*` and `button` could not reach the page.

       Chromium 51 has no attachShadow. Shadow DOM v1 shipped in Chrome 53 and
       this console's WebView is 51.0.2704.91, so open() falls back to mounting
       in the ordinary document and every rule here is global. A bare
       `button{border:none;background:none}` therefore stripped the background
       and border off every button in the HUD — the speed and incline keys, the
       fan, COOL DOWN — from the moment Settings was first opened until the
       page was reloaded. It looked like a rendering fault on the treadmill and
       it was this line.

       So containment is by construction now rather than by a feature the
       machine does not have. Specificity is deliberately unchanged *relative
       to the .sx-* rules below*: `.sx-b` is one class, and it is declared
       before them, so `.sx-pill`, `.sx-nav`, `.sx-close`, `.sx-sw` and
       `.sx-seg button` all still win exactly as they did when this was a bare
       element selector. See el(), which marks every button it makes. */
    '.sx-root,.sx-root *{margin:0;padding:0;box-sizing:border-box}',
    '.sx-b{font-family:inherit;outline:none;border:none;background:none;',
    /* The leak ran both ways. Every button on this screen has been getting
       `margin:0 8px` from the *page's* `button{}` rule — the rail pills, CLOSE
       and the action pills are all spaced by a number that belongs to the HUD
       and was never written here. Sealing the boundary takes that away and
       moves the rail 8px, so it is stated explicitly instead. Same value, now
       on purpose; `.sx-kb-row button` and `.sx-step button` still override it
       with their own 4px and 2px. */
    '  margin:0 8px;',
    '  -webkit-tap-highlight-color:rgba(0,0,0,0)}',
    '.sx-root::before{content:"";position:absolute;top:0;right:0;bottom:0;left:0;pointer-events:none;',
    '  background:radial-gradient(ellipse 900px 520px at 50% 44%,',
    '  rgba(var(--sx-glow-rgb),.55) 0%,rgba(var(--sx-bg1-rgb),.25) 45%,transparent 72%)}',

    '.sx-rail{position:relative;z-index:2;flex:none;width:302px;height:100%;',
    '  border-right:1px solid var(--sx-line);padding:26px 0 0;display:flex;flex-direction:column}',
    '.sx-title{padding:0 30px 22px;font-size:34px;font-weight:200;letter-spacing:.02em}',
    '.sx-navs{flex:1;overflow:hidden}',
    /* Geometry stated, for the reason given at .sx-person: the HUD's
       `button{flex:1;max-width:160px;height:76px;border-radius:30px}` reaches
       this on Chromium 51. Clamped to 160px the longer names wrapped onto two
       lines and ran out past the highlight behind them (owner, 11 Dec 2026),
       so the item now spans the rail, inset 12px, with its own corners. */
    '.sx-nav{display:flex;align-items:center;flex:none;width:278px;max-width:none;height:62px;',
    '  margin:0 12px 4px;border-radius:16px;padding:0 18px;white-space:nowrap;',
    '  background:none;border:none;color:var(--sx-dim);font-size:19px;font-weight:300;',
    '  text-align:left;border-left:3px solid transparent}',
    '.sx-nav .sx-ic{width:26px;height:26px;flex:none;opacity:.75;margin-right:16px}',
    '.sx-nav.sx-on{color:var(--sx-ink);border-left-color:var(--sx-accent);background:rgba(var(--sx-accent-rgb),.09)}',
    '.sx-nav.sx-on .sx-ic{opacity:1}',
    '.sx-nav.sx-down{background:rgba(var(--sx-accent-rgb),.14)}',
    /* The console has a bottom bezel and a finger needs somewhere to land that
       is not the edge of the glass. */
    '.sx-foot{padding:20px 30px 34px}',
    '.sx-close{width:100%;height:78px;border-radius:20px;background:rgba(var(--sx-accent-rgb),.14);',
    '  border:2px solid var(--sx-accent);color:var(--sx-ink);font-size:19px;letter-spacing:.16em}',
    '.sx-close.sx-down{transform:scale(.98)}',

    '.sx-panel{position:relative;z-index:2;flex:1;height:100%;padding:34px 40px 0 44px;overflow:hidden}',
    '.sx-pane{display:none;height:100%;flex-direction:column}',
    '.sx-pane.sx-on{display:flex}',
    '.sx-h{font-size:38px;font-weight:200}',
    '.sx-sub{margin-top:9px;color:var(--sx-dim);font-size:17px;font-weight:300;line-height:1.45;max-width:820px}',
    /* padding-bottom, not a spacer: it scrolls with the content, so the last
       row can always be brought clear of the bezel instead of resting under it. */
    '.sx-scroll{margin-top:24px;flex:1;overflow-y:auto;padding-right:14px;padding-bottom:46px;',
    '  -webkit-overflow-scrolling:touch}',
    '.sx-scroll::-webkit-scrollbar{width:8px}',
    '.sx-scroll::-webkit-scrollbar-thumb{background:var(--sx-line);border-radius:4px}',

    '.sx-row{display:flex;align-items:center;min-height:84px;padding:16px 0;',
    '  border-bottom:1px solid rgba(var(--sx-line-rgb),.6)}',
    '.sx-row:last-child{border-bottom:none}',
    '.sx-lbl{flex:1;min-width:0;margin-right:20px}',
    '.sx-n{font-size:20px;font-weight:300}',
    '.sx-d{margin-top:5px;font-size:14px;color:var(--sx-faint);line-height:1.4}',
    '.sx-ctl{flex:none}',
    '.sx-group{margin-top:30px}',
    '.sx-gh{font-size:13px;letter-spacing:.2em;text-transform:uppercase;color:var(--sx-faint);padding-bottom:6px}',

    '.sx-sw{width:96px;height:52px;border-radius:26px;background:rgba(var(--sx-line-rgb),.9);',
    '  border:2px solid var(--sx-line);position:relative;transition:.16s}',
    '.sx-sw i{position:absolute;top:4px;left:4px;width:40px;height:40px;border-radius:50%;',
    '  background:var(--sx-faint);transition:.16s}',
    '.sx-sw.sx-on{background:rgba(var(--sx-accent-rgb),.22);border-color:var(--sx-accent)}',
    '.sx-sw.sx-on i{left:48px;background:var(--sx-accent)}',

    '.sx-seg{display:flex;border:2px solid var(--sx-line);border-radius:16px;overflow:hidden}',
    /* Sealed like .sx-nav: the HUD's button rule capped each segment at 160px
       and rounded it, so "Board only" wrapped and the chosen one was a pill
       inside the box rather than a filled segment. */
    '.sx-seg button{flex:none;max-width:none;margin:0;border-radius:0;white-space:nowrap;',
    '  height:56px;padding:0 22px;background:none;border:none;color:var(--sx-dim);',
    '  font-size:17px;font-weight:300;border-right:1px solid var(--sx-line)}',
    '.sx-seg button:last-child{border-right:none}',
    '.sx-seg button.sx-on{background:rgba(var(--sx-accent-rgb),.16);color:var(--sx-ink)}',

    '.sx-step{display:flex;align-items:center}',
    '.sx-step button{margin:0 2px}',
    '.sx-step button{width:60px;height:56px;border-radius:14px;background:rgba(var(--sx-panel-rgb),.5);',
    '  border:2px solid var(--sx-line);color:var(--sx-ink);font-size:26px;font-weight:200}',
    '.sx-step button.sx-down{background:rgba(var(--sx-accent-rgb),.2)}',
    '.sx-step .sx-v{min-width:128px;text-align:center;font-size:24px;font-weight:300}',
    '.sx-step .sx-v small{font-size:15px;color:var(--sx-dim);margin-left:5px}',

    '.sx-fld{height:56px;min-width:300px;padding:0 18px;border-radius:14px;',
    '  background:rgba(var(--sx-bg-rgb),.7);border:2px solid var(--sx-line);color:var(--sx-ink);',
    '  font-size:18px;font-weight:300;font-family:inherit;user-select:text}',
    '.sx-fld.sx-short{min-width:132px}',
    '.sx-fld:focus{border-color:var(--sx-accent)}',

    '.sx-pill{height:56px;padding:0 26px;border-radius:16px;background:rgba(var(--sx-panel-rgb),.5);',
    '  border:2px solid var(--sx-line);color:var(--sx-ink);font-size:16px;letter-spacing:.1em}',
    '.sx-pill.sx-down{transform:scale(.98);background:rgba(var(--sx-accent-rgb),.2)}',
    '.sx-pill.sx-go{border-color:var(--sx-accent);background:rgba(var(--sx-accent-rgb),.16)}',
    '.sx-pill.sx-warn{border-color:var(--sx-alert);color:var(--sx-warn-ink)}',

    '.sx-state{display:inline-flex;align-items:center;font-size:15px;color:var(--sx-dim)}',
    '.sx-dot{width:10px;height:10px;border-radius:50%;background:var(--sx-faint);flex:none;margin-right:9px}',
    '.sx-dot.sx-ok{background:var(--sx-good);box-shadow:0 0 12px rgba(var(--sx-good-rgb),.7)}',
    '.sx-dot.sx-bad{background:var(--sx-alert);box-shadow:0 0 12px rgba(var(--sx-alert-rgb),.6)}',
    '.sx-dot.sx-busy{background:var(--sx-warm);animation:sxp 1s infinite}',
    '@keyframes sxp{0%,100%{opacity:1}50%{opacity:.25}}',

    '.sx-people{display:flex;flex-wrap:wrap;margin-top:6px}',
    '.sx-person{width:200px;margin:0 16px 16px 0;padding:18px 14px 14px;border-radius:22px;text-align:center;',
    /* Geometry stated rather than inherited. This card is a <button>, and the
       HUD's own `button{flex:1;max-width:160px;height:76px}` reaches it for the
       same reason the reset above used to reach the HUD: no shadow root on
       Chromium 51. Clamped to 76px the name and the "Coaching - console only"
       line fell out of the bottom of the card and collided with the next
       group's heading, which is what it looked like on the console.
       The rail's items and the Interface cards are sealed the same way
       (11 Dec 2026); see .sx-nav and .sx-uicard. */
    '  flex:none;max-width:none;height:auto;',
    '  background:rgba(var(--sx-panel-rgb),.4);border:2px solid var(--sx-line);color:var(--sx-ink)}',
    '.sx-person.sx-on{border-color:var(--sx-accent);background:rgba(var(--sx-accent-rgb),.14)}',
    '.sx-av{width:64px;height:64px;border-radius:50%;margin:0 auto 12px;',
    '  background:rgba(var(--sx-accent-rgb),.14);border:2px solid var(--sx-line);display:flex;',
    '  align-items:center;justify-content:center;font-size:25px;font-weight:200;color:var(--sx-accent)}',
    '.sx-pn{font-size:20px;font-weight:300}',
    '.sx-pd{margin-top:5px;font-size:13px;color:var(--sx-faint);min-height:17px;line-height:1.35}',
    '.sx-person.sx-add{border-style:dashed;color:var(--sx-dim)}',
    '.sx-person.sx-add .sx-av{color:var(--sx-dim);font-size:32px}',

    '.sx-dev{display:flex;align-items:center;padding:18px 20px;margin-top:12px;',
    '  border-radius:18px;background:rgba(var(--sx-panel-rgb),.36);border:2px solid var(--sx-line)}',
    '.sx-dev.sx-on{border-color:var(--sx-accent);background:rgba(var(--sx-accent-rgb),.12)}',
    '.sx-dev .sx-dn{flex:1;min-width:0;margin-right:18px}',
    '.sx-dev .sx-pill{margin-left:18px}',
    '.sx-bpm{font-size:30px;font-weight:200;color:var(--sx-accent);min-width:104px;text-align:right}',
    '.sx-bpm small{font-size:13px;color:var(--sx-dim);margin-left:4px}',
    '.sx-empty{margin-top:14px;padding:26px;border-radius:18px;text-align:center;',
    '  border:2px dashed var(--sx-line);color:var(--sx-faint);font-size:16px;line-height:1.5}',

    '.sx-uis{display:flex;flex-wrap:wrap;margin-top:6px}',
    /* Same leak, same fix: clamped to 160x76 the card was smaller than the
       168x104 sketch inside it, which spilled out over its edges. Bigger now
       too, so the sketch reads as a picture of the screen. */
    '.sx-uicard{flex:none;max-width:none;height:auto;width:276px;margin:0 18px 18px 0;padding:16px 16px 20px;border-radius:22px;text-align:center;',
    '  background:rgba(var(--sx-panel-rgb),.4);border:2px solid var(--sx-line);color:var(--sx-ink)}',
    '.sx-uicard.sx-on{border-color:var(--sx-accent);background:rgba(var(--sx-accent-rgb),.14)}',
    '.sx-uicard.sx-soon{opacity:.34}',
    '.sx-uicard svg{display:block;width:240px;height:150px;border-radius:12px;margin:0 auto}',
    '.sx-un{margin-top:14px;font-size:18px;letter-spacing:.16em;text-transform:uppercase}',
    '.sx-ub{margin-top:6px;font-size:14px;color:var(--sx-faint);line-height:1.4;min-height:40px}',

    '.sx-kb{position:absolute;left:0;right:0;bottom:0;z-index:20;display:none;',
    '  background:var(--sx-kb);border-top:2px solid var(--sx-line);padding:16px 20px 20px}',
    '.sx-kb.sx-on{display:block}',
    '.sx-kb-peek{display:flex;align-items:center;margin:0 6px 14px;height:58px;',
    '  border-radius:14px;background:rgba(var(--sx-bg-rgb),.8);border:2px solid var(--sx-accent);',
    '  padding:0 18px;overflow:hidden}',
    '.sx-kb-peek .sx-kb-lbl{font-size:14px;color:var(--sx-faint);flex:none;margin-right:14px;',
    '  text-transform:uppercase;letter-spacing:.14em}',
    '.sx-kb-peek .sx-kb-val{font-size:22px;font-weight:300;color:var(--sx-ink);',
    '  white-space:nowrap;overflow:hidden}',
    '.sx-kb-peek .sx-kb-car{color:var(--sx-accent);font-weight:200}',
    '.sx-kb-row{display:flex;justify-content:center;margin-bottom:8px}',
    '.sx-kb-row button{height:62px;min-width:62px;margin:0 4px;border-radius:12px;',
    '  background:rgba(var(--sx-panel-rgb),.75);border:1px solid var(--sx-line);color:var(--sx-ink);',
    '  font-size:22px;font-weight:300}',
    '.sx-kb-row button.sx-down{background:rgba(var(--sx-accent-rgb),.28)}',
    '.sx-kb-row button.sx-wide{min-width:150px;font-size:16px;letter-spacing:.1em}',
    '.sx-kb-row button.sx-space{min-width:320px}',
    '.sx-kb-row button.sx-go{border-color:var(--sx-accent);background:rgba(var(--sx-accent-rgb),.18)}',
    '.sx-note{margin-top:20px;padding:18px 20px;border-radius:16px;',
    '  background:rgba(var(--sx-warm-rgb),.09);border-left:3px solid var(--sx-warm);',
    '  font-size:14px;color:var(--sx-dim);line-height:1.55}',
    '.sx-ro{font-size:19px;font-weight:300;color:var(--sx-dim)}',
    '.sx-ro b{color:var(--sx-ink);font-weight:300}',

    /* ---- the birthday picker ------------------------------------------
       Three steppers on one line, which only fits because they are narrower
       than the standard one: the control column of a settings row is 302px
       short of the pane and a full-width stepper is 248px on its own. The
       value boxes are sized to their widest content — "Sep" and a four-digit
       year — rather than to a shared minimum, or the day box wastes the room
       the year box needs.

       **No flexbox `gap` anywhere in here.** It is Chrome 84 and this console
       is Chromium 51 — see the header of stride-core.js. It does not fail
       loudly, it is simply ignored, so a layout built on it comes out with
       whatever spacing the margins happened to give and looks almost right on
       the machine while looking exactly right on the desktop it was written
       on. Margins do the spacing here, which is what the rest of this file
       already did. */
    '.sx-bday{display:flex;flex-direction:column;align-items:flex-end}',
    '.sx-bday-line{display:flex;align-items:center}',
    '.sx-step-sm button{width:46px;height:50px;border-radius:11px;font-size:24px;margin:0 2px}',
    '.sx-step-sm .sx-v{min-width:76px;font-size:21px}',
    '.sx-step-sm .sx-v small{display:block;margin:0;font-size:12px}',
    /* The derived age and CLEAR share a line under the steppers. CLEAR is
       hidden rather than disabled when there is nothing to clear — a dead
       button on a touch screen is a thing people press twice.

       The top margin is on this rather than on .sx-bday as a flex gap, and
       the row's own left margin keeps the age text off the stepper above it
       without needing one either. */
    '.sx-bday-foot{display:flex;align-items:center;margin-top:10px}',
    '.sx-bday-foot .sx-ro{margin-right:6px}'
  ].join('');

  /* ---- tiny DOM helpers -------------------------------------------------- */
  function el(tag, cls, html) {
    var e = document.createElement(tag);
    /* Every button this screen makes is marked, because the reset that gives
       them their flat look is written against `.sx-b` rather than against the
       `button` element — see the note beside it in CSS. One place, so no
       caller has to remember. */
    if (tag === 'button') cls = cls ? 'sx-b ' + cls : 'sx-b';
    if (cls) e.className = cls;
    if (html != null) e.innerHTML = html;
    return e;
  }

  /* Presses fire on touchstart for the same reason the rest of the console
     does — `click` waits for touch-end plus gesture disambiguation, which reads
     as an ignored press. Mouse events too, so this is usable in a browser. */
  function press(e, fn) {
    if (!e) return e;
    var done = false;
    e.addEventListener('touchstart', function (ev) {
      done = true; e.classList.add('sx-down'); fn(ev); ev.preventDefault();
    }, { passive: false });
    var up = function () { e.classList.remove('sx-down'); };
    e.addEventListener('touchend', up);
    e.addEventListener('touchcancel', up);
    e.addEventListener('click', function (ev) { if (!done) fn(ev); });
    return e;
  }

  function row(name, desc, ctl) {
    // The keyboard covers the row it is editing, so the control needs to carry
    // its own name into the preview.
    if (ctl && ctl.classList && ctl.classList.contains('sx-fld')) ctl.sxLabel = name;
    if (ctl && ctl.querySelector) {
      var inner = ctl.querySelector('.sx-fld');
      if (inner) inner.sxLabel = name;
    }
    var r = el('div', 'sx-row');
    var l = el('div', 'sx-lbl');
    l.appendChild(el('div', 'sx-n', name));
    if (desc) l.appendChild(el('div', 'sx-d', desc));
    r.appendChild(l);
    var c = el('div', 'sx-ctl');
    c.appendChild(ctl);
    r.appendChild(c);
    return r;
  }

  function toggle(key, initial, onChange) {
    var t = el('div', 'sx-sw' + (initial ? ' sx-on' : ''), '<i></i>');
    press(t, function () {
      var on = !t.classList.contains('sx-on');
      t.classList.toggle('sx-on', on);
      if (key) save(key, on);
      if (onChange) onChange(on);
    });
    return t;
  }

  function segment(key, options, current, onChange) {
    var s = el('div', 'sx-seg');
    options.forEach(function (o) {
      var b = el('button', o[0] === current ? 'sx-on' : '', o[1]);
      press(b, function () {
        [].forEach.call(s.children, function (c) { c.classList.remove('sx-on'); });
        b.classList.add('sx-on');
        if (key) save(key, o[0]);
        if (onChange) onChange(o[0]);
      });
      s.appendChild(b);
    });
    return s;
  }

  function stepper(key, value, min, max, inc, unit, dp, saveScale) {
    saveScale = saveScale || 1;
    /* Land the stored value on the ladder before it is ever shown. A metric
       store converted into imperial almost never sits on a rung — 4.988968
       km/h is 3.1004 mph — and stepping from there carries the remainder
       forward for ever, so a display reading 3.1 would save something that is
       not 3.1. Rounded to the step, the number on screen is the number kept. */
    value = Math.min(max, Math.max(min, Math.round(value / inc) * inc));
    value = Math.round(value * 100) / 100;
    var s = el('div', 'sx-step');
    var v = el('div', 'sx-v');
    var draw = function () {
      v.innerHTML = value.toFixed(dp || 0) + '<small>' + unit + '</small>';
    };
    var bump = function (d) {
      value = Math.min(max, Math.max(min, value + d * inc));
      // Floating point: 0.1 + 0.2 has no business reaching a settings store.
      value = Math.round(value * 100) / 100;
      draw();
      save(key, value / saveScale);
    };
    s.appendChild(press(el('button', '', '&minus;'), function () { bump(-1); }));
    s.appendChild(v);
    s.appendChild(press(el('button', '', '+'), function () { bump(1); }));
    draw();
    return s;
  }

  /* Days in a month, so 31 February cannot be stepped to. Mirrors
     HrZones.daysIn — the two are checked against each other by the settings
     suite in tools/uitest, because a date the page can produce and Kotlin
     rejects is a birthday that silently does not save. */
  function daysIn(y, m) {
    if (m === 2) return (y % 4 === 0 && (y % 100 !== 0 || y % 400 === 0)) ? 29 : 28;
    return (m === 4 || m === 6 || m === 9 || m === 11) ? 30 : 31;
  }

  var MONTHS = ['Jan','Feb','Mar','Apr','May','Jun',
                'Jul','Aug','Sep','Oct','Nov','Dec'];

  function pad2(n) { return (n < 10 ? '0' : '') + n; }

  /* Somebody's birthday, as three steppers, saving through setPersonBirthday
     rather than the global store the ordinary stepper writes to — it belongs
     to a person, not to the console.

     A date and not a number of years. An age typed once is right for at most
     a year and then wrong for ever, because nothing on a treadmill comes round
     to increment it; the date is the fact and the age is derived from it every
     time it is read. See Settings.Person.birthday.

     "Not set" is a real value and the one it ships in: CLEAR puts it back,
     because declining to give a treadmill your date of birth has to stay a
     supported answer. An unset picker opens at 1 July of the year that makes
     somebody forty, so nobody has to step forty years to reach themselves —
     the same midpoint the migration from the old stored ages uses.

     Three steppers rather than a calendar because this is a 302px rail on a
     treadmill, operated with one finger by somebody who may be standing on a
     belt, and a month grid is a precision target. Day clamps when the month
     changes under it: stepping 31 January to February gives 28, not a date
     that does not exist. */
  function birthdayPicker(p, onChange) {
    var wrap = el('div', 'sx-bday');
    var now = new Date();
    var set = /^\d{4}-\d{2}-\d{2}$/.test(p.birthday || '');
    var y, m, d;

    var reset = function () {
      if (set) {
        y = parseInt(p.birthday.slice(0, 4), 10);
        m = parseInt(p.birthday.slice(5, 7), 10);
        d = parseInt(p.birthday.slice(8, 10), 10);
      } else {
        /* Forty years back, mid-year. Not today's date forty years ago: a
           birthday that happens to be today makes the age flip the moment the
           screen is opened on the wrong side of midnight. */
        y = now.getFullYear() - 40; m = 7; d = 1;
      }
    };
    reset();

    /* The oldest and youngest the formula behind the zones means anything for.
       Outside it Kotlin clears the birthday rather than storing it, so the
       picker must not be able to reach there — a stepper that saves nothing is
       worse than one that stops. See HrZones.AGE_RANGE. */
    var minYear = now.getFullYear() - 100;
    var maxYear = now.getFullYear() - 13;

    var commit = function () {
      var max = daysIn(y, m);
      if (d > max) d = max;
      set = true;
      p.birthday = y + '-' + pad2(m) + '-' + pad2(d);
      try { S = JSON.parse(bridge().setPersonBirthday(p.name, p.birthday)); } catch (e) {}
      /* Kotlin is the authority on the derived age, not the page: it has the
         same calendar and it is what everything else reads. Take the stored
         person back rather than computing a second answer here. */
      var stored = null, i;
      for (i = 0; i < (S.people || []).length; i++) {
        if (S.people[i].name === p.name) stored = S.people[i];
      }
      if (stored) { p.age = stored.age; p.birthday = stored.birthday; }
      draw();
      if (onChange) onChange();
    };

    var unit = function (label, get, bump) {
      var s = el('div', 'sx-step sx-step-sm');
      var v = el('div', 'sx-v');
      v.sxDraw = function () {
        v.innerHTML = set ? get() + '<small>' + label + '</small>'
                          : '<small>' + label + '</small>';
      };
      s.appendChild(press(el('button', '', '&minus;'), function () { bump(-1); commit(); }));
      s.appendChild(v);
      s.appendChild(press(el('button', '', '+'), function () { bump(1); commit(); }));
      v.sxDraw();
      return s;
    };

    var dayU = unit('day', function () { return d; }, function (k) {
      var max = daysIn(y, m);
      d = d + k; if (d < 1) d = max; if (d > max) d = 1;
    });
    var monU = unit('month', function () { return MONTHS[m - 1]; }, function (k) {
      m = m + k; if (m < 1) m = 12; if (m > 12) m = 1;
    });
    var yearU = unit('year', function () { return y; }, function (k) {
      y = y + k; if (y < minYear) y = minYear; if (y > maxYear) y = maxYear;
    });

    var age = el('div', 'sx-ro');
    var clear = press(el('button', 'sx-pill', 'CLEAR'), function () {
      set = false;
      p.birthday = ''; p.age = 0;
      try { S = JSON.parse(bridge().setPersonBirthday(p.name, '')); } catch (e) {}
      reset();
      draw();
      if (onChange) onChange();
    });

    function draw() {
      [dayU, monU, yearU].forEach(function (u) {
        u.querySelector('.sx-v').sxDraw();
      });
      age.innerHTML = set && p.age
        ? '<b>' + p.age + '</b> years old'
        : 'not set';
      clear.style.display = set ? '' : 'none';
    }

    var line = el('div', 'sx-bday-line');
    line.appendChild(dayU);
    line.appendChild(monU);
    line.appendChild(yearU);
    wrap.appendChild(line);
    var foot = el('div', 'sx-bday-foot');
    foot.appendChild(age);
    foot.appendChild(clear);
    wrap.appendChild(foot);
    draw();
    return wrap;
  }

  /* Somebody's resting heart rate. Optional, and the console works without it
     — it is the difference between Karvonen zones and plain percent-of-max,
     not between having zones and not.

     CLEAR rather than stepping off the bottom. "Not set" has to stay reachable,
     because a resting rate nobody has measured must not be guessed at — a
     wrong one moves every zone boundary at once and does it silently — but the
     floor is 30 and the value lands at 60, so unsetting it by stepping was
     thirty-one presses on a treadmill. The birthday next to it already had a
     CLEAR and this did not, which is also just inconsistent.

     The first tap up lands at 60, the middle of the range rather than its
     floor, for the same reason the birthday opens at forty years back. */
  function rhrStepper(p, onChange) {
    var wrap = el('div', 'sx-bday');
    var s = el('div', 'sx-step');
    var v = el('div', 'sx-v');
    var value = p.resting_hr || 0;

    var clear = press(el('button', 'sx-pill', 'CLEAR'), function () {
      value = 0;
      commit();
    });

    var draw = function () {
      v.innerHTML = value >= 30
        ? value + '<small>bpm</small>' : '<small>not set</small>';
      clear.style.display = value >= 30 ? '' : 'none';
    };

    function commit() {
      draw();
      try { S = JSON.parse(bridge().setPersonRhr(p.name, value)); } catch (e) {}
      p.resting_hr = value;
      if (onChange) onChange();
    }

    var bump = function (k) {
      if (value < 30) value = k > 0 ? 60 : 0;
      else value = value + k;
      if (value > 100) value = 100;
      // Stepping off the bottom still clears, so the two ways out agree.
      if (value < 30) value = 0;
      commit();
    };

    s.appendChild(press(el('button', '', '&minus;'), function () { bump(-1); }));
    s.appendChild(v);
    s.appendChild(press(el('button', '', '+'), function () { bump(1); }));
    wrap.appendChild(s);
    var foot = el('div', 'sx-bday-foot');
    foot.appendChild(clear);
    wrap.appendChild(foot);
    draw();
    return wrap;
  }

  /* Somebody's own maximum heart rate, overriding the formula.

     Tanaka is a regression over a population and the spread around it is
     ±10-12 bpm, which is most of a zone — so anybody who has watched their own
     ceiling on a watch or in a test has better information than their birthday
     gives. It matters more here than it would on a percent-of-max console,
     because these boundaries are Karvonen: every one of them is a share of
     `max − resting`, so a few beats on the maximum moves the whole ladder.

     Same shape as the resting rate beside it — stepper, CLEAR, and "not set"
     reachable — for the same reasons, and because two controls that do the
     same kind of thing should not work differently. The first tap up lands on
     whatever the formula currently says rather than on the floor of the range:
     somebody opening this is adjusting an estimate, not entering a number from
     nothing, and 120 is ninety presses away from anywhere useful. */
  /* The fastest zone targeting may take this person's belt. Stored in km/h,
     shown and stepped in the walker's own unit on a native ladder (whole and
     half km/h, or half mph) for the reason the Treadmill speeds give: a
     converted ladder never lands on the number somebody wants. 0 is "the
     board's own maximum", shown as such, and CLEAR puts it back. The first
     press starts from a brisk run rather than the floor of the range.

     The console refuses the change while the belt moves; the value is read
     back from what it returns, so a refused press visibly does nothing. */
  function maxAutoStepper(p) {
    var wrap = el('div', 'sx-bday');
    var st = el('div', 'sx-step');
    var v = el('div', 'sx-v');
    var imperial = S.units === 'mi';
    var scale = imperial ? 0.621371 : 1;
    var unit = imperial ? 'mph' : 'km/h';
    var MIN = imperial ? 2 : 3, MAX = imperial ? 12 : 19, INC = 0.5;
    var ANCHOR = imperial ? 6 : 10;
    var value = (p.max_auto_kph || 0) * scale;
    if (value > 0) value = Math.min(MAX, Math.max(MIN, Math.round(value / INC) * INC));

    var clear = press(el('button', 'sx-pill', 'CLEAR'), function () {
      value = 0;
      commit();
    });
    var draw = function () {
      v.innerHTML = value > 0 ? value.toFixed(1) + '<small>' + unit + '</small>'
                              : '<small>belt max</small>';
      clear.style.display = value > 0 ? '' : 'none';
    };
    function commit() {
      try { S = JSON.parse(bridge().setPersonMaxAutoKph(p.name, value / scale)); } catch (e) {}
      var i;
      for (i = 0; i < (S.people || []).length; i++) {
        if (S.people[i].name === p.name) p.max_auto_kph = S.people[i].max_auto_kph || 0;
      }
      value = (p.max_auto_kph || 0) * scale;
      if (value > 0) value = Math.round(value / INC) * INC;
      draw();
    }
    var bump = function (k) {
      if (value <= 0) value = ANCHOR;
      else value = Math.min(MAX, Math.max(MIN, value + k * INC));
      value = Math.round(value * 100) / 100;
      commit();
    };
    st.appendChild(press(el('button', '', '&minus;'), function () { bump(-1); }));
    st.appendChild(v);
    st.appendChild(press(el('button', '', '+'), function () { bump(1); }));
    var line = el('div', 'sx-bday-line');
    line.appendChild(st);
    clear.style.marginLeft = '18px';
    line.appendChild(clear);
    wrap.appendChild(line);
    draw();
    return wrap;
  }

  function maxHrStepper(p, onChange) {
    var wrap = el('div', 'sx-bday');
    var st = el('div', 'sx-step');
    var v = el('div', 'sx-v');
    var value = p.max_hr || 0;
    var formula = core().maxPulse ? core().maxPulse(p.age || 0) : 0;
    var MIN = core().MAX_MIN || 120, MAX = core().MAX_MAX || 220;
    /* Where the first press starts from: the formula when there is one, the
       population middle's maximum when there is not. */
    var anchor = formula ||
      (core().maxPulse ? core().maxPulse(core().ASSUMED_AGE || 40) : 180);

    var clear = press(el('button', 'sx-pill', 'CLEAR'), function () {
      value = 0;
      commit();
    });

    var draw = function () {
      /* "not set" would usually be a lie: there is a maximum whether or not
         anybody typed one, it is just the formula's. So the unset state shows
         the number in use and says where it came from — and only says "not
         set" when there is genuinely no maximum at all, which is somebody
         with no birthday who has not typed one either. */
      v.innerHTML = value >= MIN
        ? value + '<small>bpm</small>'
        : (formula ? formula + '<small>from age</small>'
                   : '<small>not set</small>');
      clear.style.display = value >= MIN ? '' : 'none';
    };

    function commit() {
      draw();
      try { S = JSON.parse(bridge().setPersonMaxHr(p.name, value)); } catch (e) {}
      p.max_hr = value;
      if (onChange) onChange();
    }

    var bump = function (k) {
      if (value < MIN) {
        /* First press starts from the estimate being corrected and moves it —
           not from the floor of the range, which is ninety presses from
           anywhere useful, and not from the estimate unchanged, because a
           press of − that does not decrease anything reads as a dead button.

           With no birthday there is no estimate to correct, and this is then
           the only way the walker gets zones at all. Anchoring on the assumed
           age's maximum rather than on 120 means they are adjusting a
           plausible number rather than climbing out of a hole. */
        value = anchor + k;
      } else {
        value = value + k;
      }
      if (value > MAX) value = MAX;
      // Stepping off the bottom clears, so the two ways out agree.
      if (value < MIN) value = 0;
      commit();
    };

    st.appendChild(press(el('button', '', '&minus;'), function () { bump(-1); }));
    st.appendChild(v);
    st.appendChild(press(el('button', '', '+'), function () { bump(1); }));
    wrap.appendChild(st);
    var foot = el('div', 'sx-bday-foot');
    foot.appendChild(clear);
    wrap.appendChild(foot);
    draw();
    return wrap;
  }

  /* Escaping, for the handful of strings here that come from outside the
     console. A Bluetooth device names itself, that name goes into innerHTML on
     the heart rate screen, and "outside the console" means "whatever is
     advertising in radio range". Cheap insurance against a device called
     `<img onerror=…>`, and against a name with an ampersand in it simply
     rendering wrong. */
  function esc(s) {
    return String(s == null ? '' : s)
      .replace(/&/g, '&amp;').replace(/</g, '&lt;')
      .replace(/>/g, '&gt;').replace(/"/g, '&quot;');
  }

  /* What a stored password looks like from here. The console does not send
     the password itself — Settings.json() sends `mqtt_pass_set` instead — so
     this is a statement that one exists, never the thing itself. */
  var SECRET_MASK = '••••••••';

  function field(key, value, short, type) {
    var f = el('input', 'sx-fld' + (short ? ' sx-short' : ''));
    f.value = value == null ? '' : value;
    if (type) f.type = type;
    var secret = type === 'password';
    var hadOne = secret && f.value === SECRET_MASK;
    // readonly: the caret and the (never-appearing) system keyboard are both
    // noise here. The on-screen keyboard owns the value.
    f.setAttribute('readonly', 'readonly');
    // Saved when the keyboard closes, not per keystroke — a bridge call per
    // character would write a broker host of "1", "19", "192"… and try to
    // connect to each one.
    f.sxCommit = function () {
      var v = f.value.trim();
      // A password box that was left alone must not wipe the password. This
      // page is never given the stored one, so "empty" here means "nothing
      // was typed", not "clear it" — and putting the mask back keeps the
      // screen honest about the fact that one is still stored.
      if (secret && (v === '' || v === SECRET_MASK)) {
        if (hadOne) f.value = SECRET_MASK;
        return;
      }
      save(key, v);
    };
    press(f, function () {
      // Clear the mask before the keyboard opens, or the first thing typed
      // lands on the end of eight bullets and gets saved that way.
      if (secret && f.value === SECRET_MASK) f.value = '';
      openKeyboard(f);
    });
    return f;
  }

  function group(title) {
    var g = el('div', 'sx-group');
    if (title) g.appendChild(el('div', 'sx-gh', title));
    return g;
  }


  /* ---- on-screen keyboard ------------------------------------------------
     The console never shows the system one.

     It has an IME installed and enabled (AOSP LatinIME) but the activity runs
     under SYSTEM_UI_FLAG_FULLSCREEN | HIDE_NAVIGATION | IMMERSIVE_STICKY, and
     `dumpsys input_method` confirms `mInputShown=false` when a WebView field
     takes focus: the window never gives it room. Dropping immersive mode to
     get a keyboard would put the Android navigation bar across the bottom of a
     treadmill console for the sake of typing a name twice in its life.

     So the screen brings its own. It is also simply better here — sized for
     the panel, laid out for what actually gets typed (names, hostnames,
     passwords) and reachable at arm's length.
     -------------------------------------------------------------------- */
  var kb = null, kbTarget = null, kbShift = false;

  var KB_ROWS = [
    '1234567890'.split(''),
    'qwertyuiop'.split(''),
    'asdfghjkl'.split(''),
    'zxcvbnm'.split('')
  ];
  /* Everything a broker host, a topic prefix, a password or a tile URL
     realistically needs, and nothing else — a full symbol plane would be
     another shift layer to find.
     `{ } ? = &` are here for the tile template: `{z}/{x}/{y}` cannot be typed
     without braces, and a keyed provider's URL cannot be typed without the
     query characters. */
  var KB_SYMS = ['.', '-', '_', ':', '/', '@', '#', '!', '{', '}', '?', '=', '&'];

  function buildKeyboard() {
    if (kb) return kb;
    kb = el('div', 'sx-kb');
    var peek = el('div', 'sx-kb-peek');
    kb.appendChild(peek);

    var draw = function () {
      var v = kbTarget ? kbTarget.value : '';
      var label = (kbTarget && kbTarget.sxLabel) || '';
      // Password fields are dotted here too — the keyboard is at chest height
      // on a screen in a room, not on a phone held to your face.
      if (kbTarget && kbTarget.type === 'password') v = v.replace(/./g, '\u2022');
      peek.innerHTML =
        (label ? '<span class="sx-kb-lbl">' + label + '</span>' : '') +
        '<span class="sx-kb-val">' + v.replace(/</g, '&lt;') +
        '<span class="sx-kb-car">|</span></span>';
    };
    kb.sxDraw = draw;

    var type = function (ch) {
      if (!kbTarget) return;
      var max = parseInt(kbTarget.getAttribute('maxlength') || '0', 10);
      if (max && kbTarget.value.length >= max) return;
      kbTarget.value += ch;
      // Shift is a one-shot, as on every phone keyboard. Left latched it types
      // KEZ when you wanted Kez, and nothing on screen explains why.
      if (kbShift) { kbShift = false; paintCase(); }
      draw();
    };

    /* Names want a capital; hostnames and topic prefixes do not. Auto-shift
       only where a capital is the likely next character. */
    var autoShift = function () {
      kbShift = !!(kbTarget && kbTarget.sxCapitalise && !kbTarget.value.length);
      paintCase();
    };

    KB_ROWS.forEach(function (chars, i) {
      var r = el('div', 'sx-kb-row');
      chars.forEach(function (c) {
        var b = press(el('button', '', c), function () {
          type(kbShift && i > 0 ? c.toUpperCase() : c);
        });
        b.sxChar = c;
        r.appendChild(b);
      });
      if (i === 3) {
        r.insertBefore(press(el('button', 'sx-wide', 'SHIFT'), function () {
          kbShift = !kbShift;
          paintCase();
        }), r.firstChild);
        r.appendChild(press(el('button', 'sx-wide', 'DELETE'), function () {
          if (!kbTarget) return;
          kbTarget.value = kbTarget.value.slice(0, -1);
          draw();
        }));
      }
      kb.appendChild(r);
    });

    kb.sxAutoShift = autoShift;

    var last = el('div', 'sx-kb-row');
    KB_SYMS.forEach(function (c) {
      last.appendChild(press(el('button', '', c), function () { type(c); }));
    });
    last.appendChild(press(el('button', 'sx-space', 'space'), function () { type(' '); }));
    last.appendChild(press(el('button', 'sx-wide sx-go', 'DONE'), closeKeyboard));
    kb.appendChild(last);

    root.appendChild(kb);
    return kb;
  }

  function paintCase() {
    if (!kb) return;
    [].forEach.call(kb.querySelectorAll('.sx-kb-row button'), function (b) {
      if (b.sxChar && /[a-z]/i.test(b.sxChar)) {
        b.textContent = kbShift ? b.sxChar.toUpperCase() : b.sxChar;
      }
    });
  }

  function openKeyboard(input) {
    buildKeyboard();
    kbTarget = input;
    kb.sxAutoShift();
    kb.sxDraw();
    kb.classList.add('sx-on');
  }

  function closeKeyboard() {
    if (!kb) return;
    kb.classList.remove('sx-on');
    // Commit on close, the same moment a blur would have.
    if (kbTarget && kbTarget.sxCommit) kbTarget.sxCommit();
    kbTarget = null;
  }

  /* ---- sections ---------------------------------------------------------- */
  var ICONS = {
    people: 'M12 12a5 5 0 100-10 5 5 0 000 10zm-9 9a9 9 0 0118 0',
    hr: 'M12 21s-8-5.4-8-11a4.5 4.5 0 018-2.8A4.5 4.5 0 0120 10c0 5.6-8 11-8 11z',
    ha: 'M3 11l9-8 9 8M5 10v10h14V10',
    deck: 'M3 17h18M6 17l3-9h6l3 9M9 8V5h6v3',
    coach: 'M4 5h16v11H9l-5 4V5z',
    ui: 'M3 4h18v14H3zM3 9h18M9 9v9',
    screen: 'M3 4h18v12H3zM8 20h8M12 16v4',
    routes: 'M3 18l6-3 6 3 6-3V6l-6 3-6-3-6 3zM9 15V6M15 18V9',
    about: 'M12 22a10 10 0 100-20 10 10 0 000 20zM12 10v7M12 7h.01'
  };

  var SECTIONS = [
    ['people', 'Who walks',      paneWho],
    ['hr',     'Heart rate',     paneHeart],
    ['ha',     'Home Assistant', paneHa],
    ['deck',   'Treadmill',      paneDeck],
    ['routes', 'My routes',      paneRoutes],
    ['coach',  'Coach',          paneCoach],
    ['ui',     'Interface',      paneUi],
    ['screen', 'Display',        paneScreen],
    ['about',  'About',          paneAbout]
  ];

  function head(pane, title, sub) {
    pane.appendChild(el('div', 'sx-h', title));
    pane.appendChild(el('div', 'sx-sub', sub));
    var sc = el('div', 'sx-scroll');
    pane.appendChild(sc);
    return sc;
  }

  // --- who walks ---
  function paneWho(pane) {
    var sc = head(pane, 'Who walks',
      'Everyone who uses this treadmill. Each person keeps their own distance and ' +
      'history, and chooses whether any of it leaves the console.');

    var g = group('Household');
    var list = el('div', 'sx-people');
    g.appendChild(list);
    sc.appendChild(g);

    function drawPeople() {
      list.innerHTML = '';
      (S.people || []).forEach(function (p) {
        var c = el('button', 'sx-person' + (p.name === S.default_walker ? ' sx-on' : ''));
        var bits = [];
        bits.push(p.coached ? 'Coaching' : 'No coaching');
        // Being linked is a different fact from being published, and the one
        // people actually ask about: is this the same person Home Assistant
        // knows? Somebody with no link is not broken — they simply only exist
        // here, and saying so is better than leaving it to be guessed.
        bits.push(p.ha_person ? 'linked' : 'console only');
        c.innerHTML = '<div class="sx-av">' + p.name.charAt(0).toUpperCase() + '</div>' +
                      '<div class="sx-pn">' + p.name + '</div>' +
                      '<div class="sx-pd">' + bits.join(' · ') + '</div>';
        press(c, function () { editPerson(p); });
        list.appendChild(c);
      });
      var add = el('button', 'sx-person sx-add',
        '<div class="sx-av">+</div><div class="sx-pn">Add someone</div><div class="sx-pd"></div>');
      press(add, addPerson);
      list.appendChild(add);
    }

    /**
     * An inline field, not `prompt()`.
     *
     * `window.prompt` in an Android WebView does nothing at all unless the app
     * installs a WebChromeClient to handle `onJsPrompt` — it returns null and
     * the button appears dead. This console has no WebChromeClient, and adding
     * one to get a system dialog on a treadmill is the wrong trade anyway: the
     * dialog is sized for a phone and lands wherever it likes.
     */
    function addPerson() {
      detail.innerHTML = '';
      detail.appendChild(el('div', 'sx-gh', 'Add someone'));

      var input = el('input', 'sx-fld');
      input.setAttribute('placeholder', 'Name');
      input.setAttribute('maxlength', '20');
      input.setAttribute('autocomplete', 'off');

      var commit = function () {
        var name = input.value.trim();
        if (!name) return;
        try { S = JSON.parse(bridge().addPerson(name)); } catch (e) {}
        detail.innerHTML = '';
        drawPeople(); drawDefault(); drawHa();
      };
      input.setAttribute('readonly', 'readonly');
      input.sxCapitalise = true;
      input.sxCommit = function () {};
      press(input, function () { openKeyboard(input); });

      var wrap = el('div');
      wrap.style.cssText = 'display:flex;align-items:center';
      input.style.marginRight = '14px';
      wrap.appendChild(input);
      wrap.appendChild(press(el('button', 'sx-pill sx-go', 'ADD'), commit));

      detail.appendChild(row('Their name',
        'Everyone who walks gets their own totals. Coaching and recording are ' +
        'set per person once they are here.', wrap));

      // Straight into the keyboard — the only reason to be on this screen is
      // to type a name.
      openKeyboard(input);
    }

    /* Editing is a second tap on the card rather than a nested screen: there
       are only three things to change and one of them is "remove". */
    function editPerson(p) {
      detail.innerHTML = '';
      detail.appendChild(el('div', 'sx-gh', p.name));
      detail.appendChild(row('Home Assistant',
        p.ha_person
          ? 'Linked, so walks recorded here line up with the person Home '
            + 'Assistant already knows.'
          : 'Not linked. This person exists only on the console — recording '
            + 'them still works, it just creates a device with no matching '
            + 'person in Home Assistant.',
        el('div', 'sx-ro', p.ha_person
          ? '<b>' + p.ha_person + '</b>' : 'console only')));
      detail.appendChild(row('Coaching',
        'Send this walk to Home Assistant to be turned into words. The prompt there ' +
        'carries one person\'s weight and blood pressure, which is why this is per person.',
        toggle(null, p.coached, function (on) {
          try { S = JSON.parse(bridge().setPersonFlag(p.name, 'coached', on)); } catch (e) {}
          p.coached = on; drawPeople();
        })));
      /* Redrawn whenever either of the two below changes, because the
         sentence under "Zones" is about both of them together. */
      var zoneNote = el('div', 'sx-ro');
      var drawZones = function () {
        var floors = zoneFloors(p);
        if (!floors.length) {
          zoneNote.innerHTML = 'No birthday, so no zones. ' +
            'The coach still measures effort against this walk\'s own average.';
          return;
        }
        var bits = [], i;
        for (i = 1; i < floors.length; i++) {
          var top = i < floors.length - 1 ? (floors[i + 1] - 1)
                                          : maxPulse(p.age, p.max_hr);
          bits.push('<span style="color:' + ZONE_COLOURS[i] + '">&#9632;</span> ' +
            ZONE_NAMES[i] + ' <b>' + floors[i] + '&ndash;' + top + '</b>');
        }
        var mx = maxPulse(p.age, p.max_hr);
        zoneNote.innerHTML =
          (p.resting_hr ? 'Karvonen, on a reserve of ' + (mx - p.resting_hr) + ' bpm.'
                        : 'Percent of maximum. Add a resting rate for Karvonen.') +
          ' Maximum <b>' + mx + '</b>' +
          (p.max_hr ? ', yours.' : ', from your age.') +
          '<br>' + bits.join('<br>');
      };

      detail.appendChild(row('Date of birth',
        'Only used for heart-rate zones, and it is a date rather than an age ' +
        'because an age is right for a year and then wrong for ever. With it ' +
        'the coach can tell "taking it easy" from "working hard", and a walk ' +
        'can be steered to hold a zone. Without it the coach still tells ' +
        '"harder than earlier in this walk" and says so.',
        birthdayPicker(p, function () { drawZones(); drawPeople(); })));

      detail.appendChild(row('Resting heart rate',
        'Optional, and everything works without it. Measured lying still ' +
        'before getting up in the morning — not sitting down after a walk. ' +
        'With it the zones are built on your heart-rate reserve rather than ' +
        'on a flat share of maximum, which moves them to where the effort ' +
        'they name actually is, and the summary can estimate a VO2 max.',
        rhrStepper(p, function () { drawZones(); })));

      detail.appendChild(row('Maximum heart rate',
        'Worked out from your age unless you change it. The formula is a ' +
        'population average and real people sit ten to twelve beats either ' +
        'side of it, so if a watch or a test has told you your own number, ' +
        'that one is better. It moves every zone boundary, because each one ' +
        'is a share of the gap between this and your resting rate.',
        /* drawZones only — *not* drawPeople. Rebuilding the people list
           replaces this stepper's own buttons mid-press, and on the console
           three taps on − registered as one: the second and third landed on
           DOM that had just been thrown away. The birthday picker does call
           drawPeople, because an age is printed on the cards; a maximum is
           not. Same reason the resting rate beside it does not. */
        maxHrStepper(p, function () { drawZones(); })));

      detail.appendChild(row('Zones', 'What the three above work out to.', zoneNote));
      drawZones();

      /* The heart model is learned, not typed: there is nothing to set here,
         only something to see and, if it has learned the wrong person — a
         borrowed strap, a walk on somebody else's profile — throw away. The
         console refuses the reset while the belt moves, and says nothing
         back; the count simply does not change, which is the same quiet
         refusal the maximum stepper gives. */
      var modelWrap = el('div', 'sx-bday');
      var modelLine = el('div', 'sx-bday-line');
      var modelNote = el('div', 'sx-ro');
      var modelReset = press(el('button', 'sx-pill sx-warn', 'RESET'), function () {
        try { S = JSON.parse(bridge().resetPersonHrModel(p.name)); } catch (e) {}
        var i;
        for (i = 0; i < (S.people || []).length; i++) {
          if (S.people[i].name === p.name) {
            p.hr_model_walks = S.people[i].hr_model_walks || 0;
            p.hr_model_run_walks = S.people[i].hr_model_run_walks || 0;
            p.hr_model_grade_walks = S.people[i].hr_model_grade_walks || 0;
          }
        }
        drawModel();
      });
      modelReset.style.marginLeft = '18px';
      var drawModel = function () {
        var n = p.hr_model_walks || 0;
        var r = p.hr_model_run_walks || 0;
        var h = p.hr_model_grade_walks || 0;
        var bits = [];
        if (r > 0) bits.push(r + ' running');
        if (h > 0) bits.push(h + ' with hills');
        modelNote.innerHTML = n > 0
          ? 'Learned from <b>' + n + '</b> walk' + (n === 1 ? '' : 's') +
            (bits.length ? ' (' + bits.join(', ') + ')' : '')
          : (h > 0 ? 'Hills learned from <b>' + h + '</b> walk' + (h === 1 ? '' : 's') +
             '; pace not learned yet' : 'Not learned yet');
        modelReset.style.display = (n > 0 || h > 0) ? '' : 'none';
      };
      modelLine.appendChild(modelNote);
      modelLine.appendChild(modelReset);
      modelWrap.appendChild(modelLine);
      drawModel();
      detail.appendChild(row('Heart-rate model',
        'How quickly your pulse answers a change of pace, and by how much. ' +
        'Learned from your own walks — any walk with a few changes of speed ' +
        'and a strap on — and kept on this console only, separately for ' +
        'walking and running. Routes walked at one pace teach the hills ' +
        'only. Zone targeting ' +
        'sizes each change of speed from it, then waits for your pulse to ' +
        'level off before the next.',
        modelWrap));
      detail.appendChild(row('Max auto speed',
        'The fastest zone targeting will take the belt. It stops there and ' +
        'shows AT LIMIT; it never slows you if you are already going faster ' +
        'by hand. Can only be changed with the belt stopped.',
        maxAutoStepper(p)));
      detail.appendChild(row('Record to Home Assistant',
        'Their distance, time and calories, published under their own name.',
        toggle(null, p.publish, function (on) {
          try { S = JSON.parse(bridge().setPersonFlag(p.name, 'publish', on)); } catch (e) {}
          p.publish = on; drawPeople();
        })));
      detail.appendChild(row('Start as ' + p.name,
        'Assume this person when the belt starts without anyone tapping a name.',
        press(el('button', 'sx-pill', 'MAKE DEFAULT'), function () {
          save('default_walker', p.name); drawPeople(); drawDefault();
        })));
      detail.appendChild(row('Remove ' + p.name,
        'Their recorded walks are not deleted.',
        press(el('button', 'sx-pill sx-warn', 'REMOVE'), function () {
          try { S = JSON.parse(bridge().removePerson(p.name)); } catch (e) {}
          detail.innerHTML = ''; drawPeople(); drawDefault(); drawHa();
        })));
    }

    var detail = group('');
    sc.appendChild(detail);

    /* Offered, never applied. A list arriving over MQTT is not permission to
       create walkers on somebody's treadmill — the person standing in front of
       it decides, one at a time. */
    var fromHa = group('From Home Assistant');
    var haBox = el('div', 'sx-people');
    fromHa.appendChild(haBox);
    sc.appendChild(fromHa);

    function drawHa() {
      var list = [];
      try { list = JSON.parse(bridge().haPeople()); } catch (e) {}
      haBox.innerHTML = '';
      fromHa.style.display = list.length ? '' : 'none';
      list.forEach(function (h) {
        var c = el('button', 'sx-person');
        c.innerHTML = '<div class="sx-av">' + h.first.charAt(0).toUpperCase() + '</div>' +
                      '<div class="sx-pn">' + h.first + '</div>' +
                      '<div class="sx-pd">' + h.name + '</div>';
        press(c, function () {
          try { S = JSON.parse(bridge().addHaPerson(h.entity_id, h.first)); } catch (e) {}
          drawPeople(); drawDefault(); drawHa();
        });
        haBox.appendChild(c);
      });
    }

    var g2 = group('When nobody chooses');
    var defRow = el('div');
    g2.appendChild(defRow);
    g2.appendChild(row('Guest walks',
      'A one-off walk counted on the console but never recorded against a person. ' +
      'Guests are never coached and never published.',
      toggle('allow_guest', S.allow_guest !== false)));
    sc.appendChild(g2);

    function drawDefault() {
      defRow.innerHTML = '';
      var opts = [['', 'Ask every time']];
      (S.people || []).forEach(function (p) { opts.push([p.name, p.name]); });
      defRow.appendChild(row('Start as', 'Who the welcome screen assumes.',
        segment('default_walker', opts, S.default_walker || '', function () { drawPeople(); })));
    }

    drawPeople();
    drawDefault();
    drawHa();
  }

  // --- heart rate ---
  function paneHeart(pane) {
    var sc = head(pane, 'Heart rate',
      'A Bluetooth chest strap is how most machines get a pulse here. Some ' +
      'treadmills also wire contact grips on the handlebar to the board, but many do not, including the one STRIDE was built on.');

    var g = group('Where the pulse comes from');
    g.appendChild(row('Source',
      'Automatic prefers a paired strap and falls back to the board. If your machine has no grips, the board reads zero and only a strap will work.',
      segment('hr_source', [['auto', 'Automatic'], ['strap', 'Strap only'], ['grips', 'Board only']],
        S.hr_source || 'auto')));
    sc.appendChild(g);

    var g2 = group('Paired monitors');
    var pairedBox = el('div');
    g2.appendChild(pairedBox);
    sc.appendChild(g2);

    var g3 = group('Add a strap');
    var scanBtn = press(el('button', 'sx-pill sx-go', 'SCAN'), function () {
      scanBtn.textContent = 'SCANNING';
      foundBox.innerHTML = '<div class="sx-empty"><span class="sx-state">' +
        '<i class="sx-dot sx-busy"></i>Looking for straps…</span></div>';
      try { bridge().hrScan(); } catch (e) {}
      setTimeout(drawFound, 9000);
    });
    g3.appendChild(row('Scan for monitors',
      'Any monitor using the standard Bluetooth heart rate service — Polar, Garmin, ' +
      'Wahoo, Coospo, a Galaxy Watch sharing its pulse, and most others. Pairing adds ' +
      'to the list above rather than replacing it, so two people can keep one each.',
      scanBtn));
    var foundBox = el('div');
    g3.appendChild(foundBox);
    sc.appendChild(g3);

    function drawFound() {
      scanBtn.textContent = 'SCAN AGAIN';
      var list = [];
      try { list = JSON.parse(bridge().hrFound()); } catch (e) {}
      foundBox.innerHTML = '';
      if (!list.length) {
        foundBox.appendChild(el('div', 'sx-empty',
          'No straps found.<br>Put yours on — most only advertise once they detect skin.'));
        return;
      }
      list.forEach(function (d) {
        var r = el('div', 'sx-dev');
        r.innerHTML = '<div class="sx-dn"><div class="sx-n">' + esc(d.name) + ' · ' +
          esc(d.address.slice(0, 8)) + '</div><div class="sx-d">Heart rate service · ' +
          esc(d.rssi) + ' dBm</div></div>';
        r.appendChild(press(el('button', 'sx-pill sx-go', 'PAIR'), function () {
          try { bridge().hrPair(d.address, d.name); } catch (e) {}
          foundBox.innerHTML = '';
          scanBtn.textContent = 'SCAN';
          load(); drawPaired();
        }));
        foundBox.appendChild(r);
      });
    }

    /* Every monitor the console knows, not just the last one paired.

       Two people walk on this machine and only one of them is wearing a
       monitor at a time, so there is nothing to choose between and nothing to
       ask: the console hunts for all of them and takes whichever is
       advertising. Which is why no row here says whose it is — it does not
       need to know, and asking would be a question with no good place to put
       it, since this screen opens from the welcome screen before anybody has
       said who is walking. */
    function drawPaired() {
      var st = {};
      try { st = JSON.parse(bridge().hrStatus()); } catch (e) {}
      pairedBox.innerHTML = '';

      if (!st.available) {
        pairedBox.appendChild(el('div', 'sx-empty',
          'Bluetooth is off, or this console has none.<br>Without a monitor there is no pulse unless your machine has grips.'));
        return;
      }
      var list = st.straps || [];
      if (!list.length) {
        pairedBox.appendChild(el('div', 'sx-empty',
          'No monitors paired.<br>Put yours on and scan. You can add one each — ' +
          'whichever is switched on is the one that gets used.'));
        return;
      }

      list.forEach(function (d) {
        var r = el('div', 'sx-dev' + (d.live && st.connected ? ' sx-on' : ''));
        /* "Not in range" for a monitor nobody is wearing is not a fault, and
           saying so stopped people pairing a second one: the ones that are not
           live simply say they are waiting. */
        var bits;
        if (d.live && st.connected) {
          bits = ['Connected'];
          if (st.battery >= 0) bits.push('battery ' + st.battery + '%');
        } else {
          bits = ['Waiting — switch it on to use it'];
        }
        var addr = (d.address || '').slice(0, 8);
        r.innerHTML = '<div class="sx-dn"><div class="sx-n">' +
          esc(d.name || 'Monitor') + ' · ' + esc(addr) +
          '</div><div class="sx-d">' + bits.join(' · ') +
          '</div></div><div class="sx-bpm">' +
          (d.live && st.bpm > 0 ? st.bpm : '—') + ' <small>bpm</small></div>';
        r.appendChild(press(el('button', 'sx-pill sx-warn', 'FORGET'), function () {
          try { bridge().hrForget(d.address, d.name); } catch (e) {}
          load(); drawPaired();
        }));
        pairedBox.appendChild(r);
      });
    }

    drawPaired();
    pane.sxTick = drawPaired;   // live bpm while this section is open
  }

  // --- home assistant ---
  function paneHa(pane) {
    var sc = head(pane, 'Home Assistant',
      'Optional. The treadmill runs perfectly well with none of this set — you lose ' +
      'the history, the dashboards and the talking coach, and nothing else.');

    var g = group('Connection');
    g.appendChild(row('Publish to Home Assistant',
      'Everything below is ignored while this is off.',
      toggle('ha_enabled', !!S.ha_enabled)));
    g.appendChild(row('MQTT broker', 'Host or IP of the broker, not of Home Assistant itself.',
      field('mqtt_host', S.mqtt_host)));
    g.appendChild(row('Port', '1883 plain, 8883 with TLS.',
      field('mqtt_port', S.mqtt_port, true)));
    g.appendChild(row('Username', '', field('mqtt_user', S.mqtt_user)));
    g.appendChild(row('Password', '',
      field('mqtt_pass', S.mqtt_pass_set ? SECRET_MASK : '', false, 'password')));
    g.appendChild(row('Use TLS', 'Off is reasonable on a home network you control.',
      toggle('mqtt_tls', !!S.mqtt_tls)));
    g.appendChild(row('Topic prefix',
      'Change only if stride/ already means something else on your broker.',
      field('mqtt_prefix', S.mqtt_prefix)));

    var stateEl = el('span', 'sx-state', '<i class="sx-dot"></i>Not tested');
    var testWrap = el('div');
    testWrap.style.cssText = 'display:flex;align-items:center';
    stateEl.style.marginRight = '18px';
    testWrap.appendChild(stateEl);
    testWrap.appendChild(press(el('button', 'sx-pill', 'TEST'), function () {
      stateEl.innerHTML = '<i class="sx-dot sx-busy"></i>Connecting…';
      try { bridge().mqttTest(); } catch (e) {}
      setTimeout(drawState, 2500);
    }));
    g.appendChild(row('Test the connection',
      'Connects, publishes discovery, and reports back. Changes nothing else.', testWrap));
    sc.appendChild(g);

    /* Routes, read straight off Home Assistant.

       Its own group and not under the toggle above, because it does not use
       the broker at all: the listing comes from Home Assistant's API and the
       files from /local/. A console publishing nothing can still fetch its
       routes, and one publishing everything can still have this switched off. */
    var gr = group('Routes');
    gr.appendChild(row('Read routes from Home Assistant',
      'On start-up, the console asks Home Assistant which .gpx files are in the folder ' +
      'and converts them itself. Adding a route becomes putting a file in a folder. ' +
      'Off, routes only arrive if something publishes them to the broker.',
      toggle('route_fetch', S.route_fetch !== false)));
    gr.appendChild(row('Home Assistant address',
      'With the scheme and port, as you would type it in a browser — ' +
      'http://homeassistant.local:8123.',
      field('ha_url', S.ha_url)));
    gr.appendChild(row('Access token',
      'Optional, and fine to leave empty. All it buys is the listing: with a token ' +
      'the console asks the folder sensor what is in the directory, so adding a route ' +
      'is dropping a file in it. Without one it reads the list file below instead and ' +
      'needs no password at all. The .gpx files never need one either way.',
      field('ha_token', S.ha_token_set ? SECRET_MASK : '', false, 'password')));
    gr.appendChild(row('Folder sensor',
      'Used only when there is a token. Needs a `folder` platform sensor in Home ' +
      'Assistant with the route directory on allowlist_external_dirs.',
      field('ha_routes_sensor', S.ha_routes_sensor)));
    gr.appendChild(row('List file',
      'Used when there is no token. A JSON list of filenames sitting beside the .gpx ' +
      'files — ["my-walk.gpx", "the-hill.gpx"]. No password needed, and one line to ' +
      'add per route: leave it out and the route is there but will not appear.',
      field('ha_index', S.ha_index)));
    gr.appendChild(row('Folder under www/',
      'Where the files sit, so they can be fetched over /local/. The default matches ' +
      'config/www/treadmill/routes.',
      field('ha_gpx_path', S.ha_gpx_path)));

    var routeEl = el('span', 'sx-state', '<i class="sx-dot"></i>Not tried');
    var routeWrap = el('div');
    routeWrap.style.cssText = 'display:flex;align-items:center';
    routeEl.style.marginRight = '18px';
    routeWrap.appendChild(routeEl);
    routeWrap.appendChild(press(el('button', 'sx-pill', 'FETCH'), function () {
      routeEl.innerHTML = '<i class="sx-dot sx-busy"></i>Reading…';
      try { bridge().syncRoutes(); } catch (e) {}
      setTimeout(drawRoutes, 2500);
    }));
    gr.appendChild(row('Fetch them now',
      'Reads the folder and replaces the route list. A failure changes nothing — ' +
      'the routes already on the console stay exactly as they are.', routeWrap));
    sc.appendChild(gr);

    function drawState() {
      var st = {};
      try { st = JSON.parse(bridge().mqttStatus()); } catch (e) {}
      if (!st.enabled) stateEl.innerHTML = '<i class="sx-dot"></i>Not publishing';
      else if (st.connected) stateEl.innerHTML = '<i class="sx-dot sx-ok"></i>Connected';
      else stateEl.innerHTML = '<i class="sx-dot sx-bad"></i>Could not connect';
    }

    /* The count and the outcome, not just the outcome. "3 route(s)" after a
       fetch that failed would be a lie by omission, and "failed" without the
       count hides the fact that you still have yesterday's three to walk. */
    function drawRoutes() {
      var st = {};
      try { st = JSON.parse(bridge().routeSyncStatus()); } catch (e) {}
      var have = (st.count || 0) + ' on the console';
      var said = st.status || 'not tried yet';
      var dot = said.indexOf('failed') === 0 || said.indexOf('kept') >= 0 ? 'sx-bad'
              : said.indexOf('route(s)') >= 0 ? 'sx-ok' : '';
      if (!st.ready) { dot = ''; said = 'not set up'; }
      /* The dot as markup, the words as a text node. `status` carries filenames
         straight from a folder on another machine, and a name with a < in it
         has no business being parsed as HTML on the way to a status line. */
      routeEl.innerHTML = '<i class="sx-dot ' + dot + '"></i>';
      routeEl.appendChild(document.createTextNode(said + ' \u00b7 ' + have));
    }

    drawState();
    drawRoutes();
    pane.sxTick = function () { drawState(); drawRoutes(); };
  }

  // --- treadmill ---
  function paneDeck(pane) {
    var sc = head(pane, 'Treadmill',
      'How the console drives the deck. The board\'s own limits always win — these ' +
      'are preferences within them, never overrides of them.');

    var imperial = S.units === 'mi';
    var speedScale = imperial ? 0.621371 : 1;
    var speedUnit = imperial ? 'mph' : 'km/h';
    /* The speed ladder is defined in the unit you are reading, not converted
       from the other one.

       Scaling a metric ladder is what these used to do, and it put every rung
       off a round number: 1..6 km/h in steps of 0.5 became 0.62..3.73 mph in
       steps of 0.31, so the reachable speeds were 0.62, 0.93, 1.24, 1.55 …
       and 3.0 mph — the number somebody would actually want — was not among
       them. The store stays metric; only the rungs are native. */
    var spdMin  = imperial ? 0.5 : 1;
    var spdMax  = imperial ? 4.0 : 6.5;
    var spdStep = imperial ? 0.1 : 0.5;
    var g2 = group('Starting and stopping');
    // Not guided templates: those open with a flat settle segment of their
    // own, so a warm-up as well would be warming up twice. A route has no such
    // segment — its first stretch is the trailhead — so it does warm up.
    g2.appendChild(row('Warm-up',
      'Skippable, and paused rather than lost if you stop partway through. ' +
      'Manual walks and routes; guided templates start on their own settle ' +
      'stretch instead. Zero starts at your chosen pace.',
      stepper('warmup_min', S.warmup_min || 0, 0, 10, 1, 'min')));
    g2.appendChild(row('Cool-down',
      'Runs when you press COOL DOWN, and when a route or a guided plan ' +
      'reaches its end — so a plan lasts this much longer than its stated ' +
      'length.',
      stepper('cooldown_min', S.cooldown_min || 0, 0, 10, 1, 'min')));
    g2.appendChild(row('Warm-up speed', 'Where a walk starts before the pace is yours.',
      stepper('warmup_kph', (S.warmup_kph || 2) * speedScale,
        spdMin, spdMax, spdStep, speedUnit, 1, speedScale)));
    // Its own number rather than the warm-up's, which it used to borrow. A
    // console set up to start at 3.1 mph then finished at 3.1 mph, which is
    // not a cool-down.
    g2.appendChild(row('Cool-down speed', 'The amble the belt eases back to before the walk ends.',
      stepper('cooldown_kph', (S.cooldown_kph || 3.2) * speedScale,
        spdMin, spdMax, spdStep, speedUnit, 1, speedScale)));
    /* Off by default. On, the clock and the odometer never stop, which is how
       this console behaved before the switch existed. */
    g2.appendChild(row('Carry warm-up into the workout',
      'Off, the workout starts again from 0:00 and zero distance the moment the warm-up ' +
      'ends, and a guided plan gets its full length — or a route its full distance — ' +
      'from there. On, the numbers run straight through from the first step you took, ' +
      'so a route begins however far the warm-up got.',
      toggle('carry_warmup', !!S.carry_warmup)));
    sc.appendChild(g2);

    var g3 = group('Guided walks');
    g3.appendChild(row('Incline changes',
      'How fast the deck may move during a plan. Gentler is kinder underfoot, and no ' +
      'plan is ever allowed to move it all at once.',
      segment('incline_rate', [['gentle', 'Gentle'], ['normal', 'Normal'], ['quick', 'Quick']],
        S.incline_rate || 'normal')));
    g3.appendChild(row('Open circuit lap',
      'How long one lap is before the ground repeats. Nothing ends an open circuit but STOP.',
      stepper('open_lap_min', S.open_lap_min || 20, 5, 45, 5, 'min')));
    sc.appendChild(g3);

    var g4 = group('Reported by the board');
    var lim = { minGrade: 0, maxGrade: 0, minKph: 0, maxKph: 0 };
    try { lim = JSON.parse(bridge().boardLimits()); } catch (e) {}
    g4.appendChild(row('Incline range', 'Read from the machine. Plans are clamped to this.',
      el('div', 'sx-ro', '<b>' + lim.minGrade.toFixed(1) + '</b> to <b>+' +
        lim.maxGrade.toFixed(1) + '</b> %')));
    g4.appendChild(row('Speed range', '',
      el('div', 'sx-ro', '<b>' + (lim.minKph * speedScale).toFixed(1) + '</b> to <b>' +
        (lim.maxKph * speedScale).toFixed(1) + '</b> ' + speedUnit)));
    sc.appendChild(g4);

    /* A fitness app (Runna and the like) driving the belt through an FTMS
       bridge board: protocol/BRIDGE.md. The bridge connects to this port and
       proves it knows the secret; the secret is never sent back to this page,
       only whether one is set. */
    var g5 = group('Training app bridge');
    g5.appendChild(row('Port', 'Where the bridge board connects. 5741 unless that is taken.',
      field('app_port', S.app_port, true)));
    g5.appendChild(row('Shared secret',
      'The same text as "set secret" on the bridge. No bridge is accepted while this is empty.',
      field('app_secret', S.app_secret_set ? SECRET_MASK : '', false, 'password')));
    sc.appendChild(g5);
  }

  // --- coach ---
  function paneCoach(pane) {
    var sc = head(pane, 'Coach',
      'Marks your kilometres and says something occasionally. It never touches the ' +
      'belt — every pace change is yours.');

    var g = group('');
    g.appendChild(row('Coach', 'Off means a silent walk with no ribbon at all.',
      toggle('coach_on', S.coach_on !== false)));
    g.appendChild(row('How much it talks',
      'Sparing marks kilometres and little else. Chatty adds pace and rhythm observations.',
      segment('coach_talk', [['sparing', 'Sparing'], ['normal', 'Normal'], ['chatty', 'Chatty']],
        S.coach_talk || 'normal')));
    g.appendChild(row('Voice', 'Only affects wording, never what it is willing to say.',
      segment('coach_voice', [
        ['Supportive Friend', 'Supportive'], ['Drill Sergeant', 'Drill sergeant'],
        ['Data Nerd', 'Data nerd'], ['Zen Master', 'Zen']
      ], S.coach_voice || 'Supportive Friend')));
    g.appendChild(row('Written by Home Assistant',
      'Off keeps every line on the console — the built-in ones, which are shorter and never late.',
      toggle('coach_remote', S.coach_remote !== false)));
    g.appendChild(row('Announce milestones', 'First mark at 500 m, then every kilometre.',
      toggle('coach_milestones', S.coach_milestones !== false)));
    sc.appendChild(g);
  }

  // --- interface ---
  function paneUi(pane) {
    var sc = head(pane, 'Interface',
      'The same screen in two palettes. The treadmill behaves identically in both.');
    var wrap = el('div', 'sx-uis');
    sc.appendChild(wrap);

    var built = [], here = 'dark';
    try { built = global.STRIDE.uiList(); } catch (e) {}
    try { here = global.STRIDE.currentUi(); } catch (e) {}
    var meta = (global.STRIDE && global.STRIDE.UI_META) || [];

    meta.forEach(function (u) {
      var ready = built.indexOf(u.id) >= 0;
      var c = el('button', 'sx-uicard' + (u.id === here ? ' sx-on' : '') + (ready ? '' : ' sx-soon'));
      c.innerHTML = '<svg viewBox="0 0 160 100">' + u.sketch + '</svg>' +
        '<div class="sx-un">' + u.name + '</div>' +
        '<div class="sx-ub">' + (ready ? u.blurb : 'not in this build yet') + '</div>';
      // Switching is refused mid-walk by Kotlin, and reloads the WebView — which
      // takes this whole screen with it, so there is nothing to redraw after.
      if (ready && u.id !== here) press(c, function () {
        try { global.Stride.setUi(u.id); } catch (e) {}
      });
      wrap.appendChild(c);
    });
  }

  // --- display ---
  function paneScreen(pane) {
    var sc = head(pane, 'Display',
      'The console is a screen in a room, on all day. These are about living with it ' +
      'rather than walking on it.');

    /* Units live here rather than under Treadmill, where they sat until
       somebody asked on Reddit for an MPH setting that had existed for
       months. It is a question about what the screen says, and this is the
       screen page. The board is metric underneath either way: nothing about
       this reaches the serial link. */
    var gu = group('Units');
    gu.appendChild(row('Distance and speed',
      'Everything on every screen, and everything published. The board stays ' +
      'metric underneath.',
      segment('units', [['km', 'Kilometres'], ['mi', 'Miles']], S.units || 'km')));
    sc.appendChild(gu);

    /* The page is drawn for 1280 x 800 and scaled up on the larger panel (see
       the resolution script at the top of hud.html). Auto uses what the console
       measured at start-up, shown on the button. Changing it reloads the page,
       so nothing here needs redrawing afterwards; with the belt moving the
       reload waits for the next load. From Scott-Ain's fork. */
    var gr = group('');
    var det = S.resolution_detected || '';
    gr.appendChild(row('Screen resolution',
      'Auto is right unless the panel is being driven at something other than ' +
      'its own size. The screen reloads when this changes, but not mid-walk.',
      segment('resolution', [
        ['auto', 'Auto' + (det ? ' (' + det.replace('x', ' × ') + ')' : '')],
        ['1280x800', '1280 × 800'], ['1920x1080', '1920 × 1080']],
        S.resolution || 'auto')));
    sc.appendChild(gr);

    var g = group('');
    g.appendChild(row('Sleep after',
      'Shows a clock. Any tap wakes it, and the belt never sleeps mid-walk.',
      stepper('sleep_min', S.sleep_min || 5, 1, 60, 1, 'min')));
    g.appendChild(row('Clock', '',
      segment('clock_24', [['true', '24 hour'], ['false', '12 hour']],
        String(S.clock_24 !== false))));
    g.appendChild(row('Brightness',
      'Dimmer is easier to live with in a dark room and reads fine at arm\'s length.',
      segment('brightness', [['dim', 'Dim'], ['normal', 'Normal'], ['bright', 'Bright']],
        S.brightness || 'normal')));
    g.appendChild(row('Keep the screen on while walking',
      'Off lets it sleep even mid-walk, which saves the panel on long sessions.',
      toggle('keep_awake', S.keep_awake !== false)));
    sc.appendChild(g);

    /* The HIIT warning over other apps (fork-merge D11, after Scott-Ain's
       fork). Android has to allow "draw over other apps" first: switching
       it on asks, and if this console's Android will not open that screen,
       the adb command that grants it is shown instead. */
    var go = group('');
    var ovNote = el('div', 'sx-note', '');
    var ovState = function (ask) {
      var r = 'missing';
      try { r = bridge().overlayAccess(!!ask); } catch (e) {}
      ovNote.textContent =
        r === 'granted' ? '' :
        r === 'asked' ? 'Allow STRIDE on the screen that opened, then come back.' :
        r === 'blocked' ? 'This console will not open the permission screen. From a computer: ' +
          'adb shell appops set dev.stride.hud SYSTEM_ALERT_WINDOW allow' :
        'Needs "draw over other apps" — switch it on to ask.';
      ovNote.style.display = ovNote.textContent ? '' : 'none';
    };
    ovNote.style.display = 'none';
    go.appendChild(row('Warn over other apps before a HIIT phase',
      'The last 10 seconds of each phase, with the next one\'s speed and incline, ' +
      'drawn over a film or any other app. Never over STRIDE itself.',
      toggle('overlay_warnings', S.overlay_warnings === true, function (on) { if (on) ovState(true); })));
    go.appendChild(ovNote);
    if (S.overlay_warnings === true) ovState(false);
    sc.appendChild(go);
  }

  // --- about ---
  /* Routes converted from real outdoor walks. Read-only here on purpose: they
     are made on the phone, where the walk and its GPS track are, and a second
     place to edit a name is a second place for the two to disagree. What this
     screen is for is answering "did it arrive" without a laptop. */
  function paneRoutes(pane) {
    var sc = head(pane, 'My routes',
      'Walks you have already done outdoors, converted into ground this ' +
      'treadmill can walk. They arrive from the STRIDE Health app on your ' +
      'phone and are kept on the console, so they work with the network down.');

    /* Live, because routes arrive while you are looking at this.
       `rebuild()` runs once per `open()` and builds all nine panes together, so
       a pane built before the phone synced would say "no routes yet" for as
       long as the screen stayed open — and clicking the rail only toggles
       visibility, so it would never correct itself. That is exactly what
       happened the first time a route was synced with settings already up.
       The payload is compared as a string and only redrawn when it changes,
       so an idle pane costs one bridge call every 1.2 s and no DOM work. */
    var raw = '[]';
    try { raw = bridge().routes() || '[]'; } catch (e) {}

    /* The payload this pane was drawn from. Compared, not re-parsed: an
       unchanged pane must cost one bridge call and no DOM work, or a rebuild
       every 1.2 s would fight the scroll position under your finger. */
    var seen = raw;
    pane.sxTick = function () {
      var now = '[]';
      try { now = bridge().routes() || '[]'; } catch (e) {}
      if (now === seen) return;
      var wasOpen = pane.classList.contains('sx-on');
      pane.innerHTML = '';
      paneRoutes(pane);
      if (wasOpen) pane.classList.add('sx-on');
    };

    var routes = [];
    try { routes = JSON.parse(raw); } catch (e) { routes = []; }

    if (!routes.length) {
      var g0 = group('');
      g0.appendChild(row('No routes yet',
        'Open STRIDE Health on your phone, go to Workouts & Routes, convert an ' +
        'outdoor walk and keep it. It arrives here on the next sync.',
        el('div', 'sx-ro', '—')));
      sc.appendChild(g0);
      return;
    }

    var g = group(routes.length + (routes.length === 1 ? ' route' : ' routes'));
    routes.forEach(function (r) {
      /* This list is drawn from the settings store, not from a state frame,
         so it reads the setting directly rather than through STRIDE's. */
      var mi = S.units === 'mi';
      var far = mi ? ((r.distance_m || 0) / 1609.344).toFixed(2) + ' mi'
                   : ((r.distance_m || 0) / 1000).toFixed(2) + ' km';
      var climb = mi ? Math.round((r.climb_m || 0) * 3.280840) + ' ft'
                     : Math.round(r.climb_m || 0) + ' m';
      var changes = (r.segments || []).length;
      var desc = far + ' · ' + climb + ' of climb · ' + changes +
                 ' incline changes';
      if (r.difficulty && r.difficulty !== 1) {
        desc += ' · at ' + Math.round(r.difficulty * 100) + '%';
      }
      g.appendChild(row(r.name || 'Route', desc,
        el('div', 'sx-ro', spark(r))));
    });
    sc.appendChild(g);

    /* ---- what a route looks like while you walk it --------------------
       Two heroes, one hole in the middle of the screen. Kept in this pane
       rather than under Interface because it only ever applies to a route:
       a template has no coordinates, so there is nothing a map could draw
       and the setting would be a switch that did nothing. */
    var gv = group('While you walk');
    /* The flat offset (fork-merge C6, from Scott-Ain's fork): added to the
       deck on route walks only, never stored in the route, so its climb and
       bests stay outdoor figures. See FlatOffset.kt. */
    gv.appendChild(row('Make routes steeper by',
      'A belt at 0% is easier than the pavement it stands in for. This raises ' +
      'the deck by the same amount all the way along a route, so flat ground ' +
      'is walked a little uphill. Climb, bests and heart-rate pacing still use ' +
      'the outdoor grade. Downhill stretches can go no lower than the deck ' +
      'does, so with this on a route loses slightly more of its descent ' +
      'than its card says. Guided walks and HIIT are not changed.',
      segment('route_flat_offset', [['0', 'Off'], ['0.5', '0.5%'], ['1.0', '1%']],
        S.route_flat_offset || '0')));
    gv.appendChild(row('What the middle of the screen shows',
      'The path ahead is the view this console has always drawn: the ground ' +
      'coming towards you, hills rising before you reach them, and no network ' +
      'needed. The map is the route itself, on OpenStreetMap, with a dot for ' +
      'where you are along it. Either way the ground you have walked runs ' +
      'along the bottom with a line showing how far through you are.',
      segment('route_view', [['path', 'Path ahead'], ['map', 'Map']],
        S.route_view === 'map' ? 'map' : 'path', function (v) {
          /* Redraw: everything below only applies to the map, and a setting
             that appears when you next open the screen is a setting that
             looks broken. Same trick as sxTick above. */
          S.route_view = v;
          var wasOpen = pane.classList.contains('sx-on');
          pane.innerHTML = '';
          paneRoutes(pane);
          if (wasOpen) pane.classList.add('sx-on');
        })));

    if (S.route_view === 'map') {
      var presets = el('div', 'sx-ro');
      [['Standard', 'https://tile.openstreetmap.org/{z}/{x}/{y}.png',
        '\u00a9 OpenStreetMap contributors'],
       ['Topo', 'https://tile.opentopomap.org/{z}/{x}/{y}.png',
        '\u00a9 OpenStreetMap, SRTM | \u00a9 OpenTopoMap (CC-BY-SA)'],
       ['Cycle', 'https://a.tile-cyclosm.openstreetmap.fr/cyclosm/{z}/{x}/{y}.png',
        '\u00a9 OpenStreetMap contributors | CyclOSM'],
       /* Must match Settings.BASEMAPS, which is how Tiles knows these by name.
          Esri's template is {z}/{y}/{x}. From Scott-Ain's fork. */
       ['Sat', 'https://server.arcgisonline.com/ArcGIS/rest/services/World_Imagery/MapServer/tile/{z}/{y}/{x}',
        'Tiles \u00a9 Esri']
      ].forEach(function (o) {
        var on = (S.map_tile_url || '') === o[1];
        presets.appendChild(press(el('button', 'sx-pill' + (on ? ' sx-go' : ''), o[0]),
          function () {
            save('map_tile_url', o[1]);
            save('map_attribution', o[2]);
            S.map_tile_url = o[1];
            S.map_attribution = o[2];
            var wasOpen = pane.classList.contains('sx-on');
            pane.innerHTML = '';
            paneRoutes(pane);
            if (wasOpen) pane.classList.add('sx-on');
          }));
      });
      gv.appendChild(row('Basemap',
        'Topo draws contours and footpaths, which read better behind a route ' +
        'than the standard style does. Sat is Esri World Imagery, under Esri\'s ' +
        'own terms; the other three are volunteer-run servers with theirs. ' +
        'This console fetches slowly, caches what it ' +
        'draws and never pre-fetches ground you have not walked. Each one ' +
        'brings its own credit line for the corner of the map.', presets));

      gv.appendChild(row('Tiles come from',
        'An {z}/{x}/{y} template. OpenTopoMap and Thunderforest Outdoors draw ' +
        'contours and footpaths, which read better behind a route than the ' +
        'standard style does. Whatever you point this at, the console fetches ' +
        'the tiles itself and keeps them, so a route walked twice only costs ' +
        'the network once.',
        field('map_tile_url', S.map_tile_url || '')));

      /* Following by itself, as the owner asked for it (13 Dec 2026): the
         basemap above stays put; only the view changes. The page re-reads
         these on the next route. The two cycle rows hide while it is off. */
      var dflt = function (k, d) { return S[k] == null ? d : S[k]; };
      gv.appendChild(row('Follow by itself after',
        'On a route, the map goes from the whole route to following you this ' +
        'long after it first shows. Pressing the map button stops everything ' +
        'automatic for that walk. 0 never does.',
        stepper('map_auto_follow_sec', dflt('map_auto_follow_sec', 30), 0, 300, 10, 's')));
      gv.appendChild(row('Zoom while following', '',
        stepper('map_follow_zoom', dflt('map_follow_zoom', 16), 3, 18, 1, '')));
      var cycleRows = [];
      var showCycle = function (on) {
        cycleRows.forEach(function (r) { r.style.display = on ? '' : 'none'; });
      };
      gv.appendChild(row('Then show the whole route now and then',
        'Once it is following by itself, it zooms out to the whole route and ' +
        'back again, on the times below.',
        toggle('map_cycle', S.map_cycle !== false, showCycle)));
      [['map_cycle_follow_sec', 'Following for', 60, 10, 600, 10],
       ['map_cycle_route_sec', 'Whole route for', 15, 5, 600, 5]
      ].forEach(function (o) {
        var r = row(o[1], '', stepper(o[0], dflt(o[0], o[2]), o[3], o[4], o[5], 's'));
        cycleRows.push(r);
        gv.appendChild(r);
      });
      showCycle(S.map_cycle !== false);

      var cacheWrap = el('div', 'sx-ro');
      var cacheEl = el('span', '', 'counting…');
      cacheWrap.appendChild(cacheEl);
      cacheWrap.appendChild(press(el('button', 'sx-pill sx-warn', 'CLEAR'), function () {
        try { bridge().clearTileCache(); } catch (e) {}
        cacheEl.textContent = 'cleared';
      }));
      cacheEl.style.marginRight = '18px';
      /* Reads bytes and chooses the unit here.
         It used to print whatever the bridge called "mb", which was an integer
         division on the Kotlin side — so a cache holding twenty tiles and
         336 KB reported "0 MB of 120 MB", and the honest conclusion from that
         is that the map is not caching anything. It was. */
      var drawCache = function () {
        var got = {};
        try { got = JSON.parse(bridge().tileCache() || '{}'); } catch (e) {}
        var bytes = got.bytes || 0;
        var cap = got.cap_mb || S.map_cache_mb || 128;
        if (!bytes) {
          cacheEl.textContent = 'nothing cached yet';
          return;
        }
        var mb = bytes / 1048576;
        // One decimal below ten megabytes, because that is where every real
        // cache starts and "0 MB" is the whole bug being fixed here.
        var size = mb < 9.95 ? mb.toFixed(1) : String(Math.round(mb));
        var n = got.tiles || 0;
        cacheEl.textContent = n + (n === 1 ? ' tile · ' : ' tiles · ') +
                              size + ' MB of ' + cap + ' MB';
      };
      drawCache();
      gv.appendChild(row('Tiles kept on this console', 'The oldest go first once ' +
        'the cache is full. Clearing costs nothing but the next walk fetching ' +
        'them again.', cacheWrap));
      gv.appendChild(row('How many to keep', '',
        // 128 and a step of 16: the default has to sit on the ladder, or
        // the stepper snaps the display and disagrees with the row above it.
        stepper('map_cache_mb', S.map_cache_mb || 128, 16, 512, 16, 'MB')));
    }
    sc.appendChild(gv);

    var g2 = group('Where they come from');
    g2.appendChild(row('Home Assistant',
      'Routes ride the same webhook as your health data and are cached here. ' +
      'Delete or rename them on the phone; this console follows.',
      el('div', 'sx-ro', S.ha_enabled ? 'connected' : 'not configured')));
    sc.appendChild(g2);
  }

  /* The route's own profile as a small inline SVG — the ground it is, rather
     than a number saying how much of it there is. Segments are
     [startM, endM, incline] triples; the deck runs -3..+12. */
  function spark(r) {
    var segs = r.segments || [];
    if (!segs.length) return '';
    var total = segs[segs.length - 1][1] || 1;
    var pts = [];
    for (var i = 0; i <= 40; i++) {
      var d = i / 40 * total, v = segs[segs.length - 1][2];
      for (var j = 0; j < segs.length; j++) {
        if (d < segs[j][1]) { v = segs[j][2]; break; }
      }
      pts.push((i / 40 * 120).toFixed(1) + ',' +
               (34 - (v + 3) / 15 * 30).toFixed(1));
    }
    return '<svg width="120" height="36" viewBox="0 0 120 36" ' +
           'preserveAspectRatio="none"><polyline points="' + pts.join(' ') +
           '" fill="none" stroke="currentColor" stroke-width="1.5"/></svg>';
  }

  function paneAbout(pane) {
    var sc = head(pane, 'About', 'What this is talking to, and what it is.');
    var a = {};
    try { a = JSON.parse(bridge().about()); } catch (e) {}
    var g = group('');
    g.appendChild(row('STRIDE', '', el('div', 'sx-ro', a.version + ' · build ' + a.build)));
    g.appendChild(row('Treadmill board', 'Detected over USB serial at start-up.',
      el('div', 'sx-ro', a.board || '—')));
    g.appendChild(row('Console', '', el('div', 'sx-ro', 'Android ' + a.android)));
    sc.appendChild(g);

    var g2 = group('Starting over');
    g2.appendChild(row('Reset every setting',
      'People, totals and history are kept. Only settings go back to defaults.',
      press(el('button', 'sx-pill sx-warn', 'RESET'), function () {
        try { S = JSON.parse(bridge().resetSettings()); } catch (e) {}
        rebuild();
      })));
    sc.appendChild(g2);
  }

  /* ---- build ------------------------------------------------------------- */
  var currentSection = 'people';

  function rebuild() {
    load();
    var panel = root.querySelector('.sx-panel');
    panel.innerHTML = '';
    SECTIONS.forEach(function (s) {
      var pane = el('div', 'sx-pane' + (s[0] === currentSection ? ' sx-on' : ''));
      pane.setAttribute('data-p', s[0]);
      s[2](pane);
      panel.appendChild(pane);
    });
    [].forEach.call(root.querySelectorAll('.sx-nav'), function (n) {
      n.classList.toggle('sx-on', n.getAttribute('data-go') === currentSection);
    });
  }

  /**
   * Built inside a shadow root, which is the only thing that actually works.
   *
   * The first device build rendered as a 160px column of shrink-wrapped pills.
   * `hud.html` carries a bare `button { flex:1; max-width:160px;
   * height:76px; border-radius:38px }` for its own big touch targets, and a
   * bare element selector reaches anything in the document — including a
   * settings screen injected into it. Prefixing every class `sx-` prevented
   * *collisions*; it does nothing about inheritance from element selectors.
   *
   * And it would have been a different wrong shape in each interface of the day,
   * one of which is a light theme, so there was no set of overrides to write.
   *
   * A shadow root is a real boundary: page rules do not cross it. Only
   * inherited properties do, which `:host{all:initial}` stops. Chromium 83 has
   * had `attachShadow` since long before it — but if it is ever missing, this
   * falls back to appending in the light DOM, which is the old broken-looking
   * behaviour rather than no settings screen at all.
   */
  function build() {
    if (root) return;

    var host = el('div');
    host.id = 'stride-settings';
    // Positioning lives on the host, inline, where no page rule can reach it.
    host.style.cssText = 'position:fixed;top:0;right:0;bottom:0;left:0;' +
                         'z-index:9000;display:none';
    document.body.appendChild(host);

    var mount = host;
    if (host.attachShadow) mount = host.attachShadow({ mode: 'open' });

    var style = document.createElement('style');
    style.textContent = CSS;
    mount.appendChild(style);

    shadowHost = host;
    /* The page's theme, read once: switching theme reloads the page. */
    root = el('div', 'sx-root' +
      (/(^| )light( |$)/.test(document.documentElement.className) ? ' sx-light' : ''));

    var rail = el('div', 'sx-rail');
    rail.appendChild(el('div', 'sx-title', 'Settings'));
    var navs = el('div', 'sx-navs');
    SECTIONS.forEach(function (s) {
      var b = el('button', 'sx-nav' + (s[0] === currentSection ? ' sx-on' : ''));
      b.setAttribute('data-go', s[0]);
      b.innerHTML = '<svg class="sx-ic" viewBox="0 0 24 24" fill="none" stroke="currentColor" ' +
        'stroke-width="1.6" stroke-linecap="round" stroke-linejoin="round"><path d="' +
        ICONS[s[0]] + '"/></svg><span>' + s[1] + '</span>';
      press(b, function () {
        currentSection = s[0];
        [].forEach.call(navs.children, function (c) { c.classList.remove('sx-on'); });
        b.classList.add('sx-on');
        [].forEach.call(root.querySelectorAll('.sx-pane'), function (p) {
          p.classList.toggle('sx-on', p.getAttribute('data-p') === s[0]);
        });
      });
      navs.appendChild(b);
    });
    rail.appendChild(navs);

    var foot = el('div', 'sx-foot');
    foot.appendChild(press(el('button', 'sx-close', 'CLOSE'), close));
    rail.appendChild(foot);

    root.appendChild(rail);
    root.appendChild(el('div', 'sx-panel'));
    mount.appendChild(root);
  }

  function open() {
    build();
    rebuild();
    shadowHost.style.display = 'block';
    // Only the visible section ticks — polling a bridge for a heart rate while
    // looking at the broker settings is work nobody asked for.
    poll = setInterval(function () {
      var pane = root.querySelector('.sx-pane.sx-on');
      if (pane && pane.sxTick) pane.sxTick();
    }, 1200);
  }

  function close() {
    if (!shadowHost) return;
    closeKeyboard();
    shadowHost.style.display = 'none';
    if (poll) { clearInterval(poll); poll = null; }
    // The host document may be showing something this screen just changed —
    // the welcome screen's list of people, most obviously. It cannot know that
    // without being told, and polling for it would be worse.
    try {
      document.dispatchEvent(new CustomEvent('stride-settings-closed'));
    } catch (e) {
      // Chromium 83 has CustomEvent; a host without it simply misses the hint.
    }
  }

  function isOpen() { return !!shadowHost && shadowHost.style.display !== 'none'; }

  global.STRIDE_SETTINGS = { open: open, close: close, isOpen: isOpen };
})(this);
