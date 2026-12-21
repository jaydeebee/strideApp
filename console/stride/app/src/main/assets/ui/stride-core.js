/* ===========================================================================
   STRIDE core — the part every UI shares.

   The console runs one HTML document, hud.html, in a Dark or a Light palette
   (see MainActivity). The page owns its whole look — its DOM and its CSS.
   What lives here is everything that is not a look:

     * the 400 m track maths, which is fiddly and easy to get subtly wrong;
     * the state contract, so one Kotlin snapshot reads the same everywhere;
     * the setup flow (who / what / how / which), which is behaviour, not style;
     * touch handling, which took real tuning to feel right mid-stride.

   Loaded with a plain <script src="stride-core.js"> from a sibling file in
   assets/. That is local, not remote — the "no external resources" rule is
   about the network, and this ships inside the APK.

   CHROMIUM 51 (2016), NOT 83.

   That number came over from upstream, whose console runs Android 9. This one
   is Android 7.0 and its WebView is `com.android.webview` 51.0.2704.91 — the
   AOSP build that shipped with the machine, with no Play Store to update it.
   Measured on the console with:

       adb shell dumpsys package com.android.webview | grep versionName

   So the ceiling is **ES2015 and nothing above it**. Everything ES2015 is
   there — arrow functions, classes, `const`/`let`, template literals,
   destructuring, `for...of`, `Map`, `Set`, `Promise`, `Object.assign`. What is
   not, and has bitten nobody yet only because nobody has typed it:

     * `?.` and `??` (Chrome 80)          * object spread `{...o}` (60)
     * `async`/`await` (55)               * `Object.entries`/`values` (54)
     * `**` (52)                          * `String.padStart` (57)
     * `Array.prototype.flat` (69)        * `.at()` (92)
     * `String.replaceAll` (85)           * optional catch binding (66)
     * CSS `:has()`, `inset`, flexbox `gap`

   Array spread of an iterable — `[...el.querySelectorAll(x)]` — is fine and is
   used throughout; it is object spread that is too new.
   =========================================================================== */
