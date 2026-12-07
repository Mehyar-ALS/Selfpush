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

// Search enhances the current server-rendered page. Device and sender filters
// remain server-side and continue to work when JavaScript is unavailable.
(() => {
  const input = document.getElementById('push-search');
  const feed = document.getElementById('feed');
  const live = document.getElementById('live');
  if (!input || !feed) return;

  const apply = () => {
    const currentFeed = document.getElementById('feed');
    if (!currentFeed) return;
    const query = input.value.trim().toLocaleLowerCase();
    let matches = 0;
    for (const day of currentFeed.querySelectorAll('.day')) {
      let dayMatches = 0;
      for (const item of day.querySelectorAll('.push-list > li')) {
        const visible = !query || item.textContent.toLocaleLowerCase().includes(query);
        item.hidden = !visible;
        if (visible) dayMatches++;
      }
      day.hidden = dayMatches === 0;
      matches += dayMatches;
    }
    if (live && query) live.textContent = matches + (matches === 1 ? ' matching push' : ' matching pushes');
    else if (live) live.textContent = '';
  };

  input.addEventListener('input', apply);
  new MutationObserver(apply).observe(document.body, { childList: true, subtree: true });
  apply();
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

  const swapClear = (fresh) => {
    const current = document.querySelector('.clear-history');
    if (current && fresh) {
      current.querySelector('input[name="until"]').value = fresh.querySelector('input[name="until"]').value;
    } else if (current) {
      current.remove();
    } else if (fresh) {
      document.querySelector('search').after(fresh);
    }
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
          const feed = document.getElementById('feed');
          // A Delete confirmation someone has open stays open, with their focus in it.
          const open = feed.querySelector('details[open]')?.closest('li[id]')?.id;
          const focused = feed.contains(document.activeElement);
          feed.replaceWith(next);
          const kept = open && document.getElementById(open)?.querySelector('details');
          if (kept) {
            kept.open = true;
            if (focused) kept.querySelector('summary').focus();
          }
        }
        // Clear history deletes what the page shows, including pushes added just now.
        swapClear(page.querySelector('.clear-history'));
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
