/* ===================================================================
   Bifrost - the living background.

   The bridge is the payment channel. It idles low, gathers as the key is
   cut, and either ERUPTS open or collapses dead - so the background states
   what is happening before the text does.

   Two effects sit on top of the eased state machine, because easing alone
   reads as a slow fade and a bridge opening should not fade:

     surge     a shockwave down the bridge, ribbons whipping, white bloom
     window    the code's remaining life - the bridge wanes as it runs out,
               and beats once a second over the last stretch
     shock     one hard jolt, colour thrown to ember - a single refusal
     drain     colour bleeds out, the bridge goes grey but STAYS visible
     dark      the light finally goes out, well after the colour did

   Both are fired by setState itself, so a caller cannot forget to trigger
   one and leave the state and its effect out of step.

   Constraints, because this runs on a phone over a tunnel during a demo:
   one canvas, one rAF loop, DPR capped at 2, fewer but THICKER ribbons on
   narrow screens, paused when hidden, one static frame under
   prefers-reduced-motion.
   =================================================================== */

window.Heimdall = window.Heimdall || {};

window.Heimdall.bifrost = (function () {
  'use strict';

  var SPECTRUM = [
    { h: 276, s: 92, l: 62 },   /* violet */
    { h: 228, s: 96, l: 62 },   /* indigo */
    { h: 190, s: 94, l: 58 },   /* cyan   */
    { h: 150, s: 82, l: 56 },   /* aurora */
    { h: 44,  s: 98, l: 62 },   /* gold   */
    { h: 8,   s: 92, l: 62 }    /* ember  */
  ];

  /*
    The range between idle and open is deliberately enormous. A background
    that only brightens a little is not saying anything; the bridge opening
    has to be unmistakable from across a room.
  */
  var STATES = {
    idle:      { amp: 0.55, speed: 0.55, bloom: 0.26, sat: 0.80, spread: 1.00 },
    gathering: { amp: 1.15, speed: 1.70, bloom: 0.58, sat: 1.00, spread: 1.10 },
    charging:  { amp: 0.85, speed: 1.00, bloom: 0.42, sat: 0.95, spread: 1.00 },
    verifying: { amp: 1.90, speed: 3.20, bloom: 0.90, sat: 1.10, spread: 1.25 },
    waiting:   { amp: 0.40, speed: 0.28, bloom: 0.30, sat: 0.38, spread: 0.85 },
    open:      { amp: 3.10, speed: 1.80, bloom: 2.30, sat: 1.45, spread: 1.75 },

    /*
      Sealed is a GREY BRIDGE, not an absent one. The values here still draw
      something - slow, colourless, guttering. Previously they were near zero
      and the frame went black almost at once, which read as the canvas
      failing rather than as a bridge dying. The blackout is now a separate,
      much later envelope, and this state is what is visible while it waits.
    */
    sealed:    { amp: 0.46, speed: 0.15, bloom: 0.34, sat: 0.05, spread: 0.70 }
  };

  /* Seconds of visible grey before the light begins to go. */
  var GREY_HOLD = 1.5;

  var canvas, ctx, raf = null;
  var width = 0, height = 0, dpr = 1;
  var ribbons = [], motes = [], starSeed = [];
  var t = 0;

  var reduced = false, running = false;

  var cur = clone(STATES.idle);
  var tgt = clone(STATES.idle);

  var pointer = { x: 0, y: 0, ex: 0, ey: 0 };
  var charge = 0, chargeEased = 0;
  var flare = 0;

  /*
    Surge attacks instantly and decays - a flash should have no ramp.

    Collapse is the opposite and needs one. Snapping it to full strength
    made the bridge go black between two frames, which read as a rendering
    fault rather than as a bridge dying. It now eases toward an aim, so the
    energy bleeds out over about a second, and eases back when a live state
    clears it.
  */
  var surge = 0;

  /*
    Death is two movements, not one, because they are two different events
    and collapsing them into a single fade made the screen simply go black.

      drain  colour and energy leave, over about a second. The bridge is
             still there and still moving - grey, thin, guttering.
      dark   the light itself goes, and only after GREY_HOLD seconds of that
             grey. This is the slow one; it is what the eye reads as dying
             rather than as switching off.

    dyingFor counts the seconds since the death began, or -1 when the bridge
    is not dying. Driving the hold from the frame loop rather than from a
    timer keeps it honest when the tab is hidden: a backgrounded page stops
    animating, and a setTimeout would have run the blackout against a frozen
    canvas, so the user returns to a bridge that died where they could not
    see it.
  */
  var drain = 0, drainAim = 0;
  var dark = 0, darkAim = 0;
  var dyingFor = -1;

  /*
    One refusal is not a death. Shock is a single hard jolt - the bridge
    shudders, throws its colour to ember and recovers within a second. It
    has to be legible on its own, because a wrong code and a wrong finger
    are the two moments the user most needs the background to acknowledge.
  */
  var shock = 0;

  /*
    How much life the one-time code has left, 1 down to 0.

    The countdown is the tensest part of the flow and the background was
    silent through all of it. Now the bridge wanes with the window - never to
    nothing, because running out of time is not the same event as being
    refused, and the two must not look alike. Below URGENT_BELOW it also
    beats once per second, so the last seconds are counted by the background
    rather than only by the digits.

    beat is wall-clock seconds accumulated in the frame loop. It is kept
    separate from t, which is scaled by the current state's speed - a pulse
    that sped up whenever the bridge did would no longer be a second.
  */
  var URGENT_BELOW = 0.28;
  var windowLevel = 1, windowEased = 1;
  var beat = 0;

  function clone(o) { return Object.assign({}, o); }

  /* --------------------------------------------------------------- setup */

  function init() {
    canvas = document.getElementById('bifrost');
    if (!canvas || !canvas.getContext) { return; }
    ctx = canvas.getContext('2d');
    if (!ctx) { return; }

    reduced = window.matchMedia
      && window.matchMedia('(prefers-reduced-motion: reduce)').matches;

    resize();
    build();

    window.addEventListener('resize', debounce(function () {
      if (resize()) { build(); }
      if (reduced) { draw(); }
    }, 180));

    if (window.ResizeObserver) {
      new ResizeObserver(function () {
        if (resize()) { build(); if (reduced) { draw(); } }
      }).observe(canvas);
    }

    if (reduced) { draw(); return; }

    window.addEventListener('pointermove', onPointer, { passive: true });
    window.addEventListener('deviceorientation', onTilt, { passive: true });
    document.addEventListener('visibilitychange', function () {
      if (document.hidden) { stop(); } else { start(); }
    });

    start();
  }

  /* Self-healing: a canvas laid out at zero would otherwise stay zero,
     because the resize event that would have corrected it already passed. */
  function resize() {
    var w = canvas.clientWidth || window.innerWidth || 0;
    var h = canvas.clientHeight || window.innerHeight || 0;
    var d = Math.min(window.devicePixelRatio || 1, 2);
    if (w <= 0 || h <= 0) { return false; }

    var tw = Math.floor(w * d), th = Math.floor(h * d);
    if (canvas.width === tw && canvas.height === th) { return false; }

    dpr = d; width = w; height = h;
    canvas.width = tw; canvas.height = th;
    ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
    return true;
  }

  function build() {
    var narrow = width < 640;

    /*
      Narrow screens get FEWER but THICKER ribbons. Thin ribbons vanish on a
      phone - the bridge has to read at arm's length on a small display,
      not merely exist in the markup.
    */
    var count = narrow ? 5 : 7;
    var baseThickness = narrow ? 64 : 52;
    var baseOffset = narrow ? 30 : 34;

    ribbons = [];
    for (var i = 0; i < count; i++) {
      var mid = (count - 1) / 2;
      ribbons.push({
        colour: SPECTRUM[i % SPECTRUM.length],
        offset: (i - mid) * baseOffset,
        thickness: baseThickness * (1 - Math.abs(i - mid) / count * 0.30),
        freq: 0.6 + i * 0.19,
        phase: i * 1.7,
        drift: 0.24 + i * 0.055,
        alpha: (narrow ? 0.44 : 0.34) - i * 0.011
      });
    }

    motes = [];
    var moteCount = narrow ? 34 : 58;
    for (var m = 0; m < moteCount; m++) { motes.push(newMote(Math.random())); }
  }

  function newMote(atProgress) {
    return {
      p: atProgress,
      spread: (Math.random() - 0.5) * 2,
      speed: 0.0004 + Math.random() * 0.0011,
      size: 0.7 + Math.random() * 2.1,
      colour: SPECTRUM[(Math.random() * SPECTRUM.length) | 0],
      twinkle: Math.random() * Math.PI * 2
    };
  }

  /* ---------------------------------------------------------------- loop */

  function start() {
    if (running || reduced) { return; }
    running = true;
    raf = requestAnimationFrame(frame);
  }

  function stop() {
    running = false;
    if (raf) { cancelAnimationFrame(raf); raf = null; }
  }

  function frame() {
    if (!running) { return; }
    if (resize()) { build(); }

    t += 0.0045 * (cur.speed + surge * 5.5);

    var k = 0.05;
    cur.amp    += (tgt.amp    - cur.amp)    * k;
    cur.speed  += (tgt.speed  - cur.speed)  * k;
    cur.bloom  += (tgt.bloom  - cur.bloom)  * k;
    cur.sat    += (tgt.sat    - cur.sat)    * k;
    cur.spread += (tgt.spread - cur.spread) * k;

    pointer.ex += (pointer.x - pointer.ex) * 0.055;
    pointer.ey += (pointer.y - pointer.ey) * 0.055;
    chargeEased += (charge - chargeEased) * 0.08;

    flare *= 0.93;
    surge *= 0.972;                          /* the eruption lingers */
    shock *= 0.895;                          /* one jolt, gone within a second */

    drain += (drainAim - drain) * 0.045;     /* colour bleeds out, ~1s */
    windowEased += (windowLevel - windowEased) * 0.06;
    beat += 0.0166;                          /* real seconds, for the pulse */

    /* The blackout waits for the grey to be seen before it starts. */
    if (dyingFor >= 0) {
      dyingFor += 0.0166;
      if (dyingFor >= GREY_HOLD) { darkAim = 1; }
    }
    dark += (darkAim - dark) * 0.016;        /* and then leaves slowly, ~2.5s */

    draw();
    raf = requestAnimationFrame(frame);
  }

  /* ---------------------------------------------------------------- draw */

  /* How hard the bridge is straining against the clock, 0..1. */
  function urgency() {
    return windowEased < URGENT_BELOW ? (URGENT_BELOW - windowEased) / URGENT_BELOW : 0;
  }

  /* A sharp once-per-second throb, only in the last stretch. */
  function heartbeat() {
    /*
      Nothing beats while the bridge is dying. The window sits at zero once a
      code expires, which is maximum urgency, so without this the amber pulse
      went on throbbing straight through the collapse and out the far side -
      a dead bridge still counting down a clock that had already run out.
    */
    if (dyingFor >= 0) { return 0; }

    var u = urgency();
    if (u <= 0) { return 0; }
    return u * Math.pow(Math.abs(Math.sin(Math.PI * beat)), 8);
  }

  function draw() {
    var w = width, h = height;

    ctx.globalCompositeOperation = 'source-over';
    var base = ctx.createLinearGradient(0, 0, 0, h);
    base.addColorStop(0, '#04050b');
    base.addColorStop(0.45, '#070915');
    base.addColorStop(1, '#03040a');
    ctx.fillStyle = base;
    ctx.fillRect(0, 0, w, h);

    drawStars(w, h);

    ctx.globalCompositeOperation = 'lighter';

    /*
      The bridge sits low on a phone and centred on a desktop. On a narrow
      screen the content fills most of the viewport, so a centred bridge is
      simply behind the text - present in the render and invisible to the
      reader.
    */
    /* A dying bridge sags. Small, but it is the difference between a
       bridge losing its colour and a bridge losing its hold. */
    var midY = h * (width < 640 ? 0.78 : 0.52) + pointer.ey * h * 0.03
             + drain * h * 0.035;
    var span = w * 1.3;
    var x0 = -w * 0.15 + pointer.ex * w * 0.02;

    for (var i = 0; i < ribbons.length; i++) {
      drawRibbon(ribbons[i], x0, midY, span, h);
    }

    drawMotes(x0, midY, span);

    if (surge > 0.01) { drawShockwave(x0, midY, span, h); }

    /* Core light along the bridge, lifted by charge and by the eruption. */
    var coreA = (0.06 + chargeEased * 0.26 + flare * 0.4 + surge * 0.9
               + heartbeat() * 0.30) * cur.bloom;
    if (coreA > 0.01) {
      var reach = 46 + surge * 140;
      var core = ctx.createLinearGradient(0, midY - reach, 0, midY + reach);
      core.addColorStop(0, 'rgba(255,255,255,0)');
      core.addColorStop(0.5, 'rgba(228,242,255,' + Math.min(0.85, coreA) + ')');
      core.addColorStop(1, 'rgba(255,255,255,0)');
      ctx.fillStyle = core;
      ctx.fillRect(0, midY - reach, w, reach * 2);
    }

    /* A full-frame white bloom at the peak of the eruption. */
    if (surge > 0.02) {
      ctx.fillStyle = 'rgba(255,255,255,' + (surge * surge * 0.30) + ')';
      ctx.fillRect(0, 0, w, h);
    }

    ctx.globalCompositeOperation = 'source-over';

    /*
      The clock, in amber. Deliberately warm rather than red: red is the
      refusal flash above, and a code merely expiring has not refused
      anything. Two different events, two different colours.
    */
    var hb = heartbeat();
    if (hb > 0.01) {
      ctx.fillStyle = 'rgba(255,150,40,' + (hb * 0.085) + ')';
      ctx.fillRect(0, 0, w, h);
    }

    /*
      Refusal, in red, across the whole frame. Squared so it spikes and
      clears rather than sitting there as a wash - this is a flinch.
    */
    if (shock > 0.02) {
      ctx.fillStyle = 'rgba(120,14,20,' + (shock * shock * 0.34) + ')';
      ctx.fillRect(0, 0, w, h);
    }

    /* And finally the light goes - long after the colour did. */
    if (dark > 0.01) {
      ctx.fillStyle = 'rgba(3,4,9,' + (dark * 0.95) + ')';
      ctx.fillRect(0, 0, w, h);
    }

    var vig = ctx.createRadialGradient(
      w / 2, h * 0.5, Math.min(w, h) * 0.20,
      w / 2, h * 0.5, Math.max(w, h) * 0.80);
    vig.addColorStop(0, 'rgba(0,0,0,0)');
    vig.addColorStop(1, 'rgba(0,0,0,0.70)');
    ctx.fillStyle = vig;
    ctx.fillRect(0, 0, w, h);
  }

  function drawStars(w, h) {
    if (starSeed.length === 0) {
      for (var i = 0; i < 110; i++) {
        starSeed.push({
          x: Math.random(), y: Math.random(),
          r: Math.random() * 1.2 + 0.2,
          a: Math.random() * 0.5 + 0.12,
          tw: Math.random() * Math.PI * 2
        });
      }
    }
    ctx.globalCompositeOperation = 'lighter';
    for (var s = 0; s < starSeed.length; s++) {
      var st = starSeed[s];
      var tw = reduced ? 1 : (0.7 + Math.sin(t * 6 + st.tw) * 0.3);
      /* The stars outlast the bridge. They belong to the sky, not the
         crossing, so only the blackout takes them. */
      ctx.globalAlpha = st.a * tw * (1 - dark * 0.92);
      ctx.fillStyle = '#cfe0ff';
      ctx.beginPath();
      ctx.arc(st.x * w - pointer.ex * 10, st.y * h - pointer.ey * 10, st.r, 0, 6.284);
      ctx.fill();
    }
    ctx.globalAlpha = 1;
  }

  function drawRibbon(r, x0, midY, span, h) {
    var steps = width < 640 ? 30 : 44;
    var amp = (h * 0.06) * cur.amp * (0.6 + r.drift)
            * (1 + surge * 1.6) * (1 - shock * 0.45);

    /* A guttering flicker while the bridge is grey but not yet out. It is
       only visible in the window between the two envelopes, which is the
       window this whole two-phase death exists to create. */
    var gutter = 1 + Math.sin(t * 44 + r.phase) * 0.09 * drain * (1 - dark);

    /* The jolt: ribbons kicked out of line, then snapping back. */
    var jolt = Math.sin(t * 120 + r.phase * 3) * shock * 13;

    /*
      The clock's toll. Floored at half rather than falling to nothing: an
      expiring code still has a live bridge behind it, and only a refusal
      may put the bridge out.
    */
    var life = 0.5 + 0.5 * windowEased;

    var top = [], bottom = [];

    for (var i = 0; i <= steps; i++) {
      var p = i / steps;
      var x = x0 + p * span;

      var wave =
        Math.sin(p * Math.PI * r.freq * 2 + t * 6 * r.drift + r.phase) * amp +
        Math.sin(p * Math.PI * r.freq * 5 + t * 3.2 - r.phase) * amp * 0.3;

      var taper = Math.sin(p * Math.PI);
      var thick = r.thickness * (0.32 + taper * 0.68)
                * (1 + surge * 0.9) * (1 - drain * 0.55) * gutter
                * (0.78 + 0.22 * windowEased);

      var y = midY + r.offset * cur.spread * (0.45 + taper * 0.55) + wave
            + jolt * taper;
      top.push([x, y - thick / 2]);
      bottom.push([x, y + thick / 2]);
    }

    var c = r.colour;

    /*
      Under shock every ribbon is dragged toward ember - the spectrum
      briefly collapses to one angry colour and then returns. Under drain
      the saturation goes instead, which is a different kind of loss and
      has to look like one.
    */
    var hue = c.h + (8 - c.h) * shock * 0.75;
    var sat = Math.max(0, Math.min(100, c.s * cur.sat * (1 - drain * 0.55)));

    /*
      Alpha is only lightly touched by drain. The grey bridge must stay
      legible - it is the blackout's job to remove it, not this.
    */
    var a = r.alpha * cur.bloom
          * (0.7 + chargeEased * 0.5 + flare * 0.6 + surge * 1.3 + shock * 0.5)
          * (1 - drain * 0.30) * gutter * life;

    var grad = ctx.createLinearGradient(x0, 0, x0 + span, 0);
    grad.addColorStop(0.00, 'hsla(' + hue + ',' + sat + '%,' + c.l + '%,0)');
    grad.addColorStop(0.26, 'hsla(' + hue + ',' + sat + '%,' + c.l + '%,' + a + ')');
    grad.addColorStop(0.74, 'hsla(' + (hue + 16) + ',' + sat + '%,' + (c.l + 7) + '%,' + a + ')');
    grad.addColorStop(1.00, 'hsla(' + (hue + 16) + ',' + sat + '%,' + c.l + '%,0)');

    ctx.fillStyle = grad;
    ctx.beginPath();
    ctx.moveTo(top[0][0], top[0][1]);
    for (var j = 1; j < top.length; j++) { ctx.lineTo(top[j][0], top[j][1]); }
    for (var k = bottom.length - 1; k >= 0; k--) { ctx.lineTo(bottom[k][0], bottom[k][1]); }
    ctx.closePath();
    ctx.fill();
  }

  /*
    During a surge the motes stop being points and become streaks, drawn
    back along their direction of travel. Motion blur by hand, and the
    cheapest way to make a burst read as speed rather than as more dots.
  */
  function drawMotes(x0, midY, span) {
    var streak = surge * 120;

    for (var i = 0; i < motes.length; i++) {
      var m = motes[i];
      if (!reduced) {
        m.p += m.speed * (cur.speed + surge * 9) * (1 + chargeEased);
        if (m.p > 1) { motes[i] = newMote(0); continue; }
      }
      var taper = Math.sin(m.p * Math.PI);
      var x = x0 + m.p * span;
      var y = midY + m.spread * 52 * cur.spread * (0.4 + taper * 0.6)
            + Math.sin(m.p * Math.PI * 3 + t * 5) * 14 * cur.amp;

      var tw = reduced ? 1 : (0.55 + Math.sin(t * 9 + m.twinkle) * 0.45);
      var c = m.colour;
      /* The motes are the bridge's energy, so these DO go with the colour -
         a grey bridge with sparks still running along it would look alive. */
      var a = Math.min(1, 0.55 * tw * taper * cur.bloom
            * (0.55 + chargeEased + surge * 1.4) * (1 - drain * 0.92)
            * (0.45 + 0.55 * windowEased));
      if (a <= 0.01) { continue; }

      ctx.globalAlpha = a;
      ctx.strokeStyle = ctx.fillStyle =
        'hsl(' + c.h + ',' + Math.max(0, Math.min(100, c.s * cur.sat)) + '%,' + (c.l + 20) + '%)';

      if (streak > 2) {
        ctx.lineWidth = m.size * (1 + surge);
        ctx.lineCap = 'round';
        ctx.beginPath();
        ctx.moveTo(x - streak * (0.5 + m.speed * 400), y);
        ctx.lineTo(x, y);
        ctx.stroke();
      } else {
        ctx.beginPath();
        ctx.arc(x, y, m.size * (1 + flare), 0, 6.284);
        ctx.fill();
      }
    }
    ctx.globalAlpha = 1;
  }

  /* A bright front sweeping the length of the bridge. */
  function drawShockwave(x0, midY, span, h) {
    var progress = 1 - surge;             /* 0 at the flash, 1 at the far end */
    var frontX = x0 + progress * span * 1.15;
    var reach = h * 0.32 * (0.4 + surge);

    var g = ctx.createRadialGradient(frontX, midY, 0, frontX, midY, reach);
    g.addColorStop(0.00, 'rgba(255,255,255,' + (surge * 0.55) + ')');
    g.addColorStop(0.35, 'rgba(190,225,255,' + (surge * 0.28) + ')');
    g.addColorStop(1.00, 'rgba(140,190,255,0)');
    ctx.fillStyle = g;
    ctx.fillRect(frontX - reach, midY - reach, reach * 2, reach * 2);
  }

  /* ------------------------------------------------------------- input */

  function onPointer(e) {
    pointer.x = (e.clientX / window.innerWidth) * 2 - 1;
    pointer.y = (e.clientY / window.innerHeight) * 2 - 1;
  }

  function onTilt(e) {
    if (e.gamma == null || e.beta == null) { return; }
    pointer.x = Math.max(-1, Math.min(1, e.gamma / 45));
    pointer.y = Math.max(-1, Math.min(1, (e.beta - 45) / 45));
  }

  function debounce(fn, ms) {
    var id = null;
    return function () { clearTimeout(id); id = setTimeout(fn, ms); };
  }

  /* --------------------------------------------------------------- api */

  var api = {
    init: init,

    /**
     * Move the bridge to a named state.
     *
     * Entering 'open' fires the eruption and entering 'sealed' begins the
     * death, so the state and its effect cannot get out of step.
     */
    setState: function (name) {
      var s = STATES[name] || STATES.idle;
      tgt = clone(s);

      /* A fresh code, or none at all - nothing is running out. */
      if (name === 'idle' || name === 'gathering' || name === 'open') {
        windowLevel = 1; windowEased = 1;
      }

      if (name === 'open') {
        surge = 1; flare = 1.4; shock = 0;
        drainAim = 0; darkAim = 0; drain = 0; dark = 0; dyingFor = -1;

      } else if (name === 'sealed') {
        /*
          Start draining now and start the clock. The blackout is NOT set
          here - the frame loop raises it once the grey has been on screen
          for GREY_HOLD seconds. That gap is the whole point: the bridge
          has to be seen dying before it is seen gone.
        */
        surge = 0; flare = 0;
        /* shock is deliberately left alone - a refusal that is also final
           should jolt and THEN die, not have its flinch cut off. */
        drainAim = 1;
        darkAim = 0;
        if (dyingFor < 0) { dyingFor = 0; }

      } else if (name === 'waiting') {
        /* Held, not dying. Dimmed and colourless, but nothing goes out. */
        surge = 0;
        drainAim = 0.3; darkAim = 0; dark = 0; dyingFor = -1;

      } else {
        /*
          Any live state calls off the death. Without this, starting again
          after a blocked payment leaves the bridge dead - nothing else
          would ever reset it. Surge and shock decay on their own.
        */
        drainAim = 0; darkAim = 0; dyingFor = -1;
      }

      if (reduced) { api.render(); }
    },

    /**
     * One refusal - a wrong code, or a finger the authenticator would not
     * accept. Distinct from sealing: this is a bridge that flinches and
     * holds, not one that dies, and the user has attempts left.
     */
    reject: function () {
      shock = 1;
      flare = 0;
      charge = 0;
      /* Call off a death if one had begun, but leave a merely-dimmed
         bridge dimmed - the step-up screen is held, not dying, and a
         failed attempt there should not brighten it back up. */
      if (dyingFor >= 0) { drainAim = 0; darkAim = 0; dyingFor = -1; }
      if (reduced) { api.render(); }
    },

    /**
     * How much life the one-time code has left, 1 down to 0.
     *
     * Drives a wane, not a death: at zero the bridge is at half strength and
     * still lit. Expiry is handled by the caller sealing the bridge, which is
     * a different event and has to look like one.
     */
    setWindow: function (fraction) {
      windowLevel = Math.max(0, Math.min(1, fraction));
      if (reduced) { api.render(); }
    },

    /** 0..1 - how far Hofund is charged. Lifts the bridge as the key is cut. */
    setCharge: function (value) {
      charge = Math.max(0, Math.min(1, value));
      if (reduced) { api.render(); }
    },

    /** A single burst of light, for a digit landing. */
    flare: function (strength) {
      flare = Math.min(1.6, flare + (strength == null ? 0.5 : strength));
      if (reduced) { api.render(); }
    },

    /**
     * Paints one frame immediately, outside the animation loop.
     *
     * Commits the target first: easing happens in the frame loop, and the
     * loop is exactly what is not running when this is called, so without
     * it the forced frame would paint the state being eased away from.
     */
    render: function () {
      if (!ctx) { return; }
      cur = clone(tgt);
      drain = drainAim;
      windowEased = windowLevel;

      /*
        Reduced motion gets the END of the death, not a frozen midpoint.
        The two-phase timing is carried by the frame loop, which is exactly
        what this mode switches off, so a bridge that is dying is simply
        shown dead.
      */
      dark = dyingFor >= 0 ? 1 : darkAim;
      chargeEased = charge;
      pointer.ex = pointer.x;
      pointer.ey = pointer.y;
      resize();
      draw();
    },

    /** Effect envelopes, for verification. */
    debug: function () {
      return { surge: surge, shock: shock,
               window: windowEased, urgency: urgency(), heartbeat: heartbeat(),
               drain: drain, drainAim: drainAim,
               dark: dark, darkAim: darkAim, dyingFor: dyingFor,
               bloom: cur.bloom, sat: cur.sat };
    }
  };

  return api;
})();

if (document.readyState === 'loading') {
  document.addEventListener('DOMContentLoaded', window.Heimdall.bifrost.init);
} else {
  window.Heimdall.bifrost.init();
}
