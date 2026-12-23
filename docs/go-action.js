// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
(() => {
  'use strict';

  // A disabled counter must never prevent an ordinary click from working.
  if (typeof window.goAction === 'function') return;
  window.goAction = () => {};
  const allowed = () => window.top === window &&
    location.origin === 'https://solnext.app' && location.pathname === '/try.html' &&
    !location.username && !location.password &&
    !navigator.globalPrivacyControl &&
    ![navigator.doNotTrack, navigator.msDoNotTrack, window.doNotTrack]
      .some(value => /^(1|yes|true|on)$/i.test(String(value)));

  if (!allowed() || typeof window.fetch !== 'function') return;
  const sources = ['home', 'repo', 'press', 'discuss', 'share', 'xhs', 'qr', 'direct'];
  const params = new URLSearchParams(location.search).getAll('src');
  const source = params.length === 1 && sources.includes(params[0]) ? params[0] : 'direct';
  const actions = ['copy', 'watch', 'download', 'share', 'group', 'star', 'price'];
  const counted = new Set();

  function count(event) {
    if (counted.has(event) || !allowed()) return;
    counted.add(event);
    try {
      void window.fetch('https://api.solnext.app/go/events/' + source + '/' + event, {
        method: 'POST', credentials: 'omit', referrerPolicy: 'no-referrer',
        mode: 'cors', cache: 'no-store', keepalive: true, redirect: 'error'
      }).catch(() => {});
    } catch { /* No retries, tracking fallback or effect on the requested action. */ }
  }

  function visible() {
    if (document.visibilityState !== 'visible' || document.prerendering) return;
    document.removeEventListener('visibilitychange', visible);
    document.removeEventListener('prerenderingchange', visible);
    count('view');
  }

  window.goAction = action => {
    if (counted.has('view') && actions.includes(action)) count(action);
  };
  document.addEventListener('visibilitychange', visible);
  document.addEventListener('prerenderingchange', visible);
  visible();
})();
