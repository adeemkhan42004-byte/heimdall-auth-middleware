/* ===================================================================
   Heimdall - WebAuthn enrolment. Vanilla JS, no library.

   Registers a platform authenticator (fingerprint or face) against this
   origin. Runs once per device, well before any payment.
   =================================================================== */

(function () {
  'use strict';

  var $ = function (s) { return document.querySelector(s); };

  var el = {
    brand:       $('[data-brand]'),
    user:        $('[data-user]'),
    rpid:        $('[data-rpid]'),
    registered:  $('[data-registered]'),
    status:      $('[data-status]'),
    button:      $('[data-action="register"]'),
    checkoutBtn: $('[data-action="checkout"]'),
    stepEnroll:  $('[data-step="enroll"]'),
    stepResult:  $('[data-step="result"]'),
    resultIcon:  $('[data-result-icon]'),
    resultTitle: $('[data-result-title]'),
    resultMsg:   $('[data-result-message]'),
    foot:        $('[data-foot]')
  };

  /* One demo account. A real deployment would take this from the merchant's
     own customer session; the merchant frontend is an external system here. */
  var USER_ID = 'demo-user';

  /* -------------------------------------------------------- base64url */

  /*
    WebAuthn speaks ArrayBuffers; JSON does not. Everything crossing the wire
    is base64url - the URL-safe alphabet, unpadded - so it survives JSON and
    query strings without escaping.
  */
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

  /* ------------------------------------------------------------ helpers */

  /* Matches CredentialStore.MAX_PER_USER. The server refuses beyond this; the
     page says so first rather than letting the prompt appear and then fail. */
  var MAX_DEVICES = 5;

  /* Whether this account already holds a credential, which decides whether
     adding one has to be proven with a device already enrolled. */
  var alreadyRegistered = false;

  function describeEnrolled(count) {
    if (!count) { return 'Not registered'; }
    return count === 1 ? '1 device registered' : count + ' devices registered';
  }

  function setStatus(text, kind) {
    el.status.textContent = text || '';
    el.status.classList.remove('is-error', 'is-ok');
    if (kind) { el.status.classList.add('is-' + kind); }
  }

  function busy(on) {
    el.button.classList.toggle('is-busy', on);
    el.button.disabled = on;
  }

  function showResult(ok, title, message) {
    el.resultIcon.className = 'result__icon ' + (ok ? 'is-ok' : 'is-error');
    el.resultIcon.textContent = ok ? '✓' : '✕';
    el.resultTitle.textContent = title;
    el.resultMsg.textContent = message;
    el.stepEnroll.classList.add('is-hidden');
    el.stepResult.classList.remove('is-hidden');
  }

  function postJson(url, body) {
    return fetch(url, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(body)
    }).then(function (res) {
      return res.json().catch(function () { return {}; })
        .then(function (json) { return { status: res.status, body: json }; });
    });
  }

  /* --------------------------------------------------------- capability */

  /*
    Three separate things have to be true, and the failure messages differ
    enough that lumping them together would send someone debugging the wrong
    one. HTTPS is the usual culprit: WebAuthn is refused outright on an
    insecure origin, with localhost the single exemption.
  */
  function checkSupport() {
    if (!window.PublicKeyCredential) {
      return 'This browser does not support WebAuthn.';
    }
    if (!window.isSecureContext) {
      return 'WebAuthn needs HTTPS. Open this page over the secure address.';
    }
    return null;
  }

  function hasPlatformAuthenticator() {
    if (!window.PublicKeyCredential ||
        !window.PublicKeyCredential.isUserVerifyingPlatformAuthenticatorAvailable) {
      return Promise.resolve(false);
    }
    return window.PublicKeyCredential
      .isUserVerifyingPlatformAuthenticatorAvailable()
      .catch(function () { return false; });
  }

  /* ------------------------------------------------------------- flow */

  function loadStatus() {
    el.user.textContent = USER_ID;

    return fetch('/webauthn/status?userId=' + encodeURIComponent(USER_ID))
      .then(function (r) { return r.json(); })
      .then(function (s) {
        el.rpid.textContent = s.rpId;
        alreadyRegistered = s.registered;
        el.registered.textContent = describeEnrolled(s.registeredCount);

        var problem = checkSupport();
        if (problem) {
          setStatus(problem, 'error');
          return;
        }

        return hasPlatformAuthenticator().then(function (available) {
          if (!available) {
            setStatus(
              'No fingerprint or face unlock is set up on this device. ' +
              'Add a screen lock in your device settings, then reload.', 'error');
            return;
          }
          el.button.disabled = false;
          if (s.registeredCount >= MAX_DEVICES) {
            el.button.disabled = true;
            setStatus('This account has the maximum of ' + MAX_DEVICES +
                      ' devices registered.', 'error');
          } else if (s.registered) {
            /* Adds, it does not replace. An account may hold a phone and a
               computer at once, and saying otherwise would talk someone out of
               enrolling a second device they are entitled to. */
            setStatus('This account already has ' + describeEnrolled(s.registeredCount).toLowerCase() +
                      '. You will be asked to confirm with one of them before this device ' +
                      'is added; the others keep working.');
          } else {
            setStatus('');
          }
        });
      })
      .catch(function () {
        setStatus('Could not reach the server.', 'error');
      });
  }

  /*
    Proof of an authenticator already on file, exchanged for a single-use
    ticket. Only needed when the account already has one - the first enrolment
    has nothing to prove possession of.

    This is what stops anyone who can reach the API adding their own
    fingerprint to the account. It deliberately is NOT a one-time code: the
    thief TC03 models already has the code, and if a code could enrol a device
    they would simply enrol their own and walk through the gate.
  */
  function proveExistingDevice() {
    return postJson('/webauthn/reauth/start', { userId: USER_ID })
      .then(function (res) {
        if (res.status !== 200) { throw new Error('reauth start failed'); }
        var o = res.body;

        setStatus('Confirm with a device you have already registered.');

        return navigator.credentials.get({
          publicKey: {
            challenge: b64urlToBytes(o.challenge),
            rpId: o.rpId,
            allowCredentials: (o.credentialIds || []).map(function (id) {
              return { type: 'public-key', id: b64urlToBytes(id) };
            }),
            userVerification: 'required',
            timeout: o.timeoutSeconds * 1000
          }
        }).then(function (assertion) {
          return postJson('/webauthn/reauth/finish', {
            userId: USER_ID,
            challengeId: o.challengeId,
            credentialId: bytesToB64url(assertion.rawId),
            clientDataJSON: bytesToB64url(assertion.response.clientDataJSON),
            authenticatorData: bytesToB64url(assertion.response.authenticatorData),
            signature: bytesToB64url(assertion.response.signature),
            userHandle: assertion.response.userHandle
              ? bytesToB64url(assertion.response.userHandle) : null
          });
        }).then(function (res2) {
          if (res2.status !== 200) {
            throw new Error((res2.body && res2.body.message) || 'not confirmed');
          }
          return res2.body.ticket;
        });
      });
  }

  function register() {
    busy(true);
    setStatus('');

    /* Nothing enrolled yet means nothing to prove; go straight to enrolment. */
    var ticketPromise = alreadyRegistered
      ? proveExistingDevice()
      : Promise.resolve(null);

    ticketPromise
      .then(function (ticket) {
        return postJson('/webauthn/register/start', { userId: USER_ID, ticket: ticket });
      })
      .then(function (res) {
        if (res.status !== 200) {
          throw new Error((res.body && res.body.message) || 'start failed');
        }
        var o = res.body;

        setStatus('Now confirm on this device to add it.');

        return navigator.credentials.create({
          publicKey: {
            challenge: b64urlToBytes(o.challenge),
            rp: { id: o.rpId, name: o.rpName },
            user: {
              id: b64urlToBytes(o.userHandle),
              name: o.userName,
              displayName: o.userName
            },
            /* ES256 first, then RS256. Between them these cover essentially
               every platform authenticator in use. */
            pubKeyCredParams: [
              { type: 'public-key', alg: -7 },
              { type: 'public-key', alg: -257 }
            ],
            timeout: o.timeoutSeconds * 1000,
            authenticatorSelection: {
              /* Platform, not cross-platform: this is the fingerprint sensor
                 built into the phone, not a roaming USB key. */
              authenticatorAttachment: 'platform',
              /* REQUIRED, not preferred. A presence tap is not a biometric,
                 and the claim being made is that a human authorised this. */
              userVerification: 'required',
              residentKey: 'preferred'
            },
            /* Everything already enrolled, so this device declines to register
               twice rather than silently replacing a working credential. */
            excludeCredentials: (o.excludeCredentialIds || []).length
              ? o.excludeCredentialIds.map(function (id) {
                  return { type: 'public-key', id: b64urlToBytes(id) };
                })
              : [],
            attestation: 'none'
          }
        }).then(function (credential) {
          return postJson('/webauthn/register/finish', {
            challengeId: o.challengeId,
            clientDataJSON: bytesToB64url(credential.response.clientDataJSON),
            attestationObject: bytesToB64url(credential.response.attestationObject)
          });
        });
      })
      .then(function (res) {
        busy(false);
        if (res.status !== 200) {
          showResult(false, 'Registration failed',
            (res.body && res.body.message) || 'The device could not be registered.');
          return;
        }
        el.foot.textContent = 'Secured to ' + res.body.rpId;
        showResult(true, 'Device registered',
          'High-value payments on this device can now be confirmed with your fingerprint.');
      })
      .catch(function (e) {
        busy(false);
        /* A user who declines the prompt is not an error to shout about. */
        if (e && (e.name === 'NotAllowedError' || e.name === 'AbortError')) {
          setStatus('Registration was cancelled.', 'error');
          return;
        }
        if (e && e.name === 'InvalidStateError') {
          setStatus('This device is already registered for this account. ' +
                    'Use a different device to add another.', 'error');
          return;
        }
        setStatus('Registration could not be completed. ' +
                  (e && e.name ? '(' + e.name + ')' : ''), 'error');
      });
  }

  el.button.addEventListener('click', register);
  el.checkoutBtn.addEventListener('click', function () { window.location.href = '/'; });

  fetch('/txn/config').then(function (r) { return r.json(); })
    .then(function (cfg) {
      if (cfg.brandName) {
        el.brand.textContent = cfg.brandName;
        document.title = cfg.brandName + ' - register this device';
      }
    })
    .catch(function () {});

  loadStatus();
})();
