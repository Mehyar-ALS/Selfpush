'use strict';

// The composer: show the chosen file, and check its size before sending so a
// large file is not uploaded only to be refused. The server checks again.
(() => {
  const input = document.getElementById('file');
  if (!input) {
    return;
  }
  const error = document.getElementById(input.dataset.error);
  const chosen = document.getElementById(input.dataset.chosen);
  const max = Number(input.dataset.maxBytes);
  input.addEventListener('change', () => {
    const file = input.files[0];
    const message = file && max && file.size > max
      ? 'This file is too large. Choose a file of at most ' + input.dataset.maxText + '.'
      : '';
    input.setCustomValidity(message);
    error.textContent = message;
    error.hidden = !message;
    chosen.textContent = file ? 'Attached: ' + file.name : '';
    chosen.hidden = !file;
  });

  // Ctrl or Cmd with Enter sends, except while an input method is composing.
  const body = document.getElementById('body');
  body.addEventListener('keydown', (event) => {
    if (event.key === 'Enter' && (event.ctrlKey || event.metaKey) && !event.isComposing) {
      event.preventDefault();
      body.form.requestSubmit();
    }
  });
})();

// Live updates. The server sends a "changed" hint over server-sent events;
// the page then reads itself again and swaps in the new list, so the list is
// only ever rendered by the server.
(() => {
  const live = document.getElementById('live');
  if (!document.getElementById('feed') || !window.EventSource) {
    return;
  }
  let loading = false;
  let again = false;
  let source;

  const stop = (message) => {
    live.textContent = message;
    if (source) source.close();
  };

  const refresh = async () => {
    if (loading) {
      again = true;
      return;
    }
    loading = true;
    try {
      do {
        again = false;
        const response = await fetch(location.pathname + location.search,
          { credentials: 'same-origin', headers: { Accept: 'text/html' } });
        if (response.redirected && new URL(response.url).pathname !== location.pathname) {
          stop('You were signed out. Sign in again to see updates.');
          return;
        }
        if (!response.ok) {
          throw new Error('status ' + response.status);
        }
        const page = new DOMParser().parseFromString(await response.text(), 'text/html');
        const next = page.getElementById('feed');
        if (next) {
          document.getElementById('feed').replaceWith(next);
        }
      } while (again);
      live.textContent = 'Live';
    } catch {
      live.textContent = 'Could not load updates; retrying.';
    } finally {
      loading = false;
    }
  };

  source = new EventSource('/api/v1/live');
  // Each (re)connect reads the list once, for changes made while it was closed.
  source.addEventListener('open', refresh);
  source.addEventListener('changed', refresh);
  source.addEventListener('error', () => {
    live.textContent = source.readyState === EventSource.CLOSED
      ? 'Live updates stopped. Reload the page to see new pushes.'
      : 'Reconnecting…';
  });
})();
