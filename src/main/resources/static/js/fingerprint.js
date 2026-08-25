/* ===================================================================
   Heimdall - browser/device fingerprint collector.

   Produces one stable id per browser-on-a-machine, plus the raw signals
   behind it. The id is what makes distributed low-and-slow carding visible
   at P8: one fingerprint appearing across many IPs at a low per-IP rate is
   invisible to rate limiting, but obvious here.

   Design rules, because a fingerprint that drifts is worse than none:
     - only signals that survive a reload, a new tab and a restart
     - nothing time-based, nothing random, nothing network-dependent
     - every probe wrapped: a blocked or missing API contributes a constant,
       so a hardened browser still gets a usable, stable id
   =================================================================== */

window.Heimdall = window.Heimdall || {};

window.Heimdall.fingerprint = (function () {
  'use strict';

  var UNAVAILABLE = 'na';

  /* ------------------------------------------------------------ canvas */

  /*
    The same drawing commands rasterise slightly differently depending on GPU,
    driver, font stack and anti-aliasing. Text with an emoji and a couple of
    curved fills exercises all of those, which is why this is the strongest
    single signal available without permissions.
  */
  function canvasHash() {
    try {
      var c = document.createElement('canvas');
      c.width = 280;
      c.height = 60;
      var ctx = c.getContext('2d');
      if (!ctx) { return UNAVAILABLE; }

      ctx.textBaseline = 'top';
      ctx.font = '14px "Arial"';
      ctx.fillStyle = '#f60';
      ctx.fillRect(0, 0, 90, 30);

      ctx.fillStyle = '#069';
      ctx.fillText('Heimdall ⛨ checkout 0123', 2, 15);

      ctx.fillStyle = 'rgba(102, 204, 0, 0.7)';
      ctx.fillText('Heimdall ⛨ checkout 0123', 4, 21);

      ctx.globalCompositeOperation = 'multiply';
      ['#f2f', '#2ff', '#ff2'].forEach(function (colour, i) {
        ctx.fillStyle = colour;
        ctx.beginPath();
        ctx.arc(40 + i * 40, 40, 20, 0, Math.PI * 2, true);
        ctx.closePath();
        ctx.fill();
      });

      return c.toDataURL();
    } catch (e) {
      return UNAVAILABLE;
    }
  }

  /* ------------------------------------------------------------- webgl */

  /*
    Vendor and renderer name the actual GPU, e.g. "ANGLE (NVIDIA GeForce...)".
    Coarse on its own - many machines share a GPU - but it separates device
    classes cheaply and is very stable.
  */
  function webglSignals() {
    try {
      var c = document.createElement('canvas');
      var gl = c.getContext('webgl') || c.getContext('experimental-webgl');
      if (!gl) { return { vendor: UNAVAILABLE, renderer: UNAVAILABLE }; }

      var dbg = gl.getExtension('WEBGL_debug_renderer_info');
      return {
        vendor: dbg ? String(gl.getParameter(dbg.UNMASKED_VENDOR_WEBGL)) : String(gl.getParameter(gl.VENDOR)),
        renderer: dbg ? String(gl.getParameter(dbg.UNMASKED_RENDERER_WEBGL)) : String(gl.getParameter(gl.RENDERER))
      };
    } catch (e) {
      return { vendor: UNAVAILABLE, renderer: UNAVAILABLE };
    }
  }

  /* ------------------------------------------------------------- fonts */

  /*
    There is no API to list installed fonts, so each candidate is measured
    against three base families. If the width differs from every base, the
    font resolved - it is installed. The installed subset varies a lot between
    machines and barely at all on one machine.
  */
  var BASE_FONTS = ['monospace', 'sans-serif', 'serif'];

  var CANDIDATE_FONTS = [
    'Arial', 'Arial Black', 'Calibri', 'Cambria', 'Candara', 'Comic Sans MS',
    'Consolas', 'Courier New', 'Franklin Gothic Medium', 'Gabriola', 'Georgia',
    'Impact', 'Lucida Console', 'Lucida Sans Unicode', 'Malgun Gothic',
    'Microsoft Sans Serif', 'Nirmala UI', 'Palatino Linotype', 'Segoe Print',
    'Segoe Script', 'Segoe UI', 'Sylfaen', 'Tahoma', 'Times New Roman',
    'Trebuchet MS', 'Verdana', 'Webdings', 'Wingdings',
    'Helvetica', 'Helvetica Neue', 'Menlo', 'Monaco', 'Optima', 'Roboto',
    'Noto Sans', 'Ubuntu', 'DejaVu Sans', 'Liberation Sans'
  ];

  function detectFonts() {
    try {
      var probe = 'mmmmmmmmmmlli⛨WW@';
      var size = '72px';

      var span = document.createElement('span');
      span.style.position = 'absolute';
      span.style.left = '-9999px';
      span.style.top = '-9999px';
      span.style.fontSize = size;
      span.style.lineHeight = 'normal';
      span.style.visibility = 'hidden';
      span.textContent = probe;
      document.body.appendChild(span);

      var baseline = {};
      BASE_FONTS.forEach(function (base) {
        span.style.fontFamily = base;
        baseline[base] = { w: span.offsetWidth, h: span.offsetHeight };
      });

      var found = [];
      CANDIDATE_FONTS.forEach(function (font) {
        var resolved = BASE_FONTS.some(function (base) {
          span.style.fontFamily = '"' + font + '",' + base;
          return span.offsetWidth !== baseline[base].w
              || span.offsetHeight !== baseline[base].h;
        });
        if (resolved) { found.push(font); }
      });

      document.body.removeChild(span);
      return found;
    } catch (e) {
      return [];
    }
  }

  /* ------------------------------------------------------ stable extras */

  function platformSignals() {
    var nav = window.navigator || {};
    var scr = window.screen || {};
    var tz = UNAVAILABLE;
    try { tz = Intl.DateTimeFormat().resolvedOptions().timeZone || UNAVAILABLE; } catch (e) {}

    return {
      /*
        Screen geometry, not window geometry - resizing a window must not change
        the id. colorDepth is deliberately NOT part of this: Chrome reports 24 or
        32 for the same display across reloads, which alone was enough to make the
        whole fingerprint drift. Measured, not assumed.
      */
      screen: (scr.width > 0 && scr.height > 0)
        ? [scr.width, scr.height].join('x')
        /* Some embedded webviews report 0x0. Treating that as a distinct value
           would give every such device a different id on every load. */
        : UNAVAILABLE,
      tz: tz,
      lang: String(nav.language || UNAVAILABLE),
      langs: (nav.languages || []).join(','),
      platform: String(nav.platform || UNAVAILABLE),
      cores: String(nav.hardwareConcurrency || UNAVAILABLE),
      memory: String(nav.deviceMemory || UNAVAILABLE),
      touch: String(nav.maxTouchPoints || 0),
      /* A bot driving a headless browser usually leaves this true. */
      webdriver: String(nav.webdriver === true)
    };
  }

  /*
    Reported to the server but NEVER hashed into the id. Both of these change
    under ordinary use - devicePixelRatio moves when the reader zooms or drags
    the window to a second monitor, and colorDepth is simply unreliable - so
    including them would break correlation for innocent users while doing
    nothing to stop a bot. The shield can still read them as weak signals.
  */
  function volatileSignals() {
    var scr = window.screen || {};
    return {
      dpr: String(window.devicePixelRatio || 1),
      colorDepth: String(scr.colorDepth || 0)
    };
  }

  /* -------------------------------------------------------------- hash */

  function toHex(buffer) {
    var bytes = new Uint8Array(buffer);
    var out = '';
    for (var i = 0; i < bytes.length; i++) {
      out += bytes[i].toString(16).padStart(2, '0');
    }
    return out;
  }

  /* Fallback for insecure origins, where crypto.subtle is unavailable. */
  function fnv1a(str) {
    var h = 0x811c9dc5;
    for (var i = 0; i < str.length; i++) {
      h ^= str.charCodeAt(i);
      h = (h + ((h << 1) + (h << 4) + (h << 7) + (h << 8) + (h << 24))) >>> 0;
    }
    return ('00000000' + h.toString(16)).slice(-8).repeat(4);
  }

  function digest(str) {
    if (window.crypto && window.crypto.subtle && window.isSecureContext) {
      return window.crypto.subtle
        .digest('SHA-256', new TextEncoder().encode(str))
        .then(toHex)
        .catch(function () { return fnv1a(str); });
    }
    return Promise.resolve(fnv1a(str));
  }

  /* -------------------------------------------------------------- api */

  /**
   * Collects the signals and resolves to
   * { id, canvas, webglVendor, webglRenderer, fonts, fontCount, ... }.
   *
   * The map is flat and all-string so it drops straight into
   * TransactionRequest.deviceSignals without a schema change.
   */
  function collect() {
    var webgl = webglSignals();
    var fonts = detectFonts();
    var extras = platformSignals();
    var volatile_ = volatileSignals();
    var canvas = canvasHash();

    /* Only these contribute to the id. */
    var signals = {
      canvas: canvas,
      webglVendor: webgl.vendor,
      webglRenderer: webgl.renderer,
      fonts: fonts.join(',')
    };
    Object.keys(extras).forEach(function (k) { signals[k] = extras[k]; });

    /* Sorted, so key order can never change the id. */
    var material = Object.keys(signals).sort().map(function (k) {
      return k + '=' + signals[k];
    }).join('|');

    return digest(material).then(function (id) {
      /* The raw canvas data URL is large and not useful server-side - the
         shield scores the hash, not the picture. Send a digest of it instead. */
      return digest(canvas).then(function (canvasId) {
        var out = {
          fingerprint: id,
          canvas: canvasId.slice(0, 32),
          webglVendor: signals.webglVendor.slice(0, 96),
          webglRenderer: signals.webglRenderer.slice(0, 96),
          fontCount: String(fonts.length),
          fonts: fonts.join(',').slice(0, 480)
        };
        Object.keys(extras).forEach(function (k) { out[k] = extras[k]; });
        Object.keys(volatile_).forEach(function (k) { out[k] = volatile_[k]; });
        return out;
      });
    });
  }

  return { collect: collect };
})();
