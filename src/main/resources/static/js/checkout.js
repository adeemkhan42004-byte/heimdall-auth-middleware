/* ===================================================================
   Heimdall checkout - vanilla JS, no framework, no build step.

   Three jobs:
     1. drive the order -> code -> result flow
     2. capture the OTP with zero keystrokes where the browser allows it
     3. report honestly how the code was entered, for the auto-fill metric
   =================================================================== */

(function () {
  'use strict';

  var $ = function (sel, root) { return (root || document).querySelector(sel); };

  var el = {
    brand:       $('[data-brand]'),
    stepOrder:   $('[data-step="order"]'),
    stepOtp:     $('[data-step="otp"]'),
    stepResult:  $('[data-step="result"]'),
    payBtn:      $('[data-action="pay"]'),
    verifyBtn:   $('[data-action="verify"]'),
    restartBtn:  $('[data-action="restart"]'),
    form:        $('[data-otp-form]'),
    input:       $('.otp__input'),
    runes:       $('[data-otp-runes]'),
    hofund:      $('[data-hofund]'),
    hofundEdge:  $('[data-hofund-edge]'),
    hofundTip:   $('[data-hofund-tip]'),
    receipt:     $('[data-receipt]'),
    amountInput: $('[data-amount-input]'),
    payAmount:   $('[data-pay-amount]'),
    presets:     $('[data-presets]'),
    otpLength:   $('[data-otp-length]'),
    webotpHint:  $('[data-webotp-hint]'),
    meterBar:    $('[data-meter-bar]'),
    countdown:   $('[data-countdown]'),
    status:      $('[data-status]'),
    stepStepUp:   $('[data-step="stepup"]'),
    stepUpAmount: $('[data-stepup-amount]'),
    stepUpStatus: $('[data-stepup-status]'),
    confirmBtn:   $('[data-action="confirm"]'),
    declineBtn:   $('[data-action="decline"]'),
    resultIcon:  $('[data-result-icon]'),
    resultTitle: $('[data-result-title]'),
    resultMsg:   $('[data-result-message]')
  };

  var state = {
    txnId: null,
    otpLength: 6,
    ttlSeconds: 120,
    deadline: 0,
    ticker: null,
    otpAbort: null,
    submitting: false,
    /* How the code arrived. Assume typed; auto-fill has to prove itself. */
    entryMethod: 'TYPED',
    sawKeystroke: false,
    fingerprint: null,
    stepUpRequired: false,
    /* The demo amount. Editable so routing can be shown live. */
    amount: 1999
  };

  /* The bridge. Guarded, because the page must work if the canvas failed. */
  var bridge = {
    state: function (name) {
      if (window.Heimdall && window.Heimdall.bifrost) {
        window.Heimdall.bifrost.setState(name);
      }
    },
    charge: function (v) {
      if (window.Heimdall && window.Heimdall.bifrost) {
        window.Heimdall.bifrost.setCharge(v);
      }
    },
    reject: function () {
      if (window.Heimdall && window.Heimdall.bifrost) {
        window.Heimdall.bifrost.reject();
      }
    },
    window: function (v) {
      if (window.Heimdall && window.Heimdall.bifrost) {
        window.Heimdall.bifrost.setWindow(v);
      }
    },
    flare: function (v) {
      if (window.Heimdall && window.Heimdall.bifrost) {
        window.Heimdall.bifrost.flare(v);
      }
    }
  };

  /* ------------------------------------------------------------- amount */

  /*
    The amount is chosen here and judged on the server. Nothing on this page
    predicts whether a figure will demand a step-up - that is the decision
    engine's call, and duplicating the rule client-side would mean two places
    to keep in step and a checkout that can contradict the service.
  */
  function readAmount() {
    var digits = (el.amountInput.value || '').replace(/[^0-9]/g, '');
    var value = parseInt(digits, 10);
    if (!value || value < 1) { value = 1; }
    if (value > 9999999) { value = 9999999; }
    return value;
  }

  function groupIndian(n) {
    /* 1,99,999 rather than 199,999 - the grouping this audience reads. */
    var s = String(n);
    if (s.length <= 3) { return s; }
    var last3 = s.slice(-3);
    var rest = s.slice(0, -3).replace(/\B(?=(\d{2})+(?!\d))/g, ',');
    return rest + ',' + last3;
  }

  function setAmount(value, fromInput) {
    state.amount = value;
    if (!fromInput) { el.amountInput.value = groupIndian(value); }
    el.payAmount.textContent = groupIndian(value);
    el.amountInput.style.width = Math.max(4, String(value).length + 2) + 'ch';

    Array.prototype.forEach.call(el.presets.children, function (b) {
      b.classList.toggle('is-on', parseInt(b.dataset.preset, 10) === value);
    });
  }

  /* ------------------------------------------------------------ helpers */

  function show(step) {
    [el.stepOrder, el.stepOtp, el.stepStepUp, el.stepResult].forEach(function (s) {
      s.classList.add('is-hidden');
    });
    step.classList.remove('is-hidden');
  }

  function busy(button, on) {
    button.classList.toggle('is-busy', on);
    button.disabled = on;
  }

  function setStatus(text, kind) {
    el.status.textContent = text || '';
    el.status.classList.remove('is-error', 'is-ok');
    if (kind) { el.status.classList.add('is-' + kind); }
  }

  function postJson(url, body) {
    return fetch(url, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(body)
    }).then(function (res) {
      return res.json()
        .catch(function () { return {}; })
        .then(function (json) { return { status: res.status, body: json }; });
    });
  }

  /* ------------------------------------------------------- otp + hofund */

  function buildBoxes(n) {
    el.runes.style.setProperty('--otp-len', n);
    el.runes.innerHTML = '';
    for (var i = 0; i < n; i++) {
      var rune = document.createElement('div');
      rune.className = 'otp__rune';
      el.runes.appendChild(rune);
    }
    el.input.maxLength = n;
    setHofund(0, n);
  }

  /*
    Hofund charges one segment per digit and ignites only when the key is
    whole. The same fraction drives the bridge, so the background brightens
    as the code completes - the visual and the state stay in step.
  */
  function setHofund(filled, total) {
    var fraction = total > 0 ? filled / total : 0;
    var percent = Math.round(fraction * 100);

    el.hofundEdge.style.width = percent + '%';
    el.hofundTip.style.left = percent + '%';

    el.hofund.classList.toggle('is-charging', filled > 0 && filled < total);
    el.hofund.classList.toggle('is-ignited', filled === total && total > 0);
    el.hofund.classList.remove('is-broken');

    bridge.charge(fraction);
  }

  function breakHofund() {
    el.hofund.classList.remove('is-ignited', 'is-charging');
    el.hofund.classList.add('is-broken');
    bridge.charge(0);
    setTimeout(function () {
      el.hofund.classList.remove('is-broken');
      el.hofundEdge.style.width = '0%';
      el.hofundTip.style.left = '0%';
    }, 460);
  }

  function paintBoxes() {
    var value = el.input.value;
    var runes = el.runes.children;
    var focused = document.activeElement === el.input;

    for (var i = 0; i < runes.length; i++) {
      var digit = value[i] || '';
      var box = runes[i];
      if (box.textContent !== digit) {
        box.textContent = digit;
        box.classList.toggle('is-filled', digit !== '');
      }
      box.classList.toggle('is-active', focused && i === value.length);
    }
    if (value.length !== lastLength) {
      if (value.length > lastLength) { bridge.flare(0.35); }
      lastLength = value.length;
      setHofund(value.length, state.otpLength);
    }
    el.verifyBtn.disabled = value.length !== state.otpLength || state.submitting;
  }

  var lastLength = 0;

  /* --------------------------------------------------------- countdown */

  function startCountdown(seconds) {
    state.deadline = Date.now() + seconds * 1000;
    stopCountdown();
    tick();
    state.ticker = setInterval(tick, 1000);
  }

  function stopCountdown() {
    if (state.ticker) { clearInterval(state.ticker); state.ticker = null; }
  }

  function tick() {
    var left = Math.max(0, Math.round((state.deadline - Date.now()) / 1000));
    var mins = Math.floor(left / 60);
    var secs = left % 60;
    el.countdown.textContent = mins + ':' + (secs < 10 ? '0' : '') + secs;
    var fraction = state.ttlSeconds > 0 ? left / state.ttlSeconds : 0;
    el.meterBar.style.transform = 'scaleX(' + fraction + ')';
    el.meterBar.classList.toggle('is-low', left <= 30);

    /* The bridge runs down with the clock, and beats out the last seconds. */
    bridge.window(fraction);

    if (left === 0) {
      /*
        Expiry is a terminal outcome, so it goes to the result screen like
        every other one. Previously it disabled the button and told the
        customer to start again without giving them anything to press, and
        the bridge kept beating out a clock that had already finished.

        This is the same place the server's 410 lands, so a code that runs
        out on this page and one that is refused as expired by the service
        now look identical - which they should, because they are.
      */
      stopCountdown();
      showResult(false, 'Code expired', 'That code is no longer valid.');
    }
  }

  /* ------------------------------------------------------------ webotp */

  /*
    WebOTP: Android/Chrome hands the code straight over when the SMS ends with
    the origin-bound suffix "@<domain> #<code>". Feature-detected and failing
    silently, because iOS Safari has no WebOTP API at all - there, the
    autocomplete="one-time-code" attribute does the same job through the
    keyboard's suggestion strip. That is documented behaviour, not a defect.
  */
  function listenForOtp() {
    if (!('OTPCredential' in window)) { return; }
    if (!window.isSecureContext) { return; }   /* the API is HTTPS-only */

    el.webotpHint.hidden = false;
    state.otpAbort = new AbortController();

    navigator.credentials.get({
      otp: { transport: ['sms'] },
      signal: state.otpAbort.signal
    }).then(function (otp) {
      if (!otp || !otp.code) { return; }
      el.input.value = otp.code.slice(0, state.otpLength);
      markAutofilled('WEBOTP');
      paintBoxes();
      submitCode();
    }).catch(function () {
      /* Aborted, dismissed, or unsupported. Typing still works. */
      el.webotpHint.hidden = true;
    });
  }

  function abortWebOtp() {
    if (state.otpAbort) {
      state.otpAbort.abort();
      state.otpAbort = null;
    }
    el.webotpHint.hidden = true;
  }

  function markAutofilled(method) {
    state.entryMethod = method;
    el.runes.classList.add('is-autofilled');
    el.webotpHint.hidden = true;
    setStatus(
      method === 'WEBOTP'
        ? 'Code received automatically. Verifying...'
        : 'Code filled from your keyboard suggestion. Verifying...',
      'ok');
  }

  /* -------------------------------------------------------------- flow */

  function loadConfig() {
    return fetch('/txn/config')
      .then(function (r) { return r.json(); })
      .then(function (cfg) {
        if (cfg.brandName) {
          el.brand.textContent = cfg.brandName;
          document.title = cfg.brandName + ' - secure checkout';
        }
        state.otpLength = cfg.otpLength || 6;
        /* Optional: the page may not display the digit count in words. */
        if (el.otpLength) { el.otpLength.textContent = state.otpLength; }
        buildBoxes(state.otpLength);
      })
      .catch(function () { buildBoxes(state.otpLength); });
  }

  function initiate() {
    busy(el.payBtn, true);
    bridge.state('gathering');

    /*
      The fingerprint is collected per transaction rather than cached, so a bot
      that swaps signals between attempts is seen swapping them. Collection is
      a few milliseconds of synchronous DOM work plus one hash.
    */
    signalsReady().then(function (signals) {
      return postJson('/txn/initiate', {
        merchantId: 'merchant-001',
        deviceSignals: signals,
        amount: state.amount,
        timestamp: new Date().toISOString()
      });
    }).then(function (res) {
      busy(el.payBtn, false);

      if (res.status !== 200) {
        bridge.state('idle');
        showResult(false, 'Could not start payment',
          res.status === 502
            ? 'We could not send your code. Please try again shortly.'
            : 'The payment could not be started. Please try again.');
        return;
      }

      state.txnId = res.body.txnId;
      state.stepUpRequired = !!res.body.stepUpRequired;
      state.ttlSeconds = res.body.expiresInSeconds || 120;
      state.otpLength = res.body.otpLength || state.otpLength;

      buildBoxes(state.otpLength);
      resetEntryTracking();
      show(el.stepOtp);
      setStatus('');
      lastLength = 0;
      setHofund(0, state.otpLength);
      bridge.state('charging');
      startCountdown(state.ttlSeconds);
      listenForOtp();

      /* Focus opens the keyboard, which is where the iOS suggestion appears. */
      el.input.focus();
      paintBoxes();
    }).catch(function () {
      busy(el.payBtn, false);
      bridge.state('idle');
      showResult(false, 'Could not start payment',
        'We could not reach the payment service.');
    });
  }

  function submitCode() {
    if (state.submitting) { return; }
    if (el.input.value.length !== state.otpLength) { return; }

    state.submitting = true;
    busy(el.verifyBtn, true);
    bridge.state('verifying');
    abortWebOtp();

    postJson('/txn/verify-otp', {
      txnId: state.txnId,
      code: el.input.value,
      entryMethod: state.entryMethod
    }).then(function (res) {
      state.submitting = false;
      busy(el.verifyBtn, false);
      handleVerdict(res.status, res.body);
    }).catch(function () {
      state.submitting = false;
      busy(el.verifyBtn, false);
      setStatus('Network problem. Please try again.', 'error');
    });
  }

  function handleVerdict(status, body) {
    if (status === 200) {
      stopCountdown();
      showResult(true, 'Payment confirmed',
        (body && body.message) || 'Your payment has been authorised.',
        body && body.reference);
      return;
    }

    /*
      401 STEP_UP_REQUIRED is NOT a wrong code. The code was correct and the
      payment is still unauthorised - which is exactly TC03. Checked before the
      generic 401 branch, because both share a status.
    */
    if (status === 401 && body && body.status === 'STEP_UP_REQUIRED') {
      stopCountdown();
      // The key turned, and the gate still holds. This is TC03 made visible:
      // the bridge waits rather than opening.
      bridge.state('waiting');
      el.stepUpAmount.innerHTML =
        '₹' + groupIndian(state.amount) + '<span class="order__paise">.00</span>';
      show(el.stepStepUp);
      el.stepUpStatus.textContent = '';
      return;
    }

    if (status === 401) {
      breakHofund();
      // The bridge flinches before it settles - a refusal the user can see
      // without reading anything. Ordered so the jolt is not cleared by the
      // state change that follows it.
      bridge.state('charging');
      bridge.reject();
      shakeBoxes();
      setStatus(body.message || 'Incorrect code.', 'error');
      el.input.value = '';
      el.runes.classList.remove('is-autofilled');
      /* A retry is typed by definition - the auto-fill chance has passed. */
      state.entryMethod = 'TYPED';
      paintBoxes();
      el.input.focus();
      return;
    }

    stopCountdown();
    if (status === 423) {
      showResult(false, 'Too many attempts',
        body.message || 'Too many incorrect attempts.');
    } else if (status === 410) {
      showResult(false, 'Code expired',
        body.message || 'That code is no longer valid.');
    } else {
      showResult(false, 'Payment blocked',
        body.message || 'We could not verify that code.');
    }
  }

  function showResult(ok, title, message, reference) {
    stopCountdown();
    abortWebOtp();

    // The bridge either opens or dies. Nothing in between.
    if (ok) {
      bridge.state('open');
      bridge.flare(1.2);
    } else {
      // Flinch first, then begin the death - reject() before the state, so
      // the jolt is already running when the drain starts.
      bridge.reject();
      bridge.state('sealed');
      bridge.charge(0);
    }

    el.resultIcon.className = 'verdict ' + (ok ? 'is-open' : 'is-sealed');
    el.resultIcon.textContent = ok ? '✓' : '✕';
    el.resultTitle.textContent = title;
    el.resultMsg.textContent = message;

    if (reference) {
      el.receipt.textContent = reference;
      el.receipt.hidden = false;
    } else {
      el.receipt.hidden = true;
    }
    show(el.stepResult);
  }

  function shakeBoxes() {
    el.runes.classList.remove('is-wrong');
    void el.runes.offsetWidth;             /* restart the animation */
    el.runes.classList.add('is-wrong');
    setTimeout(function () { el.runes.classList.remove('is-wrong'); }, 450);
  }

  /* ----------------------------------------------------------- step-up */

  /*
    WebAuthn assertion. The challenge comes back bound to this transaction, so
    the signature authorises this payment and no other.
  */
  function confirmWithBiometric() {
    busy(el.confirmBtn, true);
    el.stepUpStatus.textContent = '';
    el.stepUpStatus.classList.remove('is-error');

    postJson('/webauthn/assert/start', { txnId: state.txnId })
      .then(function (res) {
        if (res.status !== 200) { throw new Error('start failed'); }
        var o = res.body;

        return navigator.credentials.get({
          publicKey: {
            challenge: b64urlToBytes(o.challenge),
            rpId: o.rpId,
            /* Every device enrolled on this account. The browser offers whichever
               one is actually present - phone or computer - and tells us which it
               used, so a customer is never refused for holding the wrong one. */
            allowCredentials: (o.credentialIds || []).map(function (id) {
              return { type: 'public-key', id: b64urlToBytes(id) };
            }),
            /* Required, not preferred: the assertion must prove a human was
               verified, not merely that the device was touched. */
            userVerification: 'required',
            timeout: o.timeoutSeconds * 1000
          }
        }).then(function (assertion) {
          return postJson('/webauthn/assert/finish', {
            txnId: state.txnId,
            challengeId: o.challengeId,
            credentialId: bytesToB64url(assertion.rawId),
            clientDataJSON: bytesToB64url(assertion.response.clientDataJSON),
            authenticatorData: bytesToB64url(assertion.response.authenticatorData),
            signature: bytesToB64url(assertion.response.signature),
            userHandle: assertion.response.userHandle
              ? bytesToB64url(assertion.response.userHandle) : null
          });
        });
      })
      .then(function (res) {
        busy(el.confirmBtn, false);
        if (res.status === 200) {
          showResult(true, 'Payment confirmed',
            (res.body && res.body.message) || 'Your payment has been authorised.',
            res.body && res.body.reference);
        } else {
          showResult(false, 'Payment blocked',
            (res.body && res.body.message) ||
            'Biometric confirmation failed. This payment was not authorised.');
        }
      })
      .catch(function (e) {
        busy(el.confirmBtn, false);
        /* Declining the prompt is a refusal, and a refusal blocks the payment. */
        if (e && (e.name === 'NotAllowedError' || e.name === 'AbortError')) {
          showResult(false, 'Payment blocked',
            'Biometric confirmation was not provided, so this payment was not authorised.');
          return;
        }
        // Recoverable: the payment is not blocked and the screen stays put,
        // so the bridge flinches rather than dying.
        bridge.reject();
        el.stepUpStatus.textContent =
          'Confirmation could not be completed. ' + (e && e.name ? '(' + e.name + ')' : '');
        el.stepUpStatus.classList.add('is-error');
      });
  }

  /* TC03 by hand: the customer simply refuses. */
  function declineStepUp() {
    showResult(false, 'Payment blocked',
      'Biometric confirmation was not provided, so this payment was not authorised. ' +
      'Your one-time code was correct, but it is not sufficient on its own for this payment.');
  }

  function b64urlToBytes(value) {
    var padded = value.replace(/-/g, '+').replace(/_/g, '/');
    while (padded.length % 4) { padded += '='; }
    var raw = atob(padded);
    var bytes = new Uint8Array(raw.length);
    for (var i = 0; i < raw.length; i++) { bytes[i] = raw.charCodeAt(i); }
    return bytes;
  }

  function bytesToB64url(buffer) {
    var bytes = new Uint8Array(buffer);
    var s = '';
    for (var i = 0; i < bytes.length; i++) { s += String.fromCharCode(bytes[i]); }
    return btoa(s).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
  }

  /* ------------------------------------------------- entry-method truth */

  /*
    The 90% figure is only worth having if it is honest, so auto-fill has to
    prove itself rather than be assumed:
      - any digit keystroke marks the entry TYPED, permanently
      - a value that jumps straight to full length with no keystroke behind it
        is the browser filling the field
      - WebOTP sets the flag itself, since it is unambiguous
  */
  function resetEntryTracking() {
    state.entryMethod = 'TYPED';
    state.sawKeystroke = false;
    el.runes.classList.remove('is-autofilled', 'is-wrong');
    el.input.value = '';
  }

  el.input.addEventListener('keydown', function (e) {
    if (e.key && e.key.length === 1) { state.sawKeystroke = true; }
  });

  el.input.addEventListener('input', function () {
    var before = el.input.value;
    var cleaned = before.replace(/\D/g, '').slice(0, state.otpLength);
    if (cleaned !== before) { el.input.value = cleaned; }

    if (!state.sawKeystroke && cleaned.length === state.otpLength) {
      /* Full code, no keystrokes: the browser filled it. */
      markAutofilled('AUTOCOMPLETE');
      paintBoxes();
      submitCode();
      return;
    }

    paintBoxes();

    /* Auto-submit the moment the code is complete - no button press needed. */
    if (cleaned.length === state.otpLength) {
      submitCode();
    }
  });

  el.input.addEventListener('focus', paintBoxes);
  el.input.addEventListener('blur', paintBoxes);
  el.runes.addEventListener('click', function () { el.input.focus(); });

  /* --------------------------------------------------- device signals */

  /*
    Real signals from fingerprint.js: canvas hash, WebGL vendor/renderer, font
    enumeration and stable platform facts, hashed to one id. If the collector
    is unavailable for any reason the transaction still proceeds with the
    coarse signals below - failing the payment because a probe was blocked
    would be worse than scoring it with less to go on.
  */
  function signalsReady() {
    if (!window.Heimdall || !window.Heimdall.fingerprint) {
      return Promise.resolve(coarseSignals());
    }
    return window.Heimdall.fingerprint.collect()
      .then(function (signals) {
        signals.ua = navigator.userAgent.slice(0, 160);
        state.fingerprint = signals.fingerprint;
        return signals;
      })
      .catch(function () { return coarseSignals(); });
  }

  function coarseSignals() {
    return {
      fingerprint: '',
      ua: navigator.userAgent.slice(0, 160),
      lang: navigator.language || '',
      tz: (Intl.DateTimeFormat().resolvedOptions().timeZone || ''),
      screen: window.screen.width + 'x' + window.screen.height,
      dpr: String(window.devicePixelRatio || 1)
    };
  }

  /* --------------------------------------------------------- wiring up */

  el.amountInput.addEventListener('input', function () {
    setAmount(readAmount(), true);
  });
  el.amountInput.addEventListener('blur', function () { setAmount(readAmount(), false); });
  el.amountInput.addEventListener('focus', function () { el.amountInput.select(); });

  el.presets.addEventListener('click', function (e) {
    var b = e.target.closest('[data-preset]');
    if (b) { setAmount(parseInt(b.dataset.preset, 10), false); }
  });

  el.payBtn.addEventListener('click', initiate);
  el.confirmBtn.addEventListener('click', confirmWithBiometric);
  el.declineBtn.addEventListener('click', declineStepUp);

  el.form.addEventListener('submit', function (e) {
    e.preventDefault();
    submitCode();
  });

  el.restartBtn.addEventListener('click', function () {
    state.txnId = null;
    resetEntryTracking();
    setStatus('');
    lastLength = 0;
    setHofund(0, state.otpLength);
    bridge.state('idle');
    show(el.stepOrder);
  });

  /* Stop listening if the page is hidden; a stale listener wastes the credential. */
  document.addEventListener('visibilitychange', function () {
    if (document.hidden) { abortWebOtp(); }
  });

  setAmount(state.amount, false);
  loadConfig();
})();