(function (global) {
'use strict';

/* ===========================================================================
   1. THE 400 m TRACK
   ---------------------------------------------------------------------------
   A running track is a *stadium*, not an ellipse: two parallel straights
   closed by two exact semicircles. Position along it is closed form, so there
   is no reason to ask the browser — and two reasons not to. `getPointAtLength`
   is unreliable on this WebView and is outright broken on <rect>, and an
   ellipse approximation puts the head dot off the rail, visibly, on the bends.

   THE OBLIQUE TRAP, which is the whole reason this is one function and not
   four copies:

       Arc-length is not preserved under a non-uniform scale.

   Squash the oval first and then measure along it and the dot drifts off the
   rail — worst at the ends, where the squash bites hardest. So the ordering is
   fixed and not negotiable:

       1. walk the arc-length in TRUE track space, where the maths is clean;
       2. THEN apply the squash to the resulting point.

   The dot then stays welded to the rail, and its screen speed varies round the
   loop — quicker along the straights, slower round the ends. That is not a
   bug; that is what a foreshortened track looks like.

   The same trap catches the progress arc. `stroke-dasharray` measures the
   *drawn* path, which is the squashed one, so a dash fraction taken from true
   arc-length would not end underneath the dot. `dashFraction()` maps between
   the two through a table built once at construction.

   Geometry is a parameter, not a constant. The handoff's canonical track is
   two 248 px straights and r = 158 semicircles and that is the default, but a
   UI that draws the oval smaller passes its own numbers and gets arc-length
   along the stadium it actually drew.
   =========================================================================== */

/**
 * @param opts.straight  length of ONE straight, px (default 248)
 * @param opts.radius    semicircle radius, px (default 158)
 * @param opts.cx,cy     centre of the oval in screen coords
 * @param opts.squash    vertical scale; 1 is face-on, ~0.5 is a shallow oblique
 * @param opts.lapMetres real-world lap, m. Omit it — the default follows the
 *                        console's unit setting (400 m, or a quarter mile on a
 *                        console set to miles) and is read afresh on every
 *                        call, because the setting arrives after this is
 *                        built. Pass a number only for a track that is a fixed
 *                        length whatever the walker reads.
 * @param opts.samples   resolution of the true→screen length table
 * @param opts.anticlockwise  run it the way a track is actually run — see the
 *                            mirror below. Default false, which is clockwise
 *                            from the top left and what every UI had.
 */
function track(opts) {
  opts = opts || {};
  var straight  = opts.straight  == null ? 248 : opts.straight;
  var radius    = opts.radius    == null ? 158 : opts.radius;
  var cx        = opts.cx        == null ? 0   : opts.cx;
  var cy        = opts.cy        == null ? 0   : opts.cy;
  var squash    = opts.squash    == null ? 1   : opts.squash;
  /* Deliberately not resolved here. See the parameter note above: this object
     is constructed at page load and the unit setting does not arrive until the
     first frame, so the lap length is asked for when it is used. */
  var fixedLap = opts.lapMetres || 0;
  function lapLen() { return fixedLap || lapMetres(); }
  var samples   = opts.samples   || 720;
  var anti      = !!opts.anticlockwise;

  var half      = straight / 2;
  var bend      = Math.PI * radius;          // one semicircle
  var perimeter = 2 * straight + 2 * bend;

  /* Distance zero is the left end of the top straight, running clockwise, so
     it lines up with where an SVG path written `M left,top H right A…` starts
     drawing. Keeping those two in step is what lets a dash and a dot describe
     the same position.

     Anticlockwise tracks are this, mirrored — see `mirror` below. Nothing in
     here knows about that, and it should stay that way. */
  function trueAt(d) {
    d = d % perimeter;
    if (d < 0) d += perimeter;
    var th;
    if (d <= straight) {                                    // top straight, →
      return { x: -half + d, y: -radius, tx: 1, ty: 0 };
    }
    if (d <= straight + bend) {                             // right bend, ↓
      th = (d - straight) / radius;
      return { x: half + radius * Math.sin(th), y: -radius * Math.cos(th),
               tx: Math.cos(th), ty: Math.sin(th) };
    }
    if (d <= 2 * straight + bend) {                         // bottom straight, ←
      return { x: half - (d - straight - bend), y: radius, tx: -1, ty: 0 };
    }
    th = (d - 2 * straight - bend) / radius;                // left bend, ↑
    return { x: -half - radius * Math.sin(th), y: radius * Math.cos(th),
             tx: -Math.cos(th), ty: -Math.sin(th) };
  }

  /* True space → screen. The squash lands here and nowhere else. */
  function toScreen(p) {
    var tx = p.tx, ty = p.ty * squash;
    var tl = Math.sqrt(tx * tx + ty * ty) || 1;
    /* Outward normal is the tangent turned a quarter clockwise: on the top
       straight that is (0,-1), which points off the track, as it should. */
    var nx = ty / tl, ny = -tx / tl;
    return {
      x: cx + p.x,
      y: cy + p.y * squash,
      tx: tx / tl, ty: ty / tl,
      nx: nx, ny: ny,
      angle: Math.atan2(ty, tx) * 180 / Math.PI
    };
  }

  /* ---- running it the other way ------------------------------------------
     A real track is run anticlockwise, starting on the bottom straight. That
     is not a second parameterisation of the stadium: it is this one reflected
     about its own centre line, y -> 2cy - y.

     Check each piece against trueAt above. Zero, the left end of the TOP
     straight, lands on the left end of the BOTTOM straight. The top straight
     running right becomes the bottom straight running right. The right bend
     going down becomes the right bend going up. Exactly the mockup.

     Doing it as a mirror rather than a second set of cases buys the thing
     that matters: a reflection is an isometry, so every length is untouched.
     `cum`, `screenLength` and therefore `dashFraction` are computed once, in
     clockwise space, and remain correct — the oblique trap is not reopened,
     because nothing about the squash has changed.

     The outward normal reflects too, and stays outward: outwardness is a fact
     about the point and the shape, not about handedness. That is why this is
     applied to the finished screen point rather than folded into toScreen,
     whose normal is derived by turning the tangent a quarter CLOCKWISE — a
     rule a reflection would otherwise silently invert, and the first sign of
     it would be the start tick struck into the infield. */
  function mirror(p) {
    if (!anti) return p;
    return {
      x: p.x, y: 2 * cy - p.y,
      tx: p.tx, ty: -p.ty,
      nx: p.nx, ny: -p.ny,
      angle: -p.angle
    };
  }

  /* Cumulative *screen* length at each sample of true arc-length. Built once;
     720 samples of hypot is nothing, and it is the only honest way to convert
     a true-space distance into a dash offset on a squashed path.

     Deliberately measured before the mirror: see above, it changes no length. */
  var cum = new Array(samples + 1);
  cum[0] = 0;
  var prev = toScreen(trueAt(0));
  for (var i = 1; i <= samples; i++) {
    var pt = toScreen(trueAt(i / samples * perimeter));
    var dx = pt.x - prev.x, dy = pt.y - prev.y;
    cum[i] = cum[i - 1] + Math.sqrt(dx * dx + dy * dy);
    prev = pt;
  }
  var screenLength = cum[samples];

  function wrap(f) {
    f = f % 1;
    if (f < 0) f += 1;
    return f;
  }

  function r2(n) { return Math.round(n * 100) / 100; }

  return {
    straight: straight, radius: radius, squash: squash,
    cx: cx, cy: cy,
    perimeter: perimeter,
    screenLength: screenLength,
    /** The lap this oval is currently measuring, m — a function, because on a
     *  console set to miles it changes when the setting does. */
    lapMetres: lapLen,

    /**
     * SVG `d` for the rail. `inset` pulls it inwards, which is how concentric
     * lanes are drawn: a stadium offset inwards keeps its straights and loses
     * radius, so the lanes stay parallel the whole way round.
     *
     * Under squash the semicircles become half-ellipses — still one path, still
     * a constant stroke width. True perspective (near straight wider than far)
     * would need a tapering stroke, which means filling a polygon instead of
     * stroking a path: a lot of work for a subtle gain. Not done.
     */
    pathD: function (inset) {
      var r = radius - (inset || 0), ry = r * squash;
      var l = r2(cx - half), rt = r2(cx + half);
      var t = r2(cy - ry), b = r2(cy + ry);
      r = r2(r); ry = r2(ry);
      /* The same mirror, written out. Start on the bottom edge and take the
         bends the other way round — sweep 0, because from the bottom-right
         corner it is the anticlockwise arc that bulges away from the infield
         and the clockwise one that cuts straight through it.

         This must begin where atFraction(0) is and wind the way the dot does,
         or the bright arc and the head part company: `stroke-dasharray`
         measures from the start of the path as written, and knows nothing
         about which end anybody meant. */
      if (anti) {
        return 'M ' + l + ' ' + b + ' H ' + rt +
               ' A ' + r + ' ' + ry + ' 0 0 0 ' + rt + ' ' + t +
               ' H ' + l +
               ' A ' + r + ' ' + ry + ' 0 0 0 ' + l + ' ' + b + ' Z';
      }
      return 'M ' + l + ' ' + t + ' H ' + rt +
             ' A ' + r + ' ' + ry + ' 0 0 1 ' + rt + ' ' + b +
             ' H ' + l +
             ' A ' + r + ' ' + ry + ' 0 0 1 ' + l + ' ' + t + ' Z';
    },

    /** Screen point + tangent + outward normal at a fraction of one lap. */
    atFraction: function (f) { return mirror(toScreen(trueAt(wrap(f) * perimeter))); },

    /** Same, from metres run. Laps beyond the first simply wrap. */
    at: function (metres) { return this.atFraction((metres || 0) / lapLen()); },

    /**
     * Dash length for a path carrying `pathLength="1000"`, such that the arc
     * ends exactly under `atFraction(f)`. See the oblique trap above.
     */
    dashFraction: function (f) {
      var x = wrap(f) * samples;
      var i = Math.floor(x);
      var s = i >= samples ? cum[samples]
                           : cum[i] + (cum[i + 1] - cum[i]) * (x - i);
      return 1000 * s / screenLength;
    },
    dash: function (metres) { return this.dashFraction((metres || 0) / lapLen()); },

    laps:        function (metres) { return Math.floor((metres || 0) / lapLen()); },
    lapFraction: function (metres) { return wrap((metres || 0) / lapLen()); }
  };
}

/* ===========================================================================
   1b. THE ELEVATION PROFILE
   ---------------------------------------------------------------------------
   The guided hero in three of the four directions is the same idea: the whole
   walk drawn end to end as ground, with the part already covered picked out
   bright and a marker showing where you are on it.

   THE LINE IS THE DECK. Not an impression of it — the actual thing the motor
   is going to do, plotted against the same clock.

   This was got wrong once, in a way worth writing down. The first version drew
   a vertex at the *middle* of each segment and joined those up, which makes a
   handsome rolling landscape and is a lie: it slopes continuously while the
   deck is holding dead flat, and it agrees with the machine at exactly two
   instants per segment. Walking on it, the line rises under your marker while
   the deck does nothing, then flattens out just as the deck starts to climb.
   Reported from the belt within minutes, and quite right.

   What the deck actually does — see MainActivity.driveIncline — is hold, move,
   hold. At a segment boundary it starts stepping [INCLINE_STEP] percent every
   [INCLINE_EVERY_MS], so a flat-to-six-and-a-half change takes about twenty
   seconds, and then it sits there for the rest of the segment. So that is what
   gets drawn: a flat run, a ramp of the real duration, a flat run. Every slope
   on screen is a slope the motor is making, and every flat is a flat.

   The same arc-length trap as the track applies, for the same reason: progress
   along the *time* axis is not progress along the drawn line, because a ramp
   covers more path per second than a flat. So `dashAt` walks the real polyline
   rather than assuming the two are proportional, and the bright line ends
   underneath the marker instead of somewhere near it. The staircase makes this
   matter more, not less — the risers are nearly vertical and eat drawn length
   without eating any clock.
   =========================================================================== */

/**
 * Seconds the deck takes per percent of grade change.
 *
 * MainActivity moves it one percent at a time, no oftener than every three
 * seconds. If either of those constants changes there, change this — a drawing
 * that claims to be the machine has to be kept honest by hand.
 */
var DECK_SEC_PER_PCT = 3;

/**
 * @param steps  plan steps as Kotlin sends them: {start, end, incline, label}
 * @param opts.width, opts.height   the drawing box, px
 * @param opts.headroom             px kept clear at the top for the marker
 * @param opts.startIncline         grade the deck is on at t=0; chooseGuided
 *                                  writes zero, so that is the default
 * @param opts.samples              [[metres, metres above sea level], ...] for
 *                                  a GPX route: the ground as it was recorded,
 *                                  not as the deck will approximate it. When
 *                                  this is given it *is* the line, and the
 *                                  segments are used for nothing but the pins.
 *                                  See the note below on why it wins.
 */
function profile(steps, opts) {
  opts = opts || {};
  var W = opts.width || 576;
  var H = opts.height || 200;
  var headroom = opts.headroom == null ? 24 : opts.headroom;

  steps = steps || [];
  if (!steps.length) {
    return { empty: true, d: '', fill: '', pins: [], total: 0, hi: 0, lo: 0,
             length: 0, absolute: false, yFor: function () { return H; },
             xFor: function () { return 0; },
             valueAt: function () { return 0; },
             atSeconds: function () { return { x: 0, y: H }; },
             atMetres: function () { return { x: 0, y: H }; },
             dashAt: function () { return 0; } };
  }

  var total = steps[steps.length - 1].end || 1;
  var i;

  /* ---- what the deck actually does ------------------------------------
     Hold, move, hold. At each segment boundary the deck starts stepping
     towards the new grade at DECK_SEC_PER_PCT per percent, and then it sits.

     Crucially it does not always get there. A segment can end before the deck
     has finished travelling — on a five-minute walk the segments are fifteen
     to thirty-five seconds and a jump to nine and a half percent needs nearly
     thirty, so the deck spends the whole walk chasing targets it never
     reaches. Drawing the plan's intent there would be drawing a hill nobody
     climbs. Each segment therefore starts from wherever the deck genuinely got
     to in the last one, and the line shows the shortfall.

     A short plan consequently looks much flatter than its template. That is
     not the drawing being timid; it is what a five-minute rolling-hills walk
     is. */
  var reach = [];
  var here = opts.startIncline == null ? 0 : opts.startIncline;
  var from = here;
  for (i = 0; i < steps.length; i++) {
    var seconds = steps[i].end - steps[i].start;
    var delta = steps[i].incline - here;
    var most = seconds / DECK_SEC_PER_PCT;         // percent it can travel
    var got = Math.abs(delta) <= most ? steps[i].incline
                                      : here + (delta > 0 ? most : -most);
    reach.push({ from: here, to: got,
                 ramp: Math.abs(got - here) * DECK_SEC_PER_PCT });
    here = got;
  }

  /* ---- gradient, or the ground it describes? --------------------------
     A template's x axis is seconds and its y axis is grade: the plan is a
     shape in time, and there is no distance to integrate over until somebody
     picks a pace.

     A route is different. Its steps are metres of real ground, so the honest
     drawing is the ground — cumulative elevation — and plotting grade there
     misleads. Reported from a walk on 2026-08-07: a steady -3% drew as a flat
     line, because an unchanging gradient *is* flat on a gradient axis, and it
     read as level ground. Worse, a decline easing -3 → -2 → -1 drew as a
     rising line and looked like a climb, while the walker was still going down
     and the coach was correctly saying the decline was ending. Two readings of
     one picture, and the picture was the one that was wrong.

     Integrating settles the jaggedness too: a 1% rung is a visible step on a
     gradient axis, but on an elevation axis it is a change of slope — which is
     what a hill actually looks like. */
  var byDistance = opts.byDistance != null ? !!opts.byDistance : planByDistance;
  var hi, lo, elevAt = null;

  /* ---- the ground as recorded, when we have it ------------------------
     A GPX route arrives with the elevation the phone measured, sampled every
     few metres, and where that exists it wins outright over anything
     reconstructed from the published segments. Not a refinement — a
     correction. Those segments have been through three lossy steps by the time
     they get here: gradient averaged over a 150 m window, quantised to half a
     percent, then clamped at the deck's -3% floor. The first flattens a summit,
     the second stairsteps a smooth valley, and the third is the one that shows:
     a 6% descent and a 3% descent draw as the same line, because the deck can
     only offer one of them.

     So the strip draws the hill that was walked, in metres above sea level, and
     the deck does what the deck can. Those are two different claims and the
     drawing should only ever make the first one. */
  var samples = (opts.samples && opts.samples.length > 1) ? opts.samples : null;

  if (samples) {
    hi = lo = samples[0][1];
    for (i = 1; i < samples.length; i++) {
      if (samples[i][1] > hi) hi = samples[i][1];
      if (samples[i][1] < lo) lo = samples[i][1];
    }
    /* A route along a canal is flat, and an axis fitted to two metres of noise
       would draw it as an alpine stage. Twelve metres minimum, centred on the
       ground that is there. */
    if (hi - lo < 12) {
      var mid = (hi + lo) / 2;
      hi = mid + 6; lo = mid - 6;
    }
  } else if (byDistance) {
    // Elevation in metres at the end of each segment: rise = grade% × run.
    var elev = 0;
    elevAt = [0];
    for (i = 0; i < steps.length; i++) {
      elev += (reach[i].to / 100) * (steps[i].end - steps[i].start);
      elevAt.push(elev);
    }
    hi = lo = elevAt[0];
    for (i = 1; i < elevAt.length; i++) {
      if (elevAt[i] > hi) hi = elevAt[i];
      if (elevAt[i] < lo) lo = elevAt[i];
    }
    if (hi - lo < 1) hi = lo + 1;             // never a zero-height axis
  } else {
    /* The axis comes off the grades that get drawn, not the ones that were
       asked for — an axis topped at 9.5% over a line that only reaches 6 is
       three separate lies in one label. */
    hi = 4; lo = 0;
    for (i = 0; i < reach.length; i++) {
      if (reach[i].to > hi) hi = reach[i].to;
      if (reach[i].to < lo) lo = reach[i].to;
    }
    hi = Math.ceil(hi * 2) / 2;               // to the nearest half percent
  }

  function yFor(v) {
    return H - ((v - lo) / (hi - lo)) * (H - headroom);
  }
  function xFor(t) { return Math.max(0, Math.min(1, t / total)) * W; }

  function vertex(t, v, label) {
    return { t: t, v: v, x: xFor(t), y: yFor(v), label: label };
  }

  /** Elevation partway through segment [i], by linear interpolation. */
  function elevAtT(i, t) {
    var s = steps[i];
    var span = s.end - s.start || 1;
    var f = Math.max(0, Math.min(1, (t - s.start) / span));
    return elevAt[i] + (elevAt[i + 1] - elevAt[i]) * f;
  }


  /** Recorded altitude at x metres, interpolated between samples. */
  function sampleAt(x) {
    if (x <= samples[0][0]) return samples[0][1];
    var last = samples[samples.length - 1];
    if (x >= last[0]) return last[1];
    for (var j = 1; j < samples.length; j++) {
      if (x <= samples[j][0]) {
        var span = samples[j][0] - samples[j - 1][0] || 1;
        var f = (x - samples[j - 1][0]) / span;
        return samples[j - 1][1] + (samples[j][1] - samples[j - 1][1]) * f;
      }
    }
    return last[1];
  }

  var pts = [], crests = [];
  var r, arriveT, arrive;

  if (samples) {
    for (i = 0; i < samples.length; i++) pts.push(vertex(samples[i][0], samples[i][1]));
    /* The pins still come off the segments rather than off the summits of the
       recorded ground, because a pin marks the moment the deck finishes moving
       — something you feel underfoot. A crest in the samples is scenery. */
    for (i = 0; i < steps.length; i++) {
      arriveT = steps[i].start + reach[i].ramp;
      if (arriveT <= total) {
        crests.push(vertex(arriveT, sampleAt(arriveT), steps[i].label));
      }
    }
  } else {
    pts.push(vertex(0, byDistance ? elevAt[0] : from));
    for (i = 0; i < steps.length; i++) {
      r = reach[i];
      arriveT = steps[i].start + r.ramp;
      arrive = vertex(arriveT, byDistance ? elevAtT(i, arriveT) : r.to, steps[i].label);
      // A zero-length ramp would put two vertices on the same spot; skip it.
      if (r.ramp > 0) pts.push(arrive);
      crests.push(arrive);
      if (steps[i].start + r.ramp < steps[i].end) {
        pts.push(vertex(steps[i].end,
                        byDistance ? elevAt[i + 1] : r.to, steps[i].label));
      }
    }
  }

  var d = 'M ' + pts.map(function (p) {
    return p.x.toFixed(1) + ' ' + p.y.toFixed(1);
  }).join(' L ');

  /* Cumulative drawn length, so a time can be turned into a dash offset. */
  var cum = [0];
  for (i = 1; i < pts.length; i++) {
    var dx = pts[i].x - pts[i - 1].x, dy = pts[i].y - pts[i - 1].y;
    cum.push(cum[i - 1] + Math.sqrt(dx * dx + dy * dy));
  }
  var length = cum[cum.length - 1] || 1;

  /** Where the marker goes at `t` seconds in. */
  function atSeconds(t) {
    t = Math.max(0, Math.min(total, t || 0));
    for (var j = 1; j < pts.length; j++) {
      if (t <= pts[j].t) {
        var span = pts[j].t - pts[j - 1].t || 1;
        var f = (t - pts[j - 1].t) / span;
        return { x: pts[j - 1].x + (pts[j].x - pts[j - 1].x) * f,
                 y: pts[j - 1].y + (pts[j].y - pts[j - 1].y) * f,
                 seg: j - 1, f: f };
      }
    }
    var e = pts[pts.length - 1];
    return { x: e.x, y: e.y, seg: pts.length - 2, f: 1 };
  }

  /** Dash length for a path carrying pathLength="1000". */
  function dashAt(t) {
    var p = atSeconds(t);
    var base = cum[p.seg];
    var segLen = cum[p.seg + 1] - cum[p.seg];
    return 1000 * (base + segLen * p.f) / length;
  }

  return {
    empty: false,
    total: total, hi: hi, lo: lo, width: W, height: H, length: length,
    /** What the y axis means: 'm' of elevation for a route, '%' of grade for
     *  a template. A caller labelling the axis must read this, not assume. */
    unit: byDistance ? 'm' : '%',
    byDistance: byDistance,
    /**
     * True when the y axis is metres above sea level, from the route's own
     * recorded elevation, rather than rise integrated from the segments.
     *
     * Worth asking about before labelling an axis: "330 m" beside a line that
     * means "thirty metres up from where you started" is a different and
     * wrong claim.
     */
    absolute: !!samples,
    /** What the line reads at x, in whatever the unit is. */
    valueAt: samples ? sampleAt : function (x) {
      var p = atSeconds(x);
      return lo + (H - p.y) / (H - headroom) * (hi - lo);
    },
    d: d,
    fill: d + ' L ' + W + ' ' + H.toFixed(1) + ' L 0 ' + H.toFixed(1) + ' Z',
    /**
     * One per segment, at the moment the deck finishes arriving at that
     * segment's grade — which is a real event you can feel, unlike a vertex
     * that only exists because the polyline needed a corner.
     */
    pins: crests,
    yFor: yFor, xFor: xFor,
    atSeconds: atSeconds,
    /** The same function under the name a route should call it by: for a route
     *  the x axis is metres of ground, and `atSeconds` reads as a bug. */
    atMetres: atSeconds,
    dashAt: dashAt
  };
}


/* ===========================================================================
   2. THE STATE CONTRACT
   ---------------------------------------------------------------------------
   Kotlin pushes one flat Snapshot at 5 Hz (Session.kt: Snapshot.toJson). The
   handoff assumes something richer and nested. Rather than churn the Kotlin —
   which is the part that is proven on hardware and has no business changing
   for a repaint — the flat frame is adapted here, once, into the documented
   shape. Every UI then reads the same object and none of them re-derive laps
   or climb five separate ways.

   Two things are derived rather than received:

   * `session.climb` — metres ascended. Kotlin does not track it; integrating
     Δdistance × grade on this side is accurate enough for a number displayed
     to the nearest metre, and costs nothing.
   * `control` — casual or guided, which is simply whether a plan was resolved.

   `phase` deliberately does NOT become 'fault' when the safety key is out.
   Pulling the key is an interrupt, not a route: it preempts whatever is on
   screen, and putting the key back returns to exactly where the user was with
   the session intact. A UI reads `safetyKey` and paints over the top.
   =========================================================================== */

var climbM = 0;
var lastDistance = 0;

/** New walk, or the odometer went backwards: start the climb count again. */
function resetDerived() { climbM = 0; lastDistance = 0; }

function adapt(raw) {
  raw = raw || {};
  var distance = raw.distance || 0;
  var incline  = raw.incline  || 0;
  var mode     = (raw.mode || 'welcome').toLowerCase();

  if (distance < lastDistance - 1 || mode === 'welcome') {
    resetDerived();
  } else if (distance > lastDistance && incline > 0) {
    /* Grade is a percentage, so rise = run × grade/100. At walking speeds the
       difference between that and the true sine is under half a percent, well
       inside the noise on a whole-metre odometer.

       `incline > 0` because this is ascent, not net elevation change. Summing
       the signed rise gave "Local loop 5k" — 5 km, 34 m of climbing — a climb
       of -1.5 m, because a loop comes back down everything it went up. Every
       card reading this one says CLIMBED. It is also the definition the rest of
       the console already uses: loopedClimb() below, Route.outAndBack in
       Kotlin, and the `climb_m` each route arrives with all sum absolute rise.
    */
    climbM += (distance - lastDistance) * incline / 100;
  }
  lastDistance = distance;

  // Before the state is handed on, so every formatter below and every render
  // that follows agrees with the setting.
  setUnits(raw.units);

  var segments = raw.segments || 0;
  /* A lap is a unit and follows the setting: 400 m, or a real quarter mile at
     402.336 m. `setUnits` above has already run, so this is the right one.

     It used to be 400 m in both systems, on the grounds that the imperial
     label reads 0.25 mi and 400 m is 0.2485 mi — near enough for one lap, and
     changing it meant changing every track() as well or the ring and the
     counter would disagree. What that argument missed is that the error does
     not stay at one lap's worth: it is 2.34 m every time round and it stacks.
     By lap twelve the counter turned over 28 m early, which the walker saw as
     a ring reading 12 beside a distance reading 2.98 MI. Both track() and this
     now take the length from lapMetres(), so they move together. */
  var lapM = lapMetres();
  var laps = Math.floor(distance / lapM);

  return {
    profile:  raw.who || '',
    control:  segments > 0 ? 'guided' : 'casual',

    /* welcome | warmup | active | paused | cooldown | summary.
       'active' rather than Kotlin's 'running' because the handoff says active
       and a run is a mode, not a phase — 'running' meant both. */
    phase:    mode === 'running' ? 'active' : mode,

    /* The console's unit setting, carried so an interface can pick a word as
       well as a number — "2.25 MI IN" needs both. */
    units:    IMPERIAL ? 'mi' : 'km',
    imperial: IMPERIAL,

    /* `speed` is the pace the console is holding — the setpoint. It is not the
       odometer estimate, and that is deliberate: see Snapshot.speed in
       Session.kt. Showing the estimate is what made the dial wander by a couple
       of tenths whenever the deck tilted, so a 0.1 press landed 0.2 away.

       `measured` is that estimate, kept for anyone who wants it, and `slipping`
       is the case it exists to catch — the belt genuinely not reaching what was
       asked for. Nothing has to draw either. */
    belt:     { speed: raw.speed || 0, incline: incline,
                measured: raw.beltKph || 0,
                slipping: !!raw.slipping },

    /* `suggest` is the pace the plan would like, and it is a number for the
       walker to take or ignore — every interface renders it as something you
       can tap, and the tap is the walker acting.

       It is *not* a guarantee about the console any more. "Nothing may apply
       this to the belt" was the project's suggest-only rule and that rule has
       been dropped so zone targeting can command speed; see SAFETY.md. This
       field is still only a proposal, and the field that will carry a driven
       speed is a different one. */
    targets:  { speed: raw.targetSpeed || 0,
                incline: raw.targetIncline || 0,
                suggest: raw.suggestPace || 0,
                inclineAuto: !!raw.inclineAuto },

    /* `elapsed` here is *plan* time — wrapped into the current lap when the
       route is a circuit, so a hero drawing one lap of ground can use it
       directly and never has to know about looping. `session.elapsed` is still
       the whole walk. */
    plan:     { name: raw.plan || '', steps: planSteps,
                loops: !!raw.planLoops,
                lap: raw.planLap || 1,
                elapsed: raw.planElapsed == null ? (raw.elapsed || 0) : raw.planElapsed },

    segment:  { index: raw.segment || 0, count: segments,
                /* Whether the walk is standing on one of them yet. A route
                   warms up before it starts, so "a walk with a plan" and "a
                   walk that has begun walking it" came apart: the plan is
                   fourteen stretches long and the walker is on none of them,
                   which Kotlin sends as segment 0. Anything reporting the
                   stretch you are on wants this rather than `count` — a paused
                   warm-up read "SEG 0/14", and one interface managed
                   "-1 down, 15 waiting". */
                started: (raw.segment || 0) > 0,
                name: raw.segmentLabel || '',
                secondsLeft: raw.segmentLeft || 0,
                leftIsDistance: !!raw.segmentLeftIsDistance,
                /* Preformatted, because a route measures the stretch you are on
                   in metres and a template measures it in seconds, and that
                   conditional belongs in one place.
                   The first route walked rendered a 275 m opening stretch as
                   "4:35 left" — the number was the distance, read as a clock. */
                leftLabel: raw.segmentLeftIsDistance
                  ? distanceLeft(raw.segmentLeft || 0)
                  : mmss(raw.segmentLeft || 0),
                nextName: raw.nextLabel || '',
                nextIncline: raw.nextIncline || 0 },

    /* The coach's closing line, asked for before the walk ends so it is here
       when the summary appears rather than arriving after it. */
    summaryLine: raw.summaryLine || '',

    session:  { elapsed: raw.elapsed || 0,
                distance: distance,
                calories: raw.calories || 0,
                climb: climbM,
                laps: laps,
                lapFraction: (distance % lapM) / lapM,
                /* Carried so an interface can say how long a lap is without
                   knowing the rule, and so none of them re-derive the count
                   from a constant of their own — which is exactly how the
                   counter and the ring came apart. */
                lapMetres: lapM,
                pulse: raw.pulse || 0,
                avgSpeed: raw.avgSpeed || 0, maxSpeed: raw.maxSpeed || 0,
                avgIncline: raw.avgIncline || 0, maxIncline: raw.maxIncline || 0,
                avgPulse: raw.avgPulse || 0, maxPulse: raw.maxPulse || 0,

                /* The walker's own maximum, 0 when they have not given an age.
                   Zero is the ordinary case and the whole UI has to cope with
                   it: no age means no zones, and a console that drew five bars
                   off 220-minus-a-guess would be inventing physiology. */
                hrMax: raw.hrMax || 0,

                /* Seconds per zone, index 0-5, where 0 is below zone 1. Empty
                   when there is no maximum to divide by. */
                zones: raw.zoneSecs || [],

                /* Which zone the walker is in right now, and the bpm ladder
                   behind the answer.

                   `zone` is **-1 for "no reading"**, and the explicit null
                   check is the whole reason this is three lines rather than
                   `raw.zone || -1`: zone 0 is a real answer meaning "below
                   the bottom of zone 1", and `||` would quietly turn it into
                   the no-reading case. See HrZones.zoneOf, which has a test
                   named after this.

                   `zoneFloors` is the ladder — every boundary, not just the
                   one in force — because a line coloured by zone has to know
                   where it crosses. Empty when the walker has no age. */
                zone: raw.zone == null ? -1 : raw.zone,
                zoneFloors: raw.zoneFloors || [],
                /* The band in force, bpm. Both 0 when there is no reading, and
                   `to` is the formula maximum in zone 5 — which people go
                   past, so draw that one as open-ended. */
                zoneBand: { from: raw.zoneFrom || 0, to: raw.zoneTo || 0 },

                /* Filled once, when the belt stops. See History.kt. */
                achievements: raw.achievements || [] },

    safetyKey: raw.dmk ? 'out' : 'in',

    /* The belt is turning with no workout running, and the console cannot make
       it stop.

       Every interface paints over the top of everything for this, the way it
       does for the safety key — and note that it means the *opposite*: the
       safety key being out is a belt that has already stopped.

       On 2026-09-12 a belt ran at 4.3 km/h for two minutes after a walk ended,
       through six hundred stop commands, one of which the board accepted and
       reported back as `Pause` before ignoring it. The console knew the whole
       time and said so only in logcat, which is not where somebody standing on
       a moving belt is looking.

       There is no software remedy for a board that lies about its own motor.
       The person is the actuator, so the screen has to tell them, and tell
       them the one thing that always works: the physical stop. */
    runaway:  { active: (raw.runawayKph || 0) > 0,
                kph: raw.runawayKph || 0,
                /* Preformatted, in whichever unit is set. Converted once, here,
                   because this is not the message to get wrong. */
                label: spd(raw.runawayKph || 0) + ' ' + spdUnit() },
    fan:       raw.fan || 0,

    /* How the control board is behaving. 'ok', or one of two kinds of trouble
       that deserve different words:

         'locked' — it wants VerifySecurity and the console is authenticating.
                    Recoverable, usually within a second, and nothing the person
                    needs to do.
         'quiet'  — it is refusing frames for some other reason. The numbers on
                    screen are the last good ones, not current.

       Both used to be invisible. On 2026-08-07 a locked board produced a
       console that could navigate but not act, with nothing on screen to say
       so, and the morning went into guessing at hardware. A UI that shows this
       turns that into a sentence anyone can read. */
    board:     raw.boardLocked ? 'locked' : (raw.boardOk === false ? 'quiet' : 'ok'),

    /* Seconds left in a timed phase, and whether the belt is being eased to a
       halt ("stopping" or ""). The console commands every speed at once now,
       so "warmup", "resuming" and "cooldown" no longer occur — the only
       gradual speed change left is a stop. */
    phaseLeft: raw.phaseLeft || 0,
    /* How long that phase runs in total, so a progress bar has a denominator.
       Every interface used to assume 120 s. */
    phaseTotal: raw.phaseTotal || 0,
    ramping:   raw.ramping || '',

    raw: raw
  };
}

/**
 * The five heart-rate zones, plus the resting band under them.
 *
 * `from` is a share of the walker's *range* — of their heart-rate reserve
 * under Karvonen, of their maximum without one — on the textbook 50/60/70/
 * 80/90 split. It is not a share of maximum on its own any more; see
 * zoneFloorsFor below, which is what turns these into bpm.
 *
 * The percentages stay off the screen because they are the crude part: the
 * maximum behind them is a formula with ±10-12 bpm of spread between two
 * people of the same age, so every boundary is softer than a printed "80%"
 * makes it look.
 *
 * `name` is what gets drawn, and the words are the ones consumer wrist devices
 * print rather than the plainer effort labels this file used to carry — the
 * trade that buys, and what it costs, is written out in HrZones.ZONE_NAMES.
 * Six colours running cool to hot, the same six in every theme, so a glance at
 * the summary means the same thing whichever UI is on.
 *
 * Zone 0's grey and zone 1's blue were retuned after the live graph reached
 * the console — zone 1 was a cyan, which is the wrong hue for low intensity
 * and the same hue as this interface's accent, and zone 0 was dark enough on a
 * navy panel to read as a break in the line rather than as a colour. The
 * reasoning is written out once, in HrZones.ZONE_COLOURS.
 *
 * Duplicated in HrZones.kt for anything Kotlin publishes. The two are held to
 * each other by tools/uitest/zones.js, which reads the palette and the names
 * straight out of the Kotlin source.
 */
var ZONES = [
  { key: 'z0', name: 'Resting',        from: 0.00, colour: '#7e8b95' },
  { key: 'z1', name: 'Low intensity',  from: 0.50, colour: '#5a9ae0' },
  { key: 'z2', name: 'Weight control', from: 0.60, colour: '#5fc08a' },
  { key: 'z3', name: 'Aerobic',        from: 0.70, colour: '#e0c264' },
  { key: 'z4', name: 'Anaerobic',      from: 0.80, colour: '#e08a4a' },
  { key: 'z5', name: 'Maximum',        from: 0.90, colour: '#d75d5d' }
];

/* ---- the zone arithmetic, page side -------------------------------------
   A deliberate second copy of HrZones.kt, and the comment is here so the next
   person knows it is deliberate.

   Kotlin computes the walker's floors once and sends them down, and for the
   live HUD that is what gets used — `Stride.hrZones()`. Two things need the
   arithmetic itself rather than one walker's answer:

     * the settings screen, which draws the zones of whichever person is being
       edited, and that person is usually not the one walking;
     * every interface opened standalone in a desktop browser with no bridge
       behind it, which is how these screens are actually developed.

   The pair is pinned against each other by tools/uitest — the same handful of
   ages and resting rates are asserted in HrZonesTest.kt and here, so the two
   cannot drift apart quietly. If you change a boundary, change it in three
   places and the test will tell you which one you forgot.
   ------------------------------------------------------------------------ */

var AGE_MIN = 13, AGE_MAX = 100;
/* What the console proceeds on when the prompt is skipped. The population
   middle, and the age at which Tanaka and the old 220-minus-age agree — so it
   is the one age where using either formula is not a choice. Mirrors
   HrZones.ASSUMED_AGE. */
var ASSUMED_AGE = 40;
var RHR_MIN = 30, RHR_MAX = 100;
/* What a hand-typed maximum is allowed to be. A measured ceiling beats a
   formula and this is the door for one; the range is so the door is not also
   how a resting rate typed into the wrong box gets in. Mirrors
   HrZones.MAX_RANGE. */
var MAX_MIN = 120, MAX_MAX = 220;

/* Tanaka, 208 - 0.7 x age. Was 220 - age, which nobody has ever found a study
   for; the two differ by up to six beats at the ends of the range, which is
   most of a zone. 0 when the age is one the formula does not mean anything
   for — extrapolation dressed as physiology is the thing to avoid here. */
function maxPulse(age, override) {
  /* A maximum the walker measured wins outright, and works without an age:
     "no age means no zones" is there so the console never invents a number,
     and a measured ceiling is the opposite of an invented one. */
  override = override || 0;
  if (override >= MAX_MIN && override <= MAX_MAX) return override;
  age = age || 0;
  if (age < AGE_MIN || age > AGE_MAX) return 0;
  return Math.round(208 - 0.7 * age);
}

/* The bpm each zone starts at, 0-5, or [] when there is no usable maximum.

   Karvonen on the reserve when there is a believable resting rate, a flat
   share of maximum when there is not. Index 0 is the bottom of the range, so
   floors[z] is always "the lowest pulse that counts as zone z". */
function zoneFloorsFor(age, restingHr, maxOverride) {
  var max = maxPulse(age, maxOverride);
  if (!max) return [];
  var rhr = restingHr || 0;
  var karvonen = rhr >= RHR_MIN && rhr <= RHR_MAX && rhr < max;
  var base = karvonen ? rhr : 0;
  var span = max - base;
  var out = [], i;
  for (i = 0; i < ZONES.length; i++) {
    out.push(Math.round(base + ZONES[i].from * span));
  }
  return out;
}

/* Which zone a pulse falls in, or -1 when the question cannot be answered.

   -1 and not 0. Zone 0 is a real answer meaning "below the bottom of zone 1";
   "no reading" is a different thing and must look different, or a graph paints
   a disconnected strap grey and calls it resting. A pulse of 0 is always the
   second one — the board's grip field sits at zero all walk on a machine with
   no grips wired in. */
function zoneOf(bpm, floors) {
  if (!bpm || bpm <= 0 || !floors || floors.length < ZONES.length) return -1;
  var z = 0, i;
  for (i = 1; i < ZONES.length; i++) if (bpm >= floors[i]) z = i;
  return z;
}

/* The colour for a pulse, or '' when there is no answer.

   '' rather than the zone 0 grey, for the reason in zoneOf: a caller that
   wants "leave it alone" and a caller that wants "grey" are different callers,
   and the live BPM box is the first one. */
function zoneColour(bpm, floors) {
  var z = zoneOf(bpm, floors);
  return z < 0 ? '' : ZONES[z].colour;
}

/* What the belt is doing about the target zone, in words the HUD can print.

   Returns { on, auto, badge, text, colour }:

     on      a zone is targeted at all
     auto    the loop currently has the belt, as opposed to the walker
     badge   one glanceable word or two, for a gauge
     text    a short phrase for a legend line
     colour  the target zone's colour, or '' when nothing is being steered

   Two strings because the HUD has two places to say it and they are not the
   same size. `badge` goes under the speed gauge, which is where somebody
   looks when they want to know what the belt is about to do, and it is read
   from three feet away mid-stride — so it is upper case, short enough never
   to wrap, and carries the target zone number in itself. `text` goes in the
   heart-rate legend, which is 212px wide at 10px: everything here is under
   24 characters, and that is a constraint rather than a coincidence.

   Both are written from the belt's point of view rather than the walker's:
   "holding zone 3", never "you are in zone 3". The walker's own zone is
   already on the screen twice and the question this answers is the other
   one — what is about to happen to the treadmill under them.

   The frame is the only input. Nothing here re-derives a zone from a pulse:
   Kotlin decided it where the floors are cached, and a second opinion drawn
   beside the first is how a HUD ends up contradicting itself. */
function zoneAutoNote(s) {
  var off = { on: false, auto: false, badge: '', text: '', colour: '' };
  if (!s) return off;
  var target = s.zoneTarget || 0;
  if (target < 1 || target > 5) return off;

  var colour = ZONES[target].colour;
  var zone = s.zone == null ? -1 : s.zone;

  /* Taken by hand. Said plainly and without apology — this is a state the
     walker chose, and the console's job is to confirm it, not to nag them
     back into the loop. RESUME is the way back and it is in the menu. */
  if (!s.zoneAuto) {
    return { on: true, auto: false, badge: 'MANUAL', colour: colour,
             text: 'you have the belt' };
  }

  /* The board has run out of range. Ahead of the zone comparison because it
     is the more useful thing to say: a belt that cannot reach the zone is not
     "easing up to zone 4", it has stopped trying, and the walker deserves to
     know why the number is not moving. */
  if (s.zoneAtLimit) {
    return { on: true, auto: true, badge: 'AT LIMIT', colour: colour,
             text: 'belt at its limit' };
  }

  /* The pulse did not answer 1.5 km/h of climb — a strap on somebody else, a
     reading stuck low — and the loop has stopped climbing. After AT LIMIT,
     because a belt out of room is the plainer explanation when both hold;
     before the zone words, because "easing up" would be a lie. RESUME or a
     pulse that catches up clears it. */
  if (s.zoneNoResponse) {
    return { on: true, auto: true, badge: 'NO RESPONSE', colour: colour,
             text: 'pulse not answering' };
  }

  /* No reading. The belt is held, which is the safe answer and also the
     surprising one — somebody whose strap has just slipped should be told the
     treadmill has stopped adjusting rather than left to wonder. */
  if (zone < 0) {
    return { on: true, auto: true, badge: 'HOLDING', colour: colour,
             text: 'holding \u00b7 no reading' };
  }

  if (zone === target) {
    return { on: true, auto: true, badge: 'AUTO Z' + target, colour: colour,
             text: 'holding zone ' + target };
  }
  /* Outside the zone, but the loop has just moved and is waiting for the
     pulse to answer — at least 100 s, longer at a running effort. "Easing
     up" would promise a change that is not coming yet; "settling" says the
     belt is where it will stay for now. */
  if (s.zoneWaiting) {
    return { on: true, auto: true, badge: 'AUTO Z' + target, colour: colour,
             text: 'settling \u00b7 zone ' + target };
  }
  return {
    on: true, auto: true, badge: 'AUTO Z' + target, colour: colour,
    text: 'easing ' + (zone < target ? 'up' : 'down') + ' to zone ' + target
  };
}

/* Estimated VO2 max, ml/kg/min, or 0 when it cannot be estimated.

   Uth-Sorensen-Overgaard-Pedersen: 15.3 x max / resting. An estimate built on
   an estimate — the maximum is itself a formula — so it is worth watching move
   over months and worth nothing at all compared against somebody else's. The
   summary gates it on the walk having reached a real effort; a ratio of two
   maxima says nothing about a stroll, and printing a fitness score after one
   invites the reading that the stroll earned it. */
function vo2max(age, restingHr, maxOverride) {
  var max = maxPulse(age, maxOverride);
  if (!max || !restingHr || restingHr < RHR_MIN || restingHr > RHR_MAX) return 0;
  return 15.3 * max / restingHr;
}

/**
 * Turn the raw per-zone seconds into rows worth drawing.
 *
 * Zone 0 is dropped: "you spent four minutes below half your maximum" is the
 * warm-up and the cool-down, and listing it pushes the zones that mean
 * something down the screen. Zones with no time in them are dropped too — an
 * empty bar is a row that says nothing.
 *
 * `share` is against the *drawn* total rather than the session, so the bars
 * fill the width they are given and a walk that was half warm-up does not
 * render four stubs.
 *
 * Returns [] when there is nothing to show, which is the signal to fall back to
 * average and peak — see renderSummary in hud.html.
 *
 * `opts.zero` keeps zone 0 as a row, named `opts.zeroName` if given. The
 * owner asked for it on the HUD's summary (11 Dec 2026), so the rows add
 * up to the run less the seconds the strap did not read — which is the phase
 * 5 check, and is readable straight off the screen that way. Without it the
 * zone 0 is left out.
 */
function zoneRows(zones, opts) {
  opts = opts || {};
  if (!zones || zones.length < 2) return [];
  var rows = [], total = 0, i;
  for (i = opts.zero ? 0 : 1; i < zones.length && i < ZONES.length; i++) {
    var secs = zones[i] || 0;
    if (secs <= 0) continue;
    total += secs;
    rows.push({ zone: i, secs: secs, colour: ZONES[i].colour,
                name: i === 0 && opts.zeroName ? opts.zeroName : ZONES[i].name });
  }
  if (!total) return [];
  for (i = 0; i < rows.length; i++) rows[i].share = rows[i].secs / total;
  return rows;
}

/**
 * Draw a heart-rate trace, coloured by the zone it is in.
 *
 * Canvas rather than SVG: profile() and the shape
 * sparklines in this project already draw to canvas, a trace is a few hundred
 * segments that change once a second, and building that many SVG nodes five
 * times a second on Chromium 51 is not a thing to find out about on a
 * treadmill.
 *
 * **The colour changes at the crossing, not at the sample.** A segment that
 * spans a boundary is split where it crosses it and each piece is drawn in its
 * own colour. Painting the whole segment in its endpoint's colour would put
 * the change up to a bucket late — five seconds of the wrong zone, which on a
 * five-second bucket is the entire point of the graph.
 *
 * **A bpm of 0 is a gap.** The line breaks over it rather than joining across
 * it. Drawing through a dropout invents the beats nobody measured, and the
 * shape it invents is a smooth one.
 *
 * Colours come from ZONES, which both themes share — a glance at a zone means
 * the same thing in either. Everything else about the look is the caller's:
 * pass `bands:false` for a bare line, `width` for the stroke, `head:false` to
 * drop the dot on the end.
 *
 * @param cv       a <canvas>; its width and height attributes are the pixels
 * @param samples  [[elapsedSec, bpm, kph], ...] — Stride.hrTrace()'s shape
 * **`pace`** adds the belt speed as a second line, on a scale of its own,
 * drawn under the heart-rate line so the zone colours stay on top (phase 5,
 * the summary's plot: the owner's reference image has speed in cyan against a
 * zone-coloured pulse). The speed scale runs from just under the slowest
 * moving speed to just over the fastest, because what the overlay is for is
 * *when* the pace changed, and a scale from zero would flatten a 9.7 → 12.1
 * km/h run into the top third. A stopped belt is a gap, not a dive to the
 * floor. `pace` is true, or { colour, width, alpha }.
 *
 * @param cv       a <canvas>; its width and height attributes are the pixels
 * @param samples  [[elapsedSec, bpm, kph], ...] — Stride.hrTrace()'s shape
 * @param opts     { floors, span, minSpan, zero, zeroBand, zeroAlpha, rules,
 *                   ruleAlpha, bands, bandAlpha, width, head, headRadius, pace }
 * @return what was drawn — the bpm range, the time span, how many pieces and
 *         gaps, and the bpm/second of every split. Nothing on the page needs
 *         it; it is how the headless suite sees a canvas that draws nothing.
 */
function hrGraph(cv, samples, opts) {
  opts = opts || {};
  var out = { lo: 0, hi: 0, span: 0, drawn: 0, gaps: 0, splits: [], zones: [],
              head: null, zeroPx: 0, pad: 0,
              pace: { lo: 0, hi: 0, drawn: 0 }, grade: { top: 0, drawn: 0 } };
  var z, i;
  for (z = 0; z < ZONES.length; z++) out.zones.push(0);

  if (!cv || !cv.getContext) return out;
  var c = cv.getContext('2d');
  if (!c) return out;
  var W = cv.width || 0, H = cv.height || 0;
  c.clearRect(0, 0, W, H);

  var floors = opts.floors || [];
  samples = samples || [];
  // No floors is no zones is nothing to draw. The caller shows something that
  // needs nobody's age instead — it does not get a grey line by default.
  if (!W || !H || floors.length < ZONES.length) return out;

  /* The vertical range covers the ladder and is widened by the walk, so every
     boundary is always in frame and a pulse above the formula maximum — which
     happens, routinely — is drawn rather than clipped to it.

     The top is the **floor of zone 5, not the formula maximum**. That started
     as the maximum and cost the graph a fifth of its height to reserve room
     above the last rule for a line that is never drawn: the top of zone 5 is
     open, there is no boundary up there, and the effect on the console was
     five zone rules crammed into the middle of the plot.

     The bottom leaves room for zone 0 whether or not the walk went there, so
     the grey field under the zone 1 rule is always visible as a band rather
     than appearing only once a pulse has dropped into it. `zeroBand` is the
     smallest it may be; a walk that really does drop to 75 bpm pulls the floor
     down further and the grey grows with it, which is the honest picture —
     half a chart of grey means half a walk below zone 1. */
  var zeroBand = opts.zeroBand == null ? 10 : opts.zeroBand;
  var lo = floors[1] - zeroBand, hi = floors[ZONES.length - 1];
  var b;
  for (i = 0; i < samples.length; i++) {
    b = samples[i][1];
    if (b > 0) { if (b - 4 < lo) lo = b - 4; if (b > hi) hi = b; }
  }
  hi += 4;
  if (hi - lo < 20) hi = lo + 20;

  /* The axis does not stretch to fit two points. A trace one minute old drawn
     across the full width says the walk is over; it fills in instead, and only
     starts compressing once it is longer than `minSpan`. */
  var last = samples.length ? samples[samples.length - 1][0] : 0;
  var span = Math.max(opts.span || 0, last, opts.minSpan == null ? 300 : opts.minSpan);

  /* Inset both ways by the head dot's radius. Without it the dot on the end
     of the line is drawn centred on x=W and the container clips half of it —
     which on the console reads as the trace running off the edge of its own
     box, and the first sample loses the same half at the other end. */
  var PAD = 5;
  function xAt(t) {
    return PAD + Math.max(0, Math.min(1, t / span)) * (W - 2 * PAD);
  }
  function yAt(v) { return H - PAD - (v - lo) / (hi - lo) * (H - 2 * PAD); }

  out.lo = lo; out.hi = hi; out.span = span; out.pad = PAD;

  /* Zone 0 — everything under the bottom of zone 1 — as a grey field rather
     than as a sixth hairline.

     It is the one zone with no rule of its own to draw, because it is not the
     gap between two boundaries: it is the floor, and it reaches down as far as
     a heart does. A field says that where a line cannot. It is also the only
     band a walk enters without having done anything — standing on the rail,
     easing off at the end — so being able to see at a glance that the trace
     has dropped out of training is worth the ink.

     Only zone 0 is filled, and the asymmetry is the point: five translucent
     fills over a strip this tall read as one vertical smear and were taken out
     for it, and `bands:true` still does them for anything drawn tall enough.
     One fill at the bottom, under the rules rather than among them, reads as a
     floor instead. */
  if (opts.zero !== false) {
    var yOne = yAt(Math.min(floors[1], hi));
    if (yOne < H) {
      c.globalAlpha = opts.zeroAlpha == null ? 0.26 : opts.zeroAlpha;
      c.fillStyle = ZONES[0].colour;
      c.fillRect(0, yOne, W, H - yOne);
      c.globalAlpha = 1;
      out.zeroPx = H - yOne;
    }
  }

  /* The ladder behind the line: a hairline where each zone starts, in the
     colour of the zone that starts there.

     Rules and not filled bands, and that was decided on the machine. Five
     translucent fills over a 56px strip do not read as five zones — they read
     as one vertical gradient, and a muddy one, and they compete with the line
     that is carrying the same information in a form you can actually see.
     `bands:true` fills as well, for whatever draws this tall enough for the
     fills to separate — the summary's plot in Phase 5 is the candidate. */
  if (opts.rules !== false || opts.bands) {
    for (z = 1; z < ZONES.length; z++) {
      if (floors[z] <= lo || floors[z] >= hi) continue;
      var yz = yAt(floors[z]);
      if (opts.bands) {
        var top = z + 1 < ZONES.length ? Math.min(floors[z + 1], hi) : hi;
        c.globalAlpha = opts.bandAlpha == null ? 0.17 : opts.bandAlpha;
        c.fillStyle = ZONES[z].colour;
        c.fillRect(0, yAt(top), W, yz - yAt(top));
        c.globalAlpha = 1;
      }
      if (opts.rules !== false) {
        c.globalAlpha = opts.ruleAlpha == null ? 0.45 : opts.ruleAlpha;
        c.fillStyle = ZONES[z].colour;
        c.fillRect(0, yz, W, 1);
        c.globalAlpha = 1;
      }
    }
  }

  c.lineCap = 'round';
  c.lineJoin = 'round';

  /* The deck's grade as a faint filled area along the bottom third, under
     the speed and the pulse — the summary's heart view (19 Dec 2026). From
     the samples' fourth figure. Scaled to at least 5% so a 1% walk reads as
     the gentle slope it was rather than a wall, and left out altogether on a
     flat walk, where it would be a line of nothing along the floor. */
  if (opts.grade) {
    var go = opts.grade === true ? {} : opts.grade;
    var gLo = 0, gHi = 0, gv;
    for (i = 0; i < samples.length; i++) {
      gv = samples[i][3] || 0;
      if (gv < gLo) gLo = gv;
      if (gv > gHi) gHi = gv;
    }
    if (gHi - gLo >= 0.5 && samples.length > 1) {
      out.grade.top = gHi;
      var gTop = Math.max(gHi, gLo + (go.min == null ? 5 : go.min));
      var band = (H - 2 * PAD) * (go.share == null ? 0.3 : go.share);
      var yG = function (v) { return H - PAD - (v - gLo) / (gTop - gLo) * band; };
      c.globalAlpha = go.alpha == null ? 0.22 : go.alpha;
      c.fillStyle = go.colour || '#c8d2ee';
      c.beginPath();
      c.moveTo(xAt(samples[0][0]), H - PAD);
      for (i = 0; i < samples.length; i++) c.lineTo(xAt(samples[i][0]), yG(samples[i][3] || 0));
      c.lineTo(xAt(samples[samples.length - 1][0]), H - PAD);
      c.closePath();
      c.fill();
      c.globalAlpha = 1;
      out.grade.drawn = samples.length;
    }
  }

  if (opts.pace) {
    var po = opts.pace === true ? {} : opts.pace;
    var pLo = 0, pHi = 0, seen = false, k0, k1;
    for (i = 0; i < samples.length; i++) {
      k0 = samples[i][2] || 0;
      if (k0 < 0.5) continue;
      if (!seen) { pLo = pHi = k0; seen = true; }
      if (k0 < pLo) pLo = k0;
      if (k0 > pHi) pHi = k0;
    }
    if (seen) {
      // A margin of a tenth of the range, and at least 1 km/h of range, so a
      // run held at one speed draws a level line in the middle rather than a
      // line glued to the top edge.
      var m = Math.max(0.5, (pHi - pLo) * 0.1);
      pLo -= m; pHi += m;
      if (pHi - pLo < 1) { pLo -= 0.5; pHi += 0.5; }
      if (pLo < 0) pLo = 0;
      out.pace.lo = pLo; out.pace.hi = pHi;
      var yP = function (v) { return H - PAD - (v - pLo) / (pHi - pLo) * (H - 2 * PAD); };
      c.globalAlpha = po.alpha == null ? 0.9 : po.alpha;
      c.strokeStyle = po.colour || '#39e0ff';
      c.lineWidth = po.width || 2;
      /* One path, broken only where the belt stopped, so a dash pattern
         (`dash`, the summary's: [5, 4]) runs on along the line instead of
         starting again at every ten-second sample. */
      if (po.dash && c.setLineDash) c.setLineDash(po.dash);
      c.beginPath();
      var open = false;
      for (i = 1; i < samples.length; i++) {
        k0 = samples[i - 1][2] || 0; k1 = samples[i][2] || 0;
        if (k0 < 0.5 || k1 < 0.5) { open = false; continue; }
        if (!open) c.moveTo(xAt(samples[i - 1][0]), yP(k0));
        c.lineTo(xAt(samples[i][0]), yP(k1));
        open = true;
        out.pace.drawn++;
      }
      c.stroke();
      if (po.dash && c.setLineDash) c.setLineDash([]);
      c.globalAlpha = 1;
    }
  }

  c.lineWidth = opts.width || 3;

  function piece(t0, b0, t1, b1, zone) {
    c.beginPath();
    c.moveTo(xAt(t0), yAt(b0));
    c.lineTo(xAt(t1), yAt(b1));
    c.strokeStyle = ZONES[zone].colour;
    c.stroke();
    out.drawn++;
    out.zones[zone]++;
  }

  for (i = 1; i < samples.length; i++) {
    var t0 = samples[i - 1][0], b0 = samples[i - 1][1];
    var t1 = samples[i][0], b1 = samples[i][1];
    if (b0 <= 0 || b1 <= 0) { out.gaps++; continue; }

    /* Every boundary strictly between the two readings. Strictly, because a
       boundary landing exactly on a sample is already the join between two
       segments — cutting there as well produces a piece of zero length. */
    var cuts = [];
    var bLo = Math.min(b0, b1), bHi = Math.max(b0, b1);
    for (z = 1; z < ZONES.length; z++) {
      if (floors[z] > bLo && floors[z] < bHi) cuts.push(floors[z]);
    }
    cuts.sort(b1 >= b0 ? function (p, q) { return p - q; }
                       : function (p, q) { return q - p; });

    var prev = 0, k, f, mid;
    for (k = 0; k <= cuts.length; k++) {
      f = k < cuts.length ? (cuts[k] - b0) / (b1 - b0) : 1;
      /* The zone of the midpoint, rather than of either end. An end sits on a
         boundary by construction and `>=` would give it to whichever side the
         rounding fell; the middle of a piece is unambiguously inside one
         zone. zoneOf never returns -1 here — both readings are above zero. */
      mid = b0 + (b1 - b0) * (prev + f) / 2;
      piece(t0 + (t1 - t0) * prev, b0 + (b1 - b0) * prev,
            t0 + (t1 - t0) * f,    b0 + (b1 - b0) * f,
            zoneOf(mid, floors));
      if (k < cuts.length) out.splits.push([t0 + (t1 - t0) * f, cuts[k]]);
      prev = f;
    }
  }

  /* Where the walker is now. Searched backwards for the last real reading, so
     a strap that dropped out ten seconds ago leaves the dot at the last beat
     that was actually measured rather than at zero. */
  for (i = samples.length - 1; i >= 0; i--) {
    if (samples[i][1] > 0) { out.head = samples[i]; break; }
  }
  if (out.head && opts.head !== false) {
    c.beginPath();
    c.arc(xAt(out.head[0]), yAt(out.head[1]), opts.headRadius || 4.5, 0, Math.PI * 2);
    c.fillStyle = zoneColour(out.head[1], floors) || ZONES[0].colour;
    c.fill();
  }
  return out;
}

/**
 * A CSS animation-duration that makes something beat at the shown rate.
 *
 * The point of the animation is that it agrees with the number beside it, so it
 * is driven by the number rather than being a fixed pulse that happens to look
 * heart-ish. Clamped either side: below about 30 bpm the strap is wrong rather
 * than the heart being slow, and above 220 the animation is a flicker.
 *
 * Returns '' when there is no reading, which stops the animation entirely
 * rather than leaving it beating at whatever the last value was — a heart that
 * carries on after the strap comes off is the one thing this must not do.
 */
function beatStyle(bpm) {
  if (!bpm || bpm < 30 || bpm > 220) return '';
  return (60 / bpm).toFixed(3) + 's';
}

/**
 * How many hills a plan actually contains.
 *
 * Not the number of segments with a positive gradient, which is what the
 * summary counted until 2026-08-07 and which produced "That's 24 hills" for a
 * 3 km route with three climbs in it. A route is a resampled GPS track cut into
 * 25 m steps and quantised to 1% rungs, so one hill arrives as a dozen
 * consecutive rising segments. Counting them is counting the sampling grid, and
 * a number that big and that wrong is worse than no number: it reads as an
 * achievement and it is an artefact.
 *
 * A hill is a *run* of climbing — the transitions from not-going-up to
 * going-up. The 0.5% floor keeps the profile's own rounding between two grid
 * steps from registering as terrain, which is the same reasoning the coach uses
 * before it will speak about a gradient change.
 */
function hillCount(steps) {
  var hills = 0, climbing = false;
  steps = steps || [];
  for (var i = 0; i < steps.length; i++) {
    var up = steps[i].incline > 0.5;
    if (up && !climbing) hills++;
    climbing = up;
  }
  return hills;
}

/* The path ahead, sent once per walk by window.plan(), not per frame. */
var planSteps = [];
/* Whether those steps are metres of ground or seconds of plan. Remembered
   here rather than passed by each UI, so all five get an elevation profile for
   a route without five separate edits — and so a UI that forgets to ask still
   gets the right drawing. */
var planByDistance = false;
function setPlan(p) {
  planSteps = (p && p.steps) || [];
  planByDistance = !!(p && p.byDistance);
  return planSteps;
}

/* ===========================================================================
   3. THE SETUP FLOW — who / what / how / which
   ---------------------------------------------------------------------------
   Screens 01-04. Entirely client side: nothing reaches Kotlin and the belt
   cannot move until the last step commits, because on this machine choosing a
   workout *is* starting it.
   =========================================================================== */

/**
 * Who the setup flow offers, read from Settings on every call.
 *
 * This was once a literal of four names — one household, in a file that ships
 * to anybody.
 *
 * It matters more than it looks now that coaching and recording are per person:
 * a name offered here that Settings does not have is a walker who silently gets
 * neither. The picker and the store have to be one list.
 */
function profiles() {
  var names = people().map(function (p) { return p.name; });

  /* Guest sits alongside the household rather than instead of it: somebody
     else's turn on the belt is common, and it should not mean picking a name
     that is not yours. It is never coached and never published, because a
     guest has not agreed to anything — Settings.coachedFor / publishFor return
     false for any name that is not in the people list, so "Guest" needs no
     special case in Kotlin.

     With nobody set up at all, Guest is the only option and the treadmill
     still works, which beats refusing to start until a form is filled in. */
  if (!names.length) return ['Guest'];
  if (allowGuest()) names.push('Guest');
  return names;
}

/**
 * Walk lengths. 5 is a bench test — every segment in about thirty seconds.
 *
 * **0 means open**: no end, and the route becomes a circuit that comes round
 * again rather than running out. Kotlin resolves it at OPEN_LOOP_MIN and
 * reports which lap you are on; nothing but STOP finishes the walk.
 */
var DURATIONS = [5, 15, 20, 30, 45, 0];
function durationLabel(m) { return m > 0 ? String(m) : 'OPEN'; }

/* The four templates, mirroring Plan.kt. `points` are the real segment
   inclines from that file, so a sparkline on the picker is the walk you are
   about to get rather than a decorative squiggle. */
var SHAPES = [
  { id: 'steady',  name: 'Steady',        blurb: 'One long hill, honestly earned',
    points: [0, 2, 3.5, 5, 3, 1.5, 0] },
  { id: 'rolling', name: 'Rolling hills', blurb: 'Uneven ground, no two the same',
    points: [0, 4, -1, 6.5, 1, 9.5, 2, 5.5, -1.5, 3, 0] },
  { id: 'pyramid', name: 'Pyramid',       blurb: 'Up in steps, down in steps',
    points: [0, 2.5, 5, 7.5, 10, 11.5, 7, 4, 1.5, 0] },
  { id: 'climb',   name: 'The long climb', blurb: 'One ascent, with a sting near the top',
    points: [0, 3, 5.5, 4.5, 7.5, 11, 6, 2.5, 0] }
];

/* ===========================================================================
   3b. THE INTERFACE, AND ITS TWO THEMES
   ---------------------------------------------------------------------------
   One document, hud.html, in two palettes: Dark and Light (owner, 11 Dec
   2026 — the four other interfaces were removed then). Kotlin loads the same
   file for both; the page reads which one from Stride.currentUi() and sets
   `html.light`. Listed here because the settings screen draws the picker.

   The sketches are 160×100 inline SVG, each in its own palette. Inline
   because the console may boot offline and there is nowhere to fetch an image
   from. Light's is Dark's with the colours swapped for Light's.
   =========================================================================== */

var UI_META = [
  /* The arcs below are drawn on the *same* stadium as the rail under them —
     top straight plus the right bend, which is exactly half the perimeter. An
     approximate arc reads as a mistake at this size, because the eye has the
     rail sitting right there to compare it against. */
  { id: 'dark', name: 'Dark', blurb: 'Navy and cyan: the oval track, big flanking numbers.',
    sketch:
      '<rect width="160" height="100" fill="#0a1533"/>' +
      /* Header: pause in one corner, cool down in the other, the four numbers
         between them. */
      '<rect x="4" y="8" width="20" height="9" rx="4.5" fill="none" stroke="#5dff9b" stroke-width="1.2" opacity=".75"/>' +
      '<rect x="136" y="8" width="20" height="9" rx="4.5" fill="none" stroke="#ff5c7a" stroke-width="1.2" opacity=".75"/>' +
      '<g fill="#eaf0ff" opacity=".65"><rect x="35" y="10" width="14" height="6" rx="1"/>' +
      '<rect x="60" y="10" width="14" height="6" rx="1"/><rect x="86" y="10" width="14" height="6" rx="1"/>' +
      '<rect x="111" y="10" width="14" height="6" rx="1"/></g>' +
      '<rect x="48" y="28" width="64" height="36" rx="18" fill="none" stroke="#16255a" stroke-width="1.5"/>' +
      '<path d="M66 28 H94 A18 18 0 0 1 94 64" fill="none" stroke="#39e0ff" stroke-width="2.5" stroke-linecap="round"/>' +
      '<circle cx="94" cy="64" r="2.5" fill="#eaf0ff"/>' +
      '<rect x="8" y="40" width="22" height="11" rx="2" fill="#eaf0ff" opacity=".85"/>' +
      '<rect x="130" y="40" width="22" height="11" rx="2" fill="#eaf0ff" opacity=".85"/>' +
      /* Incline pair · fan · speed pair, each under the number it moves. */
      '<g fill="#16255a"><rect x="4" y="85" width="20" height="9" rx="4.5"/><rect x="26" y="85" width="20" height="9" rx="4.5"/>' +
      '<rect x="70" y="85" width="20" height="9" rx="4.5"/>' +
      '<rect x="113" y="85" width="20" height="9" rx="4.5"/><rect x="135" y="85" width="20" height="9" rx="4.5"/></g>' },

  { id: 'light', name: 'Light', blurb: 'The same screen on white and light grey, for a bright room.',
    sketch:
      '<rect width="160" height="100" fill="#eef1f6"/>' +
      /* Header: pause in one corner, cool down in the other, the four numbers
         between them. */
      '<rect x="4" y="8" width="20" height="9" rx="4.5" fill="none" stroke="#119a52" stroke-width="1.2" opacity=".75"/>' +
      '<rect x="136" y="8" width="20" height="9" rx="4.5" fill="none" stroke="#d6304f" stroke-width="1.2" opacity=".75"/>' +
      '<g fill="#0e1a36" opacity=".65"><rect x="35" y="10" width="14" height="6" rx="1"/>' +
      '<rect x="60" y="10" width="14" height="6" rx="1"/><rect x="86" y="10" width="14" height="6" rx="1"/>' +
      '<rect x="111" y="10" width="14" height="6" rx="1"/></g>' +
      '<rect x="48" y="28" width="64" height="36" rx="18" fill="none" stroke="#c7d0e2" stroke-width="1.5"/>' +
      '<path d="M66 28 H94 A18 18 0 0 1 94 64" fill="none" stroke="#0791bd" stroke-width="2.5" stroke-linecap="round"/>' +
      '<circle cx="94" cy="64" r="2.5" fill="#0e1a36"/>' +
      '<rect x="8" y="40" width="22" height="11" rx="2" fill="#0e1a36" opacity=".85"/>' +
      '<rect x="130" y="40" width="22" height="11" rx="2" fill="#0e1a36" opacity=".85"/>' +
      /* Incline pair · fan · speed pair, each under the number it moves. */
      '<g fill="#c7d0e2"><rect x="4" y="85" width="20" height="9" rx="4.5"/><rect x="26" y="85" width="20" height="9" rx="4.5"/>' +
      '<rect x="70" y="85" width="20" height="9" rx="4.5"/>' +
      '<rect x="113" y="85" width="20" height="9" rx="4.5"/><rect x="135" y="85" width="20" height="9" rx="4.5"/></g>' }
];

/** Ask the bridge what is actually in this build; fall back to all of them. */
function uiList() {
  try {
    return JSON.parse(global.Stride.availableUis());
  } catch (e) {
    return UI_META.map(function (u) { return u.id; });
  }
}

function currentUi() {
  try { return global.Stride.currentUi(); } catch (e) { return 'dark'; }
}

/**
 * Everyone set up on this console, newest state every call.
 *
 * The welcome screen used to hold this as a literal — four names of one
 * household, in a file that ships to anybody. Worse than untidy: the coach is
 * now gated per person, so a name that exists on the picker but not in Settings
 * is a walker who silently gets no coaching and no history. The picker and the
 * store have to be the same list, and this is the only copy of it.
 *
 * Empty is a real answer, not a failure — a console nobody has set up yet.
 */
function people() {
  try {
    return JSON.parse(global.Stride.settingsJson()).people || [];
  } catch (e) {
    return [];
  }
}

function defaultWalker() {
  try {
    return JSON.parse(global.Stride.settingsJson()).default_walker || '';
  } catch (e) {
    return '';
  }
}

function allowGuest() {
  try {
    return JSON.parse(global.Stride.settingsJson()).allow_guest !== false;
  } catch (e) {
    return true;
  }
}

/* ===========================================================================
   4. TOUCH
   ---------------------------------------------------------------------------
   Fire on touchstart, not click: `click` waits for touch-end plus gesture
   disambiguation, which reads as an ignored press when you are mid-stride.
   Every tappable thing also wants `touch-action: manipulation` in CSS or the
   WebView spends ~300 ms deciding whether it was a double-tap.
   =========================================================================== */

/* Nothing counts as a press in the moment just after waking the screen — the
   tap that woke it was aimed at a dark panel, not at whatever is under it. */
var quietUntil = 0;
function suppress(ms) { quietUntil = Date.now() + (ms || 500); }
function justWoke() { return Date.now() < quietUntil; }

function tap(el, fn) {
  if (!el) return el;
  var handled = false;
  el.addEventListener('touchstart', function (e) {
    handled = true;
    el.classList.add('down');
    if (!justWoke()) fn(e);
    e.preventDefault();
  }, { passive: false });
  var up = function () { el.classList.remove('down'); };
  el.addEventListener('touchend', up);
  el.addEventListener('touchcancel', up);
  el.addEventListener('click', function (e) { if (!handled && !justWoke()) fn(e); });
  return el;
}

/* Fine on a tap, coarse on a hold, the way the physical buttons behave.
   A flat coarse repeat was 3.6 km/h per second and the target "just took off";
   a uniformly slow one made a deliberate run to 18 km/h tedious. So it
   accelerates — gentle for the first second, quicker the longer you hold. */
var HOLD_MS = 550, REPEAT_START_MS = 420, REPEAT_MIN_MS = 110, REPEAT_DECAY = 0.82;

function stepper(el, fn, fine, coarse) {
  if (!el) return el;
  var holdTimer = null, repeatTimer = null, handled = false;
  function begin() {
    if (justWoke()) return;
    fn(fine);
    var gap = REPEAT_START_MS;
    function again() {
      fn(coarse);
      gap = Math.max(REPEAT_MIN_MS, gap * REPEAT_DECAY);
      repeatTimer = setTimeout(again, gap);
    }
    holdTimer = setTimeout(again, HOLD_MS);
  }
  function end() {
    clearTimeout(holdTimer); clearTimeout(repeatTimer);
    holdTimer = repeatTimer = null;
    el.classList.remove('down');
  }
  el.addEventListener('touchstart', function (e) {
    handled = true; el.classList.add('down'); begin(); e.preventDefault();
  }, { passive: false });
  el.addEventListener('touchend', end);
  el.addEventListener('touchcancel', end);
  el.addEventListener('mousedown',  function () { if (!handled) begin(); });
  el.addEventListener('mouseup',    function () { if (!handled) end(); });
  el.addEventListener('mouseleave', function () { if (!handled) end(); });
  return el;
}

/**
 * Hold-to-continue, for the safety-key screen. A single tap must not clear an
 * alarm that means the belt cut out under someone.
 *
 * @param onProgress optional, called with 0..1 so the UI can fill something.
 */
function hold(el, ms, fn, onProgress) {
  if (!el) return el;
  var startedAt = 0, timer = null, raf = null;
  function tick() {
    var p = Math.min(1, (Date.now() - startedAt) / ms);
    if (onProgress) onProgress(p);
    if (p < 1) raf = setTimeout(tick, 50);
  }
  function begin(e) {
    if (justWoke()) return;
    startedAt = Date.now();
    el.classList.add('down');
    timer = setTimeout(function () { stop(); fn(); }, ms);
    tick();
    if (e && e.preventDefault) e.preventDefault();
  }
  function stop() {
    clearTimeout(timer); clearTimeout(raf);
    timer = raf = null;
    el.classList.remove('down');
    if (onProgress) onProgress(0);
  }
  el.addEventListener('touchstart', begin, { passive: false });
  el.addEventListener('touchend', stop);
  el.addEventListener('touchcancel', stop);
  el.addEventListener('mousedown', begin);
  el.addEventListener('mouseup', stop);
  el.addEventListener('mouseleave', stop);
  return el;
}

/* ===========================================================================
   5. FORMATTING
   =========================================================================== */

function mmss(s) {
  s = Math.max(0, Math.round(s || 0));
  var h = Math.floor(s / 3600), m = Math.floor(s % 3600 / 60), sec = s % 60;
  var mm = h ? (m < 10 ? '0' + m : '' + m) : '' + m;
  return (h ? h + ':' : '') + mm + ':' + (sec < 10 ? '0' + sec : sec);
}

/* A planned distance, for labels only: the value itself stays in metres at
   full precision everywhere else, so rounding here can never move the belt.
   Imperial keeps a track rep in metres, because "400 m" is what the rep is
   and 0.25 mi is only its translation; anything that is not a whole hundred
   metres up to 1600 reads in miles. */
function formatDistance(m, units) {
  m = +m || 0;
  if (units === 'mi') {
    if (m <= 1600 && Math.abs(m / 100 - Math.round(m / 100)) < 1e-6) {
      return Math.round(m) + ' m (' + (Math.round(m / 1609.344 * 100) / 100) + ' mi)';
    }
    return (m / 1609.344).toFixed(1) + ' mi';
  }
  return m < 1000 ? Math.round(m) + ' m' : (m / 1000).toFixed(1) + ' km';
}

/* 3201 -> "3,201". By hand rather than toLocaleString so it cannot depend on
   whatever ICU data this 2020-vintage WebView happens to ship with. */
function nf(n) {
  return String(Math.round(n || 0)).replace(/\B(?=(\d{3})+(?!\d))/g, ',');
}

/** Metres to km. Two decimals by default: at walking pace one decimal sits
 *  still for two minutes at a time, which reads as a frozen display. */
function km(m, dp) { return ((m || 0) / 1000).toFixed(dp == null ? 2 : dp); }

/* ---- units ---------------------------------------------------------------
   One console-wide setting, `units`, and every number a walker reads has to
   honour it. A walk that reports 2.25 must not be reporting kilometres to
   somebody who asked for miles.

   The current setting is held here rather than threaded through every call,
   because these are formatters called from render at 5 Hz and the alternative
   is passing a flag to all forty of them. `adapt` sets it from the state it is
   already unpacking, so it is right before anything is drawn. */
var IMPERIAL = false;

/** Metres → km or miles. Two decimals: at walking pace one decimal sits still
 *  for two minutes at a time, which reads as a frozen display. */
function dist(m, dp) {
  var v = IMPERIAL ? (m || 0) / 1609.344 : (m || 0) / 1000;
  return v.toFixed(dp == null ? 2 : dp);
}
/** km/h → km/h or mph. */
/**
 * Raise the full-screen alarm, for the two things that earn one.
 *
 * One function rather than a one-liner per overlay, because the conditional
 * between the two alarms is the code most worth only having once.
 *
 * The two are opposites and must never read alike. The safety key being out
 * means the belt has **already stopped**; a runaway means it **will not**. So a
 * runaway outranks the key when somehow both are true, because it is the one
 * that is still dangerous, and the hold-to-clear button is taken away — there
 * is nothing on this console to acknowledge. What stops it is the red button or
 * the key, and that is what the words say.
 *
 * Each interface keeps its own wording for the key: the original text is stashed
 * on first use and put back, so nothing here has to know what any theme says.
 *
 * @return true while an alarm is up, for anything that wants to stand down.
 */
function alarm(s) {
  var host = document.getElementById('safety');
  if (!host) return false;

  var keyOut  = s.safetyKey === 'out';
  var running = !!(s.runaway && s.runaway.active);
  host.classList.toggle('on', keyOut || running);

  var k   = host.querySelector('.k');
  var h   = host.querySelector('.h');
  var sub = host.querySelector('.s');
  var btn = document.getElementById('btnKeyBack');

  // Whatever this theme says about the safety key, remembered once so it can
  // be put back after a runaway has borrowed the panel.
  if (!host.sxSaved) {
    host.sxSaved = { k:   k   ? k.textContent   : '',
                     h:   h   ? h.textContent   : '',
                     sub: sub ? sub.textContent : '' };
  }

  if (running && !keyOut) {
    if (k)   k.textContent   = 'BELT STILL MOVING';
    if (h)   h.textContent   = 'Step off \u2014 ' + s.runaway.label;
    if (sub) sub.textContent = 'The console has told the treadmill to stop and it ' +
                               'has not. Press the red stop button, or pull the ' +
                               'safety key.';
    if (btn) btn.style.display = 'none';
  } else {
    if (k)   k.textContent   = host.sxSaved.k;
    if (h)   h.textContent   = host.sxSaved.h;
    if (sub) sub.textContent = host.sxSaved.sub;
    if (btn) btn.style.display = '';
  }
  return keyOut || running;
}

function spd(kph, dp) {
  var v = IMPERIAL ? (kph || 0) * 0.621371 : (kph || 0);
  return v.toFixed(dp == null ? 1 : dp);
}
/** Metres of ascent → metres or feet. Whole units either way; nobody climbs a
 *  fraction of a foot. */
function elev(m, dp) {
  var v = IMPERIAL ? (m || 0) * 3.280840 : (m || 0);
  return v.toFixed(dp == null ? 0 : dp);
}
/**
 * A distance still to go, in whichever unit reads as a number rather than a
 * count: kilometres past a kilometre and metres below it, miles past a tenth
 * of a mile and feet below that. Nobody says "0.03 mi to go".
 */
function distanceLeft(metres) {
  if (IMPERIAL) {
    return metres >= 160.934
      ? (metres / 1609.344).toFixed(2) + ' mi'
      : Math.round(metres * 3.280840) + ' ft';
  }
  return metres >= 1000 ? (metres / 1000).toFixed(2) + ' km'
                        : Math.round(metres) + ' m';
}

function distUnit(caps) { var u = IMPERIAL ? 'mi' : 'km'; return caps ? u.toUpperCase() : u; }
function spdUnit(caps)  { var u = IMPERIAL ? 'mph' : 'km/h'; return caps ? u.toUpperCase() : u; }
function elevUnit(caps) { var u = IMPERIAL ? 'ft' : 'm'; return caps ? u.toUpperCase() : u; }

/** One lap of the oval: a metric lap, or a quarter mile, m. */
var LAP_KM_M = 400;
var LAP_MI_M = 1609.344 / 4;            // 402.336

/**
 * How long a lap is, in metres, under the current unit setting.
 *
 * A lap is a unit, so it changes with the setting the way every other one
 * does. It used to be 400 m in both systems while the imperial label said
 * "LAPS OF 0.25 MI" — and 400 m is 0.2485 mi, so the counter turned over
 * 2.34 m early every lap and the error stacked. By lap twelve the ring said
 * twelve while the distance beside it read 2.98 MI, which is the fault this
 * exists to fix: two numbers describing the same walk, disagreeing.
 *
 * Read at *call* time, never captured. `track()` is constructed when the page
 * loads and the unit setting does not arrive until the first frame, so a lap
 * length frozen at construction would be the metric one for the whole walk on
 * a console set to miles.
 *
 * Everything that counts laps, draws the ring, or places the walker on it goes
 * through here or through the `track()` methods that call it, so the ring and
 * the counter cannot come apart — which is the thing worth protecting, and the
 * reason the old 400 was left alone for as long as it was.
 */
function lapMetres() { return IMPERIAL ? LAP_MI_M : LAP_KM_M; }

/**
 * Rewrite the static unit labels in the document.
 *
 * The labels are markup, not values — `<span class="u"> KM</span>` sitting
 * beside the number it belongs to — so there is nothing for a formatter to
 * return. Each one carries both spellings instead, and this picks one:
 *
 *     <span class="u" data-unit-km=" KM" data-unit-mi=" MI"> KM</span>
 *
 * Both are written out rather than derived, because capitalisation and
 * leading spaces are the page's typography, not this file's.
 */
function applyUnitLabels() {
  var els = document.querySelectorAll('[data-unit-km]');
  for (var i = 0; i < els.length; i++) {
    els[i].textContent = els[i].getAttribute(IMPERIAL ? 'data-unit-mi' : 'data-unit-km');
  }
}

var labelledFor = null;
function setUnits(units) {
  IMPERIAL = units === 'mi';
  // Only when it changes: this runs from adapt, five times a second.
  if (labelledFor !== IMPERIAL) { labelledFor = IMPERIAL; applyUnitLabels(); }
}

var FAN_NAMES = ['OFF', 'LOW', 'MEDIUM', 'HIGH', 'AUTO'];
function fanName(n) { return FAN_NAMES[n] || 'OFF'; }
/** The control row's own label: "OFF" or "2 OF 4". */
function fanLabel(n) { return n ? n + ' OF 4' : 'OFF'; }

/* ===========================================================================
   6. THE BRIDGE
   ---------------------------------------------------------------------------
   `Stride` is the @JavascriptInterface object MainActivity injects. Stubbing
   it here means every UI opens standalone in a desktop browser without each
   one carrying its own copy of the stub.
   =========================================================================== */

var BRIDGE = ['choose', 'chooseApp', 'appContinue', 'chooseTarget', 'chooseGuided', 'chooseRoute', 'chooseHiit', 'skipWarmup', 'skipCooldown', 'pause',
              'setSpeed',
              'resume', 'end', 'home', 'speed', 'incline', 'fan', 'setFan',
              'setWalker', 'ackDmk', 'hushCoach', 'dim', 'setUi', 'wakeBoard',
              /* Phase 3. Stubbed like the rest so the zone ribbon can be
                 pressed in a desktop browser without the page throwing —
                 nothing moves, because there is no belt on a desk. */
              'setZoneTarget', 'zoneResume'];

/** @return true if this page is running without the console behind it. */
function stub() {
  if (global.Stride && global.Stride.pause) return false;
  var s = {};
  BRIDGE.forEach(function (name) {
    s[name] = function () {
      var args = Array.prototype.slice.call(arguments);
      console.log('Stride.' + name, args);
    };
  });
  /* The two that return something. On a desktop every UI is "available", which
     is what you want when you are comparing them side by side in a browser. */
  /* The machine is awake on a desktop, unless you are here to look at the
     wake step — `?asleep=1` opens on a console whose board has gone to sleep,
     and the pretend board comes back a second and a half after WAKE, the way
     a real one does. `?asleep=dead` never comes back, which is the branch
     that is otherwise only reachable by unplugging a treadmill. */
  var pretendWake = /(^|[?&])asleep=/.test(global.location.search) ? 'asleep' : 'awake';
  var pretendDead = /(^|[?&])asleep=dead/.test(global.location.search);
  s.wakeState = function () { return pretendWake; };
  s.wakeBoard = function () {
    pretendWake = 'waking';
    if (pretendDead) return;
    global.setTimeout(function () { pretendWake = 'awake'; }, 1500);
  };

  /* The route view, so the map can be designed in a browser. `?route=map`
     picks it; the pages read this the same way they read the real thing. */
  var pretendRouteView = /(^|[?&])route=map/.test(global.location.search) ? 'map' : 'path';
  s.settingsJson = function () {
    return JSON.stringify({
      units: 'km', route_view: pretendRouteView,
      /* A desktop browser has no tile interceptor behind it — that lives in
         Tiles.kt — so on a desk the tiles come from OpenStreetMap directly.
         The console never takes this branch: it has a bridge, and its own URL
         from Settings. */
      map_tile_url: 'https://tile.openstreetmap.org/{z}/{x}/{y}.png',
      map_attribution: '© OpenStreetMap contributors'
    });
  };

  /* A pretend heart-rate trace, so the live graph and — from Phase 5 — the
     summary's line can be drawn and reviewed in a browser. The console never
     takes this branch: it has a bridge, and a walk of its own.

     Shaped like a walk rather than like a sine wave. It climbs out of the
     warm-up, works over a couple of hills, and loses the strap for a minute
     in the middle, because a trace with no gap in it never gets its gap
     drawn and the broken line is the part most easily got wrong. */
  s.hrTrace = function () {
    var out = [], t, bpm;
    for (t = 0; t <= 1800; t += 5) {
      bpm = Math.round(104 + 30 * Math.sin(t / 250) + 12 * Math.sin(t / 43) + t / 110);
      out.push([t, (t > 700 && t < 760) ? 0 : bpm,
                Math.round((5.4 + 1.1 * Math.sin(t / 300)) * 10) / 10]);
    }
    return JSON.stringify({ bucket: 5, samples: out });
  };

  /* HIIT workouts, held in memory for a desktop browser: one preset, so the
     list, the editor and the hold-to-restore can all be tried. The console
     keeps the real ones in hiit.json — see Hiit.kt. */
  var hiitPreset = function () {
    return { id: 'preset-beginner', name: 'Beginner', preset: 'beginner', items: [
      { type: 'phase', name: 'Warm-up', sec: 300, kph: 5.23, grade: 0 },
      { type: 'group', name: 'Intervals', rounds: 6, phases: [
        { type: 'phase', name: 'Jog', sec: 30, kph: 8.047, grade: 0 },
        { type: 'phase', name: 'Walk', sec: 90, kph: 4.426, grade: 0 }] }] };
  };
  var pretendHiit = [hiitPreset()];
  s.hiitList = function () { return JSON.stringify(pretendHiit); };
  s.hiitSave = function (json) {
    var w = JSON.parse(json), i;
    if (!w.id) w.id = 'w' + Date.now();
    for (i = 0; i < pretendHiit.length; i++) if (pretendHiit[i].id === w.id) break;
    pretendHiit[i] = w;
    return JSON.stringify({ ok: true, id: w.id, workouts: pretendHiit });
  };
  s.hiitDelete = function (id) {
    pretendHiit = pretendHiit.filter(function (w) { return w.preset || w.id !== id; });
    return JSON.stringify(pretendHiit);
  };
  s.hiitRestore = function (id) {
    pretendHiit = pretendHiit.map(function (w) { return w.id === id ? hiitPreset() : w; });
    return JSON.stringify(pretendHiit);
  };
  /* Training Plans on a desk. The catalogue and the plans are the real files,
     read from ../plans/ beside this page, so a desktop browser shows exactly
     what ships (served over http, or Chrome with --allow-file-access-from-files:
     browsers refuse file:// requests from a file:// page by default). Each
     walker's enrolment is held in memory. `?plan=on` opens with the walker
     already a week into 5k-beginner, so the screens behind enrolment can be
     designed without enrolling first. The console does all of this in Kotlin
     (TrainingPlan.kt); the seed below is a copy for the desk only. */
  var stubWalker = '';
  s.setWalker = function (name) { stubWalker = name || ''; console.log('Stride.setWalker', [name]); };
  var readAsset = function (path) {
    try {
      var x = new XMLHttpRequest();
      x.open('GET', path, false);
      x.send(null);
      if (x.status === 200 || (x.status === 0 && x.responseText)) return x.responseText;
    } catch (e) { /* unreadable on this browser: the screens say there are no plans */ }
    return null;
  };
  var DAY = 86400000;
  var dayOf = function (iso) {
    var m = /^(\d{4})-(\d{2})-(\d{2})$/.exec(iso || '');
    return m ? Math.round(Date.UTC(+m[1], +m[2] - 1, +m[3]) / DAY) : null;
  };
  var isoOf = function (d) { return new Date(d * DAY).toISOString().slice(0, 10); };
  var mondayOf = function (d) { return d - ((d + 3) % 7 + 7) % 7; };
  var stubToday = function () {
    var n = new Date();
    return Math.round(Date.UTC(n.getFullYear(), n.getMonth(), n.getDate()) / DAY);
  };
  var stubIndex = function () {
    try { return JSON.parse(readAsset('../plans/index.json') || '[]'); } catch (e) { return []; }
  };
  var stubPlans = {};
  if (/(^|[?&])plan=on/.test(global.location.search)) {
    // &planid=<id> puts Alex on another plan, to see its days on a desk.
    var stubPlanId = /[?&]planid=([a-z0-9-]+)/.exec(global.location.search);
    stubPlans.Alex = {
      enrollment: { planId: stubPlanId ? stubPlanId[1] : '5k-beginner', planVersion: 1, startDate: isoOf(mondayOf(stubToday()) - 7),
                    raceDate: null, status: 'active' },
      pace: { easy: 7.8, fast: 9.5, tempo: 9.0, interval: 10.3, recovery: 7.0, walk: 5.0 }
    };
  }
  var stubGuest = function () { return !stubWalker || stubWalker === 'Guest'; };
  s.planIndex = function () { return JSON.stringify(stubIndex()); };
  s.planGet = function (id) {
    return /^[a-z0-9-]+$/.test(id) ? (readAsset('../plans/' + id + '.json') || 'null') : 'null';
  };
  s.planState = function () {
    var today = stubToday();
    var out = { guest: stubGuest(), clock: true, today: isoOf(today) };
    if (out.guest) return JSON.stringify(out);
    var mine = stubPlans[stubWalker] || {};
    var e = mine.enrollment || null;
    var entry = e ? stubIndex().filter(function (x) { return x.id === e.planId; })[0] || null : null;
    var day = null;
    if (e && entry) {
      var idx = today - dayOf(e.startDate);
      if (idx >= 0 && idx < entry.weeks * 7) day = { week: Math.floor(idx / 7) + 1, weekday: idx % 7 };
    }
    out.enrollment = e; out.pace = mine.pace || null; out.past = 0; out.plan = entry; out.day = day;
    return JSON.stringify(out);
  };
  s.planSeed = function (m, sec) {
    var v5 = 5000 / (sec * Math.pow(5000 / m, 1.06)) * 3.6;
    var r = function (f) { return Math.round(v5 * f * 10) / 10; };
    if (!(sec > 0)) return JSON.stringify({ ok: false, error: 'give the race time' });
    return JSON.stringify({ ok: true, pace: { easy: r(0.78), fast: r(0.95), tempo: r(0.93),
                                              interval: r(1.03), recovery: r(0.70), walk: 5.0 } });
  };
  s.planEnroll = function (json) {
    if (stubGuest()) return JSON.stringify({ ok: false, error: 'guests do not keep a plan' });
    var o = JSON.parse(json);
    var entry = stubIndex().filter(function (x) { return x.id === o.planId; })[0];
    if (!entry) return JSON.stringify({ ok: false, error: 'no such plan' });
    var start = o.raceDate ? mondayOf(dayOf(o.raceDate)) - (entry.weeks - 1) * 7 : dayOf(o.startDate);
    stubPlans[stubWalker] = {
      enrollment: { planId: entry.id, planVersion: entry.version, startDate: isoOf(start),
                    raceDate: o.raceDate || null, status: 'active' },
      pace: o.pace
    };
    var st = JSON.parse(s.planState()); st.ok = true;
    return JSON.stringify(st);
  };
  s.planSavePace = function (json) {
    if (stubPlans[stubWalker]) stubPlans[stubWalker].pace = JSON.parse(json);
    var st = JSON.parse(s.planState()); st.ok = true;
    return JSON.stringify(st);
  };
  s.planStop = function () { delete stubPlans[stubWalker]; return s.planState(); };
  var stubPlanFile = function () {
    var mine = stubPlans[stubWalker];
    if (stubGuest() || !mine || !mine.enrollment) return null;
    try { return JSON.parse(s.planGet(mine.enrollment.planId)); } catch (e) { return null; }
  };
  /* The calendar, with TrainingPlan.dayStatus's rules copied for the desk:
     rest is done once here, a run gone by with nothing logged is skipped,
     done beats partial, a run beats a move. Sessions are held in memory. */
  var stubSessions = {};
  var mySessions = function () { return stubSessions[stubWalker] || (stubSessions[stubWalker] = []); };
  if (/(^|[?&])plan=on/.test(global.location.search)) {
    // Monday of last week (week 1, day 1) run, and Tuesday partly.
    stubSessions.Alex = [
      { week: 1, weekday: 1, status: 'done', source: 'treadmill', date: isoOf(mondayOf(stubToday()) - 6),
        m: 2420, sec: 1105, share: 1.0, avgHr: 148, effort: null, notes: null, edited: false, swapped: false },
      { week: 1, weekday: 3, status: 'partial', source: 'outdoor_manual', date: isoOf(mondayOf(stubToday()) - 4),
        m: 1600, sec: 760, share: 0.66, avgHr: null, effort: 6, notes: 'cut short by rain', edited: false, swapped: false }];
  }
  var stubStatus = function (d, date, today, ss) {
    if (d.type === 'rest') return { status: date <= today ? 'rest' : 'planned', share: null, movedTo: null };
    var runs = ss.filter(function (x) { return x.status !== 'moved'; });
    var done = runs.filter(function (x) { return x.status === 'done'; })[0];
    var best = done || runs[0];
    if (best) return { status: best.status, share: best.share, movedTo: null };
    var mv = ss.filter(function (x) { return x.status === 'moved'; }).pop();
    if (mv) return { status: 'moved', share: null, movedTo: mv.date };
    return { status: date < today ? 'skipped' : date === today ? 'today' : 'planned', share: null, movedTo: null };
  };
  s.planCalendar = function (w) {
    var f = stubPlanFile(), wk = f && f.weeks[w - 1];
    if (!wk) return JSON.stringify({ ok: false, error: 'no such week' });
    var start = dayOf(stubPlans[stubWalker].enrollment.startDate), today = stubToday();
    var all = mySessions(), asked = 0, done = 0;
    var days = wk.days.map(function (d, i) {
      var date = start + (w - 1) * 7 + i;
      var ss = all.filter(function (x) { return x.week === w && x.weekday === i; });
      var st = stubStatus(d, date, today, ss);
      if (d.type !== 'rest') { asked++; if (st.status === 'done') done++; }
      var movedIn = all.filter(function (x) { return x.status === 'moved' && x.date === isoOf(date); })
        .map(function (x) { return { week: x.week, weekday: x.weekday, type: f.weeks[x.week - 1].days[x.weekday].type }; });
      return { date: isoOf(date), entry: d, status: st.status, share: st.share, movedTo: st.movedTo,
               movedIn: movedIn, sessions: ss.filter(function (x) { return x.status !== 'moved'; }) };
    });
    return JSON.stringify({ ok: true, week: w, weeks: f.weeks.length, today: isoOf(today),
                            share: asked ? done / asked : null, days: days });
  };
  /* PlanProgress, canned for the desk from the calendar above plus made-up
     runs: two easy runs a week (one outdoors, hidden unless asked), a walk,
     and with ?finished=on the race run whole and the plan over.
     ?proposal=on has a test waiting for an answer. */
  var stubFinished = /(^|[?&])finished=on/.test(global.location.search);
  var stubAnswered = false;
  var stubBench = function () {
    var f = stubPlanFile();
    if (!f || !stubFinished) return [];
    var start = dayOf(stubPlans[stubWalker].enrollment.startDate), n = f.weeks.length;
    return [{ id: 'race1', date: isoOf(start + (n - 1) * 7 + 6), week: n, type: 'race', plannedM: 5000, m: 5000,
              sec: 1712, outdoor: true, avgHr: 171 }];
  };
  var stubSeries = function (withOutdoor) {
    var f = stubPlanFile();
    if (!f) return [];
    var start = dayOf(stubPlans[stubWalker].enrollment.startDate), today = stubFinished ? 1e9 : stubToday();
    var easy = [], walk = [];
    for (var w = 1; w <= f.weeks.length; w++) {
      var tue = start + (w - 1) * 7 + 1, thu = tue + 2, sun = tue + 5;
      if (tue <= today) easy.push({ date: isoOf(tue), week: w, v: 1.02 + 0.012 * w + (w % 3 ? 0 : -0.01), outdoor: false,
                                    partial: w === 3, edited: false });
      if (thu <= today && withOutdoor) easy.push({ date: isoOf(thu), week: w, v: 1.00 + 0.011 * w, outdoor: true,
                                                   partial: false, edited: false });
      if (sun <= today && w < f.weeks.length) walk.push({ date: isoOf(sun), week: w, v: 1.30 + 0.01 * w, outdoor: false,
                                                          partial: false, edited: w === 2 });
    }
    var out = [];
    if (easy.length) out.push({ key: 'easy', type: 'easy', measure: 'eff', points: easy });
    if (walk.length) out.push({ key: 'walk', type: 'walk', measure: 'eff', points: walk });
    var b = stubBench();
    if (b.length) out.push({ key: 'benchmark:5000m', type: 'race', measure: 'time',
      points: b.map(function (x) { return { date: x.date, week: x.week, v: x.sec, outdoor: x.outdoor, partial: false, edited: false }; }) });
    return out;
  };
  var stubWeeks = function () {
    var f = stubPlanFile(), start = dayOf(stubPlans[stubWalker].enrollment.startDate);
    var today = stubFinished ? start + f.weeks.length * 7 : stubToday();
    return f.weeks.map(function (wk, i) {
      if (start + i * 7 > today) return { week: i + 1, share: null, done: 0, asked: 0, ahead: true };
      var c = JSON.parse(s.planCalendar(i + 1)), asked = 0, done = 0;
      c.days.forEach(function (d) {
        if (d.entry.type === 'rest' || dayOf(d.date) > today) return;
        asked++;
        if (d.status === 'done' || (stubFinished && (i + d.date.length) % 4)) done++;
      });
      return { week: i + 1, share: asked ? done / asked : null, done: done, asked: asked, ahead: false };
    });
  };
  s.planProgress = function (withOutdoor) {
    if (!stubPlanFile()) return JSON.stringify({ ok: false, error: 'no plan' });
    return JSON.stringify({ ok: true, weeks: stubWeeks(), series: stubSeries(!!withOutdoor),
                            benchmarks: stubBench(), finished: stubFinished });
  };
  s.planReport = function () {
    if (!stubFinished || !stubPlanFile()) return JSON.stringify({ ok: false, error: 'the plan is still running' });
    var ws = stubWeeks();
    var done = ws.reduce(function (a, w) { return a + w.done; }, 0), asked = ws.reduce(function (a, w) { return a + w.asked; }, 0);
    var ser = stubSeries(true);
    var gains = ser.filter(function (x) { return x.points.length > 1; }).map(function (x) {
      var a = x.points[0], b = x.points[x.points.length - 1];
      return { key: x.key, type: x.type, measure: x.measure, first: a, last: b,
               gain: x.measure === 'time' ? (a.v - b.v) / a.v : (b.v - a.v) / a.v };
    });
    return JSON.stringify({ ok: true, weeks: ws, done: done, asked: asked, partial: 2, missed: asked - done - 2,
      m: 61300, sec: 27840, runs: done + 2, benchmarks: stubBench(), gains: gains,
      startDate: stubPlans[stubWalker].enrollment.startDate, raceDate: null });
  };
  s.planProposal = function () {
    var mine = stubPlans[stubWalker];
    if (stubAnswered || !mine || !/(^|[?&])proposal=on/.test(global.location.search)) return 'null';
    var start = dayOf(mine.enrollment.startDate);
    var prop = JSON.parse(s.planSeed(5000, 1752)).pace;
    prop.walk = mine.pace.walk;
    return JSON.stringify({ from: { id: 'test1', date: isoOf(start + 6), week: 1, type: 'test', plannedM: 5000,
      m: 5000, sec: 1752, outdoor: false, avgHr: 168 }, current: mine.pace, proposed: prop });
  };
  s.planProposalAnswer = function (json) {
    var o = JSON.parse(json), pr = JSON.parse(s.planProposal());
    if (!pr || pr.from.id !== o.id) return JSON.stringify({ ok: false, error: 'nothing to answer' });
    s.lastProposalAnswer = o;
    if (o.apply) stubPlans[stubWalker].pace = pr.proposed;
    stubAnswered = true;
    var st = JSON.parse(s.planState()); st.ok = true;
    return JSON.stringify(st);
  };
  s.planCheckOff = function (json) {
    var o = JSON.parse(json);
    mySessions().push({ week: o.week, weekday: o.weekday, status: 'done', source: 'check_off',
      date: isoOf(stubToday()), m: null, sec: null, share: null, avgHr: null, effort: null,
      notes: o.notes || null, edited: false, swapped: false });
    return JSON.stringify({ ok: true });
  };
  s.planMove = function (json) {
    var o = JSON.parse(json);
    mySessions().push({ week: o.week, weekday: o.weekday, status: 'moved', source: 'move', date: o.date });
    return JSON.stringify({ ok: true });
  };
  /* Remembered, like lastPlanDay, so tools/uitest can see what was sent. */
  s.planOutdoor = function (json) {
    var o = JSON.parse(json);
    s.lastOutdoor = o;
    var pl = JSON.parse(s.planDay(o.week, o.weekday)).planned;
    var share = pl.byDistance ? o.distanceM / pl.m : o.sec / pl.sec;
    var status = share >= 0.9 ? 'done' : 'partial';
    mySessions().push({ week: o.week, weekday: o.weekday, status: status, source: 'outdoor_manual', date: o.date,
      m: o.distanceM, sec: o.sec, share: share, avgHr: o.avgHr, effort: o.effort, notes: o.notes || null,
      edited: false, swapped: false });
    return JSON.stringify({ ok: true, status: status });
  };
  /* PlanMetrics.compareJson's shape, canned: an easy run against last
     week's ("" is the run just finished; a walk id is one from History).
     ?compare=reps gives an interval day instead, ?compare=none nothing. */
  s.planCompare = function (walkId) {
    var m = /(^|[?&])compare=(\w+)/.exec(global.location.search), kind = m ? m[2] : 'easy';
    if (kind === 'none') return 'null';
    if (kind === 'reps') return JSON.stringify({ key: 'interval:400m', type: 'interval',
      then: { date: '2026-12-10', source: 'treadmill', daysAgo: 7 },
      rows: [{ k: 'pace', label: 'Rep pace', now: 12.4, then: 12.1 },
             { k: 'spread', label: 'Slowest rep less fastest', now: 4, then: 7 },
             { k: 'hr', label: 'Heart rate on the reps', now: 168, then: 171 },
             { k: 'recovery', label: 'Drop in the first minute of rest', now: 27, then: 31 }],
      reps: { now: [118, 116, 117, 115, 119, 116], then: [121, 119, 123, 117, 120, 118] } });
    return JSON.stringify({ key: 'easy', type: 'easy',
      then: { date: '2026-12-10', source: walkId ? 'outdoor_manual' : 'treadmill', daysAgo: 7 },
      rows: [{ k: 'pace', label: 'Pace', now: 9.6, then: 9.3 },
             { k: 'hr', label: 'Average heart rate', now: 141, then: 146 },
             { k: 'eff', label: 'Metres per heartbeat', now: 1.13, then: 1.06 }],
      reps: { now: [], then: [] } });
  };
  /* PlanWorkout.build, copied for the desk: the console builds its own. */
  s.planDay = function (w, i) {
    var f = stubPlanFile(), wk = f && f.weeks[w - 1], d = wk && wk.days[i];
    if (!d) return JSON.stringify({ ok: false, error: 'no such plan day' });
    var pace = stubPlans[stubWalker].pace;
    var one = function (name, m, sec, kph, grade, endKph) {
      var p = m != null ? { type: 'phase', name: name, m: m, kph: kph, grade: grade || 0 }
                        : { type: 'phase', name: name, sec: sec, kph: kph, grade: grade || 0 };
      if (endKph != null && endKph !== kph) p.end_kph = endKph;
      return p;
    };
    /* PlanWorkout.tempoParts: build to a short peak two-thirds in, ease off. */
    var tempoParts = function (d) {
      var total = d.easy_s + d.fast_s + d.cool_s;
      var hold = Math.min(360, Math.max(60, Math.round(total * 0.10)));
      var hs = Math.max(d.easy_s, Math.round(total * 2 / 3 - hold / 2)), he = Math.min(total, hs + hold);
      var rise = hs - d.easy_s, build = Math.min(rise, 1200), fall = total - he, ease = Math.min(fall, 600);
      return [one('Easy', null, rise - build, pace.easy), one('Build', null, build, pace.easy, 0, pace.tempo),
              one('Tempo', null, he - hs, pace.tempo), one('Ease off', null, ease, pace.tempo, 0, pace.easy),
              one('Easy', null, fall - ease, pace.easy)].filter(function (p) { return p.sec > 0; });
    };
    var items, warm = 0, planned = 0;
    if (d.type === 'easy' || d.type === 'long') items = [one(d.type === 'long' ? 'Long run' : 'Easy run', d.distance_m, d.duration_s, pace.easy)];
    else if (d.type === 'fast') items = [one('Fast run', d.distance_m, d.duration_s, pace.fast)];
    else if (d.type === 'walk') items = [one('Walk', null, d.duration_s, pace.walk)];
    else if (d.type === 'interval') items = [{ type: 'group', name: 'Intervals', rounds: d.reps, phases: [
      one('Rep', d.work_m, d.work_s, pace.interval, d.work_grade), one('Recover', d.recover_m, d.recover_s, pace.recovery)] }];
    else if (d.type === 'tempo') { items = tempoParts(d); warm = d.easy_s; }
    else if (d.type === 'test' || d.type === 'race') items = [one(d.type === 'race' ? 'Race' : 'Test', d.distance_m, null, pace.fast)];
    else return JSON.stringify({ ok: true, workout: null });
    var sec = 0, allM = true;
    var est = function (p) { return p.m ? p.m / (p.kph / 3.6) : p.sec; };
    items.forEach(function (it) {
      var ps = it.type === 'group' ? it.phases : [it], n = it.type === 'group' ? it.rounds : 1;
      ps.forEach(function (p) { planned += n * (p.m || 0); sec += n * est(p); if (!p.m) allM = false; });
    });
    return JSON.stringify({ ok: true, warmupSec: warm, plannedM: planned,
      planned: { m: planned, sec: sec, byDistance: allM },
      workout: { id: '', name: 'Wk ' + w + ' ' + ['Mon', 'Tue', 'Wed', 'Thu', 'Fri', 'Sat', 'Sun'][i] + ' · plan',
                 preset: null, items: items } });
  };
  /* Remembered, so tools/uitest can see what a plan day would have run. */
  s.choosePlanDay = function (json) {
    s.lastPlanDay = JSON.parse(json);
    console.log('Stride.choosePlanDay', [json]);
    return JSON.stringify({ ok: true });
  };
  s.hiitCheck = function () { return JSON.stringify({ ok: true }); };
  /* No bridge on a desk. tools/uitest can flip this to see the App choice. */
  s.appAvailable = function () { return !!s.appOn; };
  s.chooseHiitJson = function (json) { console.log('Stride.chooseHiitJson', [json]); };

  /* A made-up walker's history for a desktop browser: about three walks a
     week over the last fourteen weeks, of every kind, newest first, with a
     VO2 estimate on the longer ones and a slow rise in it. The console reads
     the real thing from history.json — see Bridge.history. */
  s.history = function (who, limit) {
    if (!who) return '[]';
    var out = [], day = 86400000, now = Date.now(), i, t, kind, km, mins;
    var kinds = ['casual', 'route', 'guided', 'casual', 'hiit'];
    var plans = { casual: '', route: 'Hilly 5k', guided: 'Rolling hills', hiit: 'Intermediate' };
    for (i = 0; i < 42 && out.length < (limit || 100); i++) {
      t = now - Math.round(i * 2.3 * day) - 3600000 * (i % 5);
      kind = kinds[i % kinds.length];
      km = kind === 'route' ? 5.0 : 2.4 + (i * 7 % 13) / 5;
      mins = kind === 'hiit' ? 28 : km * 11;
      out.push({ who: who, startedAt: t, elapsed: Math.round(mins * 60),
                 distance: Math.round(km * 1000), calories: Math.round(km * 62),
                 climbM: kind === 'route' ? 34 : 0, avgSpeed: Math.round(km / mins * 600) / 10,
                 maxSpeed: 7.2, maxIncline: 4, avgPulse: i % 6 === 5 ? 0 : 128 + (i * 11 % 19),
                 maxPulse: 150, plan: plans[kind], kind: i > 36 ? '' : kind,
                 routeKey: kind === 'route' ? 'r1' : '',
                 vo2max: mins >= 25 && i % 3 !== 1 ? Math.round((44 - i * 0.12 + (i % 4) * 0.4) * 10) / 10 : 0 });
    }
    return JSON.stringify(out);
  };
  s.boardLimits = function () { return '{"minKph":1.6,"maxKph":19,"minGrade":-3,"maxGrade":12}'; };

  var pretendUi = 'dark';
  s.currentUi = function () { return pretendUi; };
  s.availableUis = function () {
    return '["dark","light"]';
  };
  s.setUi = function (name) { pretendUi = name; console.log('Stride.setUi', name); };

  /**
   * Coordinates and recorded elevation for a demo route.
   *
   * Generated rather than written out: a real 5 km track is 130 points and 500
   * elevation samples, and fifteen kilobytes of fixture data would ship inside
   * the APK to be used by nothing but a browser on a desk.
   *
   * The shape is a closed wander scaled so its perimeter is the route's stated
   * distance, and the altitude is the published segments integrated from a base
   * — so the map, the strip and the deck all agree, which is the property being
   * tested. See stride_gpx.py for what the real thing looks like.
   */
  function demoGeometry(route, lat, lon, baseEle) {
    var N = 128, i, ang, r, pt = [], cum = [0], total = 0;
    for (i = 0; i <= N; i++) {
      ang = i / N * Math.PI * 2;
      r = 1 + 0.22 * Math.cos(3 * ang) + 0.1 * Math.sin(5 * ang);
      pt.push([r * Math.cos(ang), r * Math.sin(ang)]);
      if (i > 0) {
        total += Math.sqrt(Math.pow(pt[i][0] - pt[i - 1][0], 2) +
                           Math.pow(pt[i][1] - pt[i - 1][1], 2));
        cum.push(total);
      }
    }
    var scale = route.distance_m / total;          // unit wander → real metres
    var mPerLat = 111320, mPerLon = 111320 * Math.cos(lat * Math.PI / 180);
    route.track = pt.map(function (p, j) {
      return [+(lat + p[1] * scale / mPerLat).toFixed(6),
              +(lon + p[0] * scale / mPerLon).toFixed(6),
              +(cum[j] * scale).toFixed(1)];
    });

    var elev = [], alt = baseEle, x = 0, seg = 0;
    while (x <= route.distance_m) {
      while (seg < route.segments.length - 1 && x > route.segments[seg][1]) seg++;
      elev.push([x, +alt.toFixed(1)]);
      alt += route.segments[seg][2] / 100 * 10;
      x += 10;
    }
    route.elev = elev;
    return route;
  }

  /* Two routes on the desktop, so the third control card and the route list can
     be designed and reviewed in a browser. Real ones come from the phone, and
     the shape matches RouteStore.swift exactly: segments are
     [startM, endM, incline] triples. */
  s.routes = function () {
    return JSON.stringify([
      demoGeometry({ id: 'demo-river', name: 'Friday river loop', distance_m: 5060,
        climb_m: 18, difficulty: 1.0,
        segments: [[0,900,0],[900,1400,1],[1400,2100,2],[2100,2600,1],
                   [2600,3400,0],[3400,3900,-1],[3900,4500,0],[4500,5060,1]] },
        51.4501, -2.5972, 24),
      demoGeometry({ id: 'demo-hill', name: 'Thursday the hill', distance_m: 3030,
        climb_m: 68, difficulty: 1.0,
        segments: [[0,200,6],[200,700,8],[700,1100,5],[1100,1600,2],
                   [1600,2100,-2],[2100,2500,-3],[2500,3030,0]] },
        51.4622, -2.6301, 41)
    ]);
  };
  global.Stride = s;
  return true;
}

/* ===========================================================================
   6b. WAKING THE MACHINE
   ---------------------------------------------------------------------------
   Two things on this console sleep, and the tap only ever woke one of them.

   The panel dims itself after five idle minutes; each UI owns that, because
   each owns its own sleep screen. The control board runs an idle timer of its
   own that STRIDE does not set, and when it expires the machine goes dormant —
   FitPro.Mode.SLEEP, which the HUD reads every poll and used to render as a
   shrug. Come back after a week away and everything looks right: the screen
   lights, the buttons answer, and the belt will not move for anything.

   iFit's own console had the step this restores. A tap woke the display, and
   then it asked, separately, whether to wake the machine as well. Keeping the
   two apart is right and not merely nostalgic: waking the board spins a motor
   controller up in a dark room, and somebody walking past to read the clock
   has not asked for that.

   So the tap always wakes the panel. If the board is already up — the ordinary
   morning — nothing else happens and the tap is the whole gesture, exactly as
   it has always been. The question is only put when there is something to ask.
   =========================================================================== */

var WAKE_POLL_MS = 300;
var WAKE_LINES = {
  asleep:      ['The treadmill is asleep.',
                'The screen is awake. Wake the machine as well?'],
  waking:      ['Waking the machine\u2026', 'It takes a moment to come back.'],
  unreachable: ['The machine did not answer.',
                'Switch it off at the wall, wait a moment, and switch it back on.']
};

/* One wake at a time. Every press inside the question also reaches the
   overlay's own tap handler underneath it, and without this each one would
   tear down the exchange it was answering. */
var wakeBusy = false;

/**
 * The tap on a sleeping console.
 *
 * Always wakes the panel. Calls `done` — the UI's own "put the sleep screen
 * away" — either immediately, when the machine is up and there is nothing to
 * ask, or once the question has been answered one way or the other.
 */
function wakeStep(overlay, done) {
  /* Unconditionally and first: whatever gets decided about the machine, the
     tap that arrived was aimed at a dark screen. */
  Stride.dim(false);
  if (wakeBusy) return;
  if (!overlay || Stride.wakeState() === 'awake') { done(); return; }
  wakeBusy = true;

  var ask = overlay.querySelector('.wakeask');
  if (!ask) {
    /* Built here and styled inline: the sleep screen is a dark field with a
       clock on it in both themes, and this stays colourless so it does not
       have to pick an accent. */
    ask = document.createElement('div');
    ask.className = 'wakeask';
    ask.style.cssText = 'position:absolute;top:0;right:0;bottom:0;left:0;' +
      'display:flex;flex-direction:column;align-items:center;justify-content:center;' +
      'text-align:center;color:#d6d1cb;font-weight:200;z-index:1';
    ask.innerHTML =
      '<div class="wt" style="font-size:44px;letter-spacing:.01em"></div>' +
      '<div class="ws" style="margin-top:20px;font-size:20px;color:#837d75"></div>' +
      '<div class="wb" style="margin-top:54px;display:flex"></div>';
    overlay.appendChild(ask);
  }

  /* The clock and "tap to wake" belong to the sleeping screen, not to this
     one. Hidden rather than removed — they are the UI's markup, and they go
     back exactly as they were. */
  var hidden = [];
  for (var i = 0; i < overlay.children.length; i++) {
    if (overlay.children[i] === ask) continue;
    hidden.push(overlay.children[i]);
    overlay.children[i].style.visibility = 'hidden';
  }

  var timer = null;

  function button(label, fn) {
    var b = document.createElement('div');
    b.style.cssText = 'margin:0 14px;padding:0 46px;height:84px;line-height:84px;' +
      'font-size:19px;letter-spacing:.22em;border:1px solid #4d4841;color:#d6d1cb;' +
      'touch-action:manipulation';
    b.textContent = label;
    return tap(b, fn);
  }

  function show(state, buttons) {
    ask.querySelector('.wt').textContent = WAKE_LINES[state][0];
    ask.querySelector('.ws').textContent = WAKE_LINES[state][1];
    var row = ask.querySelector('.wb');
    row.innerHTML = '';
    buttons.forEach(function (b) { row.appendChild(b); });
    ask.style.display = 'flex';
    /* The finger that opened this is still on the glass, over whichever
       button has just been drawn under it. Same rule as waking the screen. */
    suppress(400);
  }

  function close() {
    if (timer) { global.clearInterval(timer); timer = null; }
    ask.style.display = 'none';
    hidden.forEach(function (c) { c.style.visibility = ''; });
    wakeBusy = false;
    done();
  }

  show('asleep', [
    button('WAKE', function () {
      Stride.wakeBoard();
      show('waking', []);
      timer = global.setInterval(function () {
        var state = Stride.wakeState();
        if (state === 'awake') { close(); return; }
        if (state === 'unreachable') {
          global.clearInterval(timer);
          timer = null;
          show('unreachable', [button('CLOSE', close)]);
        }
      }, WAKE_POLL_MS);
    }),
    button('NOT NOW', close)
  ]);
}

/* ===========================================================================
   ROUTES IN A PICKER
   ---------------------------------------------------------------------------
   Two helpers for the route cards — a route's name is untrusted text, and a
   route's profile is sampled the same way whatever the card looks like.
   =========================================================================== */

/**
 * A route's own gradient profile, sampled evenly for a card sparkline.
 *
 * Strictly better than a generic shape icon: it is the ground you are about to
 * walk. Segments arrive as `[startM, endM, incline]` triples — see
 * RouteStore.swift for why they are bare arrays.
 */
function routePoints(r) {
  var segs = (r && r.segments) || [];
  if (!segs.length) return [0, 0];
  var total = segs[segs.length - 1][1] || 1, out = [];
  for (var i = 0; i <= 40; i++) {
    var d = i / 40 * total, v = segs[segs.length - 1][2];
    for (var j = 0; j < segs.length; j++) {
      if (d < segs[j][1]) { v = segs[j][2]; break; }
    }
    out.push(v);
  }
  return out;
}

/* ---------------------------------------------------------------------------
   THE LOOP MARK
   ---------------------------------------------------------------------------
   A recorded route is usually one way, and one way is not always a walk: the
   half hour from the hospital to the front door is a fine walk and half a
   workout. The mark turns that route into an out-and-back for *this* session —
   Kotlin reverses the ground and inverts the gradients, so the hill you climbed
   on the way out is the one you come down on the way home. See
   Route.outAndBack.

   The glyph is the repeat arrows everybody already knows from a music player,
   because that is what it means and nothing else needs explaining.

   It is a `<span>` inside the card's own button, not a button of its own. A
   button inside a button is invalid and Chromium does the obvious wrong thing
   with the nested tap; the card's single handler asks [tappedLoop] which half
   of itself was hit. That keeps the card on one tap handler.
   --------------------------------------------------------------------------- */

var LOOP_PATH = 'M7 7h10v3l4-4-4-4v3H5v6h2V7zm10 10H7v-3l-4 4 4 4v-3h12v-6h-2v4z';

/**
 * Total ascent in metres of walking this route out and back.
 *
 * Mirrors `Route.outAndBack` in Routes.kt, and has to: a card that says "68 m
 * of climb" beside a looped route is describing a walk nobody is going to take.
 * Reversing the ground turns every descent into a climb, so the answer is the
 * sum of the *absolute* rise of every segment — which for a route that does not
 * end where it started is not twice its one-way figure.
 */
function loopedClimb(r) {
  var segs = (r && r.segments) || [], m = 0;
  for (var i = 0; i < segs.length; i++) {
    m += Math.abs(segs[i][2]) / 100 * (segs[i][1] - segs[i][0]);
  }
  return m;
}

/** Markup for the mark. `on` lights it. Every UI styles `.loop` itself. */
function loopMark(on) {
  return '<span class="loop' + (on ? ' on' : '') + '">' +
         '<svg viewBox="0 0 24 24"><path d="' + LOOP_PATH + '"/></svg></span>';
}

/**
 * Did this tap land on the loop mark rather than on the card around it?
 *
 * Walks up from the target rather than using `closest`, which on this WebView
 * is not reliable from an SVG child, and the thing under a finger here is
 * usually the `<path>`.
 */
function tappedLoop(e) {
  for (var n = e && e.target; n; n = n.parentNode) {
    if (n.classList && n.classList.contains('loop')) return true;
  }
  return false;
}

/** Route names are typed by a person on a phone, and every UI builds its cards
 *  with innerHTML. */
function esc(t) {
  return String(t == null ? '' : t).replace(/[&<>"]/g, function (c) {
    return { '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;' }[c];
  });
}

/* ========================================================================= */

global.STRIDE = {
  formatDistance: formatDistance,
  track: track,
  profile: profile,
  hillCount: hillCount,
  adapt: adapt,
  setPlan: setPlan,
  resetDerived: resetDerived,

  routePoints: routePoints,
  loopMark: loopMark,
  tappedLoop: tappedLoop,
  loopedClimb: loopedClimb,
  esc: esc,
  profiles: profiles,
  allowGuest: allowGuest,
  DURATIONS: DURATIONS,
  SHAPES: SHAPES,

  UI_META: UI_META,
  people: people,
  defaultWalker: defaultWalker,
  uiList: uiList,
  currentUi: currentUi,

  tap: tap,
  stepper: stepper,
  hold: hold,
  suppress: suppress,
  justWoke: justWoke,
  wakeStep: wakeStep,

  mmss: mmss,
  nf: nf,
  km: km,
  dist: dist,
  distanceLeft: distanceLeft,
  alarm: alarm,
  spd: spd,
  elev: elev,
  distUnit: distUnit,
  lapMetres: lapMetres,
  /* For an interface that reads the raw frame instead of adapt() — which is
     the only other thing that sets the unit here. hud.html is one, and
     without this its ring went on counting 400 m laps on a console set to
     miles; see applyUnits() there. */
  setUnits: setUnits,
  spdUnit: spdUnit,
  elevUnit: elevUnit,
  applyUnitLabels: applyUnitLabels,
  durationLabel: durationLabel,
  fanName: fanName,
  fanLabel: fanLabel,

  ZONES: ZONES,
  zoneRows: zoneRows,
  ASSUMED_AGE: ASSUMED_AGE,
  MAX_MIN: MAX_MIN,
  MAX_MAX: MAX_MAX,
  maxPulse: maxPulse,
  zoneFloorsFor: zoneFloorsFor,
  zoneOf: zoneOf,
  zoneColour: zoneColour,
  zoneAutoNote: zoneAutoNote,
  hrGraph: hrGraph,
  vo2max: vo2max,
  beatStyle: beatStyle,

  stub: stub,

  /** document.getElementById, because every UI wants it on the first line. */
  $: function (id) { return document.getElementById(id); }
};

})(window);
