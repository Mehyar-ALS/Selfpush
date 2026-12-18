'use strict';

// Enhancements for the Pushes page. Every form here also works without this
// script: sending and deleting then reload the page, and the delete button
// opens a confirmation instead of offering Undo. The list itself is only ever
// rendered by the server; this script swaps in fresh copies of it.
(() => {
  const form = document.getElementById('composer');
  const body = document.getElementById('body');
  const titleInput = document.getElementById('title');
  const fileInput = document.getElementById('file');
  const search = document.getElementById('push-search');
  const live = document.getElementById('live');
  const announcer = document.getElementById('announce');
  if (!form || !body || !document.getElementById('feed')) {
    return;
  }

  const calm = matchMedia('(prefers-reduced-motion: reduce)');
  const feedChanged = [];

  // Says something to screen readers through the page's status region.
  const announce = (text) => {
    if (!announcer) return;
    announcer.textContent = '';
    setTimeout(() => { announcer.textContent = text; }, 50);
  };

  const closeIcon = () => {
    const svg = document.createElementNS('http://www.w3.org/2000/svg', 'svg');
    svg.setAttribute('class', 'icon');
    svg.setAttribute('viewBox', '0 0 960 960');
    svg.setAttribute('aria-hidden', 'true');
    const path = document.createElementNS('http://www.w3.org/2000/svg', 'path');
    path.setAttribute('d', 'M256,760L200,704L424,480L200,256L256,200L480,424L704,200L760,256L536,480L760,704L704,760L480,536L256,760Z');
    svg.append(path);
    return svg;
  };

  // ---------------------------------------------------------------------------
  // Swapping in a fresh list. Live updates, sending and deleting all end here.

  const pending = new Map();  // Deletions that can still be undone, by row id.
  const gone = new Set();     // Rows deleted on the server, kept out of late copies.
  let sendingRow = null;      // The placeholder for a push on its way.

  const scroller = () => {
    const content = document.getElementById('content');
    return content && content.scrollHeight > content.clientHeight ? content : document.scrollingElement;
  };

  // The first row still in view and its distance from the top, so a push added
  // above it does not move what is being read.
  const anchorOf = (feed) => {
    const box = scroller();
    if (!box || box.scrollTop === 0) return null;
    const top = box === document.scrollingElement ? 0 : box.getBoundingClientRect().top;
    for (const li of feed.querySelectorAll('.push-list > li[id]')) {
      const rect = li.getBoundingClientRect();
      if (rect.bottom > top) return { id: li.id, offset: rect.top, box };
    }
    return null;
  };

  const focusPath = (feed) => {
    const active = document.activeElement;
    const li = feed.contains(active) ? active.closest('li[id]') : null;
    if (!li) return null;
    const all = [...li.querySelectorAll('a[href], button, summary, input, select, textarea')];
    return { id: li.id, index: all.indexOf(active) };
  };

  const swapFeed = (page) => {
    const next = page.getElementById('feed');
    const feed = document.getElementById('feed');
    if (!next || !feed) return;

    const known = new Set([...feed.querySelectorAll('.push-list > li[id]')].map((li) => li.id));
    let skipFirst = Boolean(sendingRow?.isConnected);
    for (const li of next.querySelectorAll('.push-list > li[id]')) {
      if (gone.has(li.id)) {
        li.remove();
      } else if (!known.has(li.id)) {
        // The push that replaces the "Sending" placeholder takes its place quietly.
        if (skipFirst) skipFirst = false;
        else li.classList.add('arriving');
      }
    }
    for (const day of next.querySelectorAll('.day')) {
      if (!day.querySelector('.push-list > li')) day.remove();
    }

    const open = [...feed.querySelectorAll('li[id] details[open]')]
      .map((d) => [d.closest('li[id]').id, d.className]);
    const focus = focusPath(feed);
    const anchor = anchorOf(feed);

    feed.replaceWith(next);

    for (const [id, entry] of pending) {
      const li = document.getElementById(id);
      if (!li) continue;
      showUndo(li, entry);
      // The new row has not seen the pointer arrive, so a paused time resumes
      // unless the row really is pointed at or focused.
      requestAnimationFrame(() => {
        const row = li.querySelector('.undo-row');
        if (row && !row.matches(':hover') && !row.contains(document.activeElement)) run(id);
      });
    }
    for (const [id, className] of open) {
      const details = document.getElementById(id)?.getElementsByClassName(className.split(' ')[0])[0];
      if (details && details.className === className) details.open = true;
    }
    if (focus) {
      const li = document.getElementById(focus.id);
      const all = li ? [...li.querySelectorAll('a[href], button, summary, input, select, textarea')] : [];
      all[focus.index]?.focus({ preventScroll: true });
    }
    if (anchor) {
      const li = document.getElementById(anchor.id);
      if (li) anchor.box.scrollTop += li.getBoundingClientRect().top - anchor.offset;
    }
    if (sendingRow && !sendingRow.isConnected) placeSendingRow();

    // Clear history deletes what the page shows, including pushes added just now.
    const current = document.querySelector('.clear-history');
    const fresh = page.querySelector('.clear-history');
    if (current && fresh) {
      current.querySelector('input[name="until"]').value = fresh.querySelector('input[name="until"]').value;
    } else if (current) {
      current.remove();
    } else if (fresh) {
      document.querySelector('.page-head')?.append(fresh);
    }

    for (const hook of feedChanged) hook();
  };

  // ---------------------------------------------------------------------------
  // Times: "Just now" and "5 minutes ago" within the hour, then the local clock.

  const english = navigator.languages?.find((tag) => /^en\b/i.test(tag)) ?? 'en';
  const relative = new Intl.RelativeTimeFormat(english, { numeric: 'auto' });
  const clock = new Intl.DateTimeFormat(english, { timeStyle: 'short' });
  const full = new Intl.DateTimeFormat(english, { dateStyle: 'medium', timeStyle: 'short' });

  const updateTimes = () => {
    const now = Date.now();
    for (const time of document.querySelectorAll('#feed time[datetime]')) {
      const at = Date.parse(time.dateTime);
      if (Number.isNaN(at)) continue;
      const seconds = (now - at) / 1000;
      let text;
      if (seconds < 45) text = 'Just now';
      else if (seconds < 3600) text = relative.format(-Math.max(1, Math.round(seconds / 60)), 'minute');
      else text = clock.format(at);
      if (time.textContent !== text) time.textContent = text;
      time.title = full.format(at);
    }
  };
  feedChanged.push(updateTimes);
  updateTimes();
  setInterval(updateTimes, 30_000);
  document.addEventListener('visibilitychange', () => {
    if (document.visibilityState === 'visible') updateTimes();
  });

  // ---------------------------------------------------------------------------
  // Search hides the pushes on this page that don't match. The device and sender
  // filters stay on the server and work without JavaScript.

  const noResults = document.getElementById('no-results');
  const applySearch = () => {
    if (!search) return;
    const feed = document.getElementById('feed');
    const query = search.value.trim().toLocaleLowerCase();
    let matches = 0;
    for (const day of feed.querySelectorAll('.day')) {
      let dayMatches = 0;
      for (const item of day.querySelectorAll('.push-list > li')) {
        const visible = !query || item.textContent.toLocaleLowerCase().includes(query);
        item.hidden = !visible;
        if (visible) dayMatches++;
      }
      day.hidden = dayMatches === 0;
      matches += dayMatches;
    }
    if (noResults) noResults.hidden = !query || matches > 0 || !feed.querySelector('.day');
    return query ? matches : null;
  };
  if (search) {
    document.getElementById('clear-search')?.addEventListener('click', () => {
      search.value = '';
      applySearch();
      search.focus();
    });
    search.addEventListener('input', () => {
      const matches = applySearch();
      if (matches !== null) announce(matches + (matches === 1 ? ' matching push' : ' matching pushes'));
    });
    feedChanged.push(applySearch);
    applySearch();
  }

  // ---------------------------------------------------------------------------
  // Deleting: the push gives way to an Undo row at once, and the server deletes
  // it a few seconds later, or as soon as the page is left.

  const UNDO_MS = 5000;

  const restore = (li) => {
    if (!li) return;
    li.querySelector('.undo-row')?.remove();
    const article = li.querySelector('article');
    if (article) article.hidden = false;
  };

  const run = (id) => {
    const entry = pending.get(id);
    if (!entry || entry.timer) return;
    entry.since = performance.now();
    entry.timer = setTimeout(() => commit(id), entry.remaining);
  };

  // The time to undo stands still while the row is pointed at or has focus.
  const pause = (id) => {
    const entry = pending.get(id);
    if (!entry?.timer) return;
    clearTimeout(entry.timer);
    entry.timer = 0;
    entry.remaining = Math.max(1500, entry.remaining - (performance.now() - entry.since));
  };

  const undo = (id) => {
    const entry = pending.get(id);
    if (!entry) return;
    clearTimeout(entry.timer);
    pending.delete(id);
    const li = document.getElementById(id);
    const hadFocus = li?.contains(document.activeElement);
    restore(li);
    if (hadFocus) li.querySelector('.push-menu > summary')?.focus();
    announce('Push restored.');
  };

  function showUndo(li, entry) {
    const article = li.querySelector('article');
    if (article) article.hidden = true;
    if (li.querySelector('.undo-row')) return;
    const row = document.createElement('div');
    row.className = 'undo-row';
    const text = document.createElement('p');
    text.textContent = entry.file ? 'Deleted from all your devices, with its file.' : 'Deleted from all your devices.';
    const button = document.createElement('button');
    button.type = 'button';
    button.textContent = 'Undo';
    button.addEventListener('click', () => undo(li.id));
    row.append(text, button);
    row.addEventListener('pointerenter', () => pause(li.id));
    row.addEventListener('pointerleave', () => { if (!row.contains(document.activeElement)) run(li.id); });
    row.addEventListener('focusin', () => pause(li.id));
    row.addEventListener('focusout', (event) => {
      if (!row.contains(event.relatedTarget) && !row.matches(':hover')) run(li.id);
    });
    li.append(row);
  }

  // Folds a row away, then takes it out.
  const collapse = async (li) => {
    if (!calm.matches) {
      const height = li.getBoundingClientRect().height;
      const animation = li.animate(
        [{ blockSize: height + 'px', opacity: 1 }, { blockSize: '0px', opacity: 0, marginBlock: '0px' }],
        { duration: 200, easing: 'cubic-bezier(0.23, 1, 0.32, 1)' },
      );
      li.style.overflow = 'hidden';
      await animation.finished.catch(() => {});
    }
    const day = li.closest('.day');
    li.remove();
    if (day && !day.querySelector('.push-list > li')) day.remove();
  };

  const commit = async (id, leaving = false) => {
    const entry = pending.get(id);
    if (!entry) return;
    clearTimeout(entry.timer);
    pending.delete(id);
    gone.add(id);
    const request = fetch(entry.action, {
      method: 'POST',
      body: entry.body,
      credentials: 'same-origin',
      redirect: 'manual',
      keepalive: true,
    });
    if (leaving) return;
    const li = document.getElementById(id);
    try {
      const response = await request;
      if (response.type !== 'opaqueredirect' && !response.ok) throw new Error('status ' + response.status);
    } catch {
      gone.delete(id);
      restore(document.getElementById(id));
      announce('The push could not be deleted. Try again.');
      return;
    }
    if (!li?.isConnected) return;
    const hadFocus = li.contains(document.activeElement);
    const neighbour = li.nextElementSibling ?? li.previousElementSibling;
    await collapse(li);
    if (hadFocus) {
      const target = neighbour?.isConnected ? neighbour.querySelector('.push-menu > summary') : null;
      (target ?? body).focus();
    }
  };

  document.addEventListener('click', (event) => {
    const summary = event.target.closest?.('.push-menu > summary');
    if (!summary) return;
    event.preventDefault();
    const li = summary.closest('li[id]');
    const deleteForm = li?.querySelector('.push-menu form');
    if (!deleteForm || pending.has(li.id)) return;
    const entry = {
      action: deleteForm.action,
      body: new URLSearchParams(new FormData(deleteForm)),
      file: Boolean(li.querySelector('.file-card')),
      remaining: UNDO_MS,
      timer: 0,
      since: 0,
    };
    pending.set(li.id, entry);
    showUndo(li, entry);
    announce('Push deleted. Undo is available.');
    // A keyboard press moves focus to Undo; with a pointer, the time runs at once.
    if (event.detail === 0) li.querySelector('.undo-row button')?.focus();
    else run(li.id);
  });

  const commitAll = () => {
    for (const id of [...pending.keys()]) commit(id, true);
  };
  addEventListener('pagehide', commitAll);
  document.addEventListener('visibilitychange', () => {
    if (document.visibilityState === 'hidden') commitAll();
  });

  // ---------------------------------------------------------------------------
  // The composer: an attached file shows as a chip, and a file can also be
  // pasted or dropped anywhere on the page. The server checks the size again.

  const chosen = document.getElementById('file-chosen');
  const fileError = document.getElementById('file-error');
  const sendError = document.getElementById('send-error');
  const max = Number(fileInput?.dataset.maxBytes);

  const showError = (element, message) => {
    if (!element) return;
    element.textContent = message;
    element.hidden = !message;
  };

  const showChosen = () => {
    const file = fileInput.files[0];
    const message = file && max && file.size > max
      ? 'This file is too large. Choose a file of at most ' + fileInput.dataset.maxText + '.'
      : '';
    fileInput.setCustomValidity(message);
    showError(fileError, message);
    chosen.replaceChildren();
    if (file) {
      chosen.append('Attached: ' + file.name);
      const remove = document.createElement('button');
      remove.type = 'button';
      remove.title = 'Remove';
      remove.setAttribute('aria-label', 'Remove ' + file.name);
      remove.append(closeIcon());
      remove.addEventListener('click', () => {
        fileInput.value = '';
        showChosen();
        body.focus();
      });
      chosen.append(remove);
    }
    chosen.hidden = !file;
  };

  const attach = (files) => {
    if (!fileInput || !files.length) return;
    if (files.length > 1) {
      showError(fileError, 'Choose one file at a time.');
      return;
    }
    const transfer = new DataTransfer();
    transfer.items.add(files[0]);
    fileInput.files = transfer.files;
    showChosen();
    body.focus();
  };

  if (fileInput) {
    fileInput.addEventListener('change', showChosen);

    // A pasted image or file is attached; pasted text stays text.
    document.addEventListener('paste', (event) => {
      const data = event.clipboardData;
      if (!data?.files.length) return;
      const field = event.target.closest?.('input, textarea, select, [contenteditable]');
      if (field && field !== body && field !== titleInput) return;
      if (field && data.types.includes('text/plain')) return;
      event.preventDefault();
      attach(data.files);
    });

    let depth = 0;
    const carriesFiles = (event) => event.dataTransfer?.types.includes('Files');
    const stopDropping = () => {
      depth = 0;
      document.body.classList.remove('dropping');
    };
    document.addEventListener('dragenter', (event) => {
      if (!carriesFiles(event)) return;
      depth++;
      document.body.classList.add('dropping');
    });
    document.addEventListener('dragleave', (event) => {
      if (carriesFiles(event) && --depth <= 0) stopDropping();
    });
    document.addEventListener('dragover', (event) => {
      if (!carriesFiles(event)) return;
      event.preventDefault();
      event.dataTransfer.dropEffect = 'copy';
    });
    document.addEventListener('drop', (event) => {
      if (!carriesFiles(event)) return;
      event.preventDefault();
      stopDropping();
      attach(event.dataTransfer.files);
    });
  }

  // Ctrl or Cmd with Enter sends, except while an input method is composing.
  body.addEventListener('keydown', (event) => {
    if (event.key === 'Enter' && (event.ctrlKey || event.metaKey) && !event.isComposing) {
      event.preventDefault();
      form.requestSubmit();
    }
  });
  body.addEventListener('input', () => showError(sendError, ''));

  // ---------------------------------------------------------------------------
  // Sending without leaving the page. The composer empties at once; a slow send
  // shows a placeholder at the top of the list, with progress for a file.

  const sendButton = form.querySelector('button[type="submit"]');
  let sending = false;
  let progress = null;

  // Pressing Send leaves the focus, and a phone's keyboard, in the note field.
  sendButton.addEventListener('mousedown', (event) => {
    if (document.activeElement === body) event.preventDefault();
  });

  function placeSendingRow() {
    const feed = document.getElementById('feed');
    let list = feed.querySelector('.push-list');
    if (!list) {
      list = document.createElement('ol');
      list.className = 'push-list';
      feed.prepend(list);
      feed.querySelector('.empty')?.setAttribute('hidden', '');
    }
    list.prepend(sendingRow);
  }

  const showSending = (draft) => {
    sendingRow = document.createElement('li');
    sendingRow.className = 'sending-row';
    const article = document.createElement('article');
    article.className = 'push sending';
    const avatar = document.createElement('span');
    avatar.className = 'avatar avatar-web';
    avatar.setAttribute('aria-hidden', 'true');
    const mark = document.querySelector('.brand-mark svg');
    if (mark) avatar.append(mark.cloneNode(true));
    const heading = document.createElement('header');
    heading.className = 'push-heading';
    const title = document.createElement('h3');
    const firstLine = draft.body.trim().split('\n')[0];
    title.textContent = draft.title.trim() || firstLine || draft.file?.name || 'Push';
    const meta = document.createElement('div');
    meta.className = 'meta';
    meta.textContent = draft.file ? 'Uploading ' + draft.file.name + '…' : 'Sending…';
    heading.append(title, meta);
    article.append(avatar, heading);
    if (draft.file) {
      progress = document.createElement('progress');
      progress.max = 1;
      progress.setAttribute('aria-label', 'Upload progress');
      article.append(progress);
    }
    sendingRow.append(article);
    placeSendingRow();
  };

  const dropSendingRow = () => {
    if (!sendingRow) return;
    const feed = document.getElementById('feed');
    sendingRow.remove();
    sendingRow = null;
    progress = null;
    const list = feed?.querySelector('.push-list');
    if (list && !list.children.length) {
      list.remove();
      feed.querySelector('.empty')?.removeAttribute('hidden');
    }
  };

  // The server's next page carries a fresh idempotency key; an error page keeps the old one.
  const takeHiddenFields = (page) => {
    const fresh = page?.getElementById('composer');
    if (!fresh) return;
    for (const input of form.querySelectorAll('input[type="hidden"]')) input.remove();
    form.prepend(...[...fresh.querySelectorAll('input[type="hidden"]')].map((input) => document.importNode(input)));
  };

  const clearComposer = () => {
    body.value = '';
    if (titleInput) {
      titleInput.value = '';
      titleInput.closest('details')?.removeAttribute('open');
    }
    if (fileInput) {
      fileInput.value = '';
      showChosen();
    }
  };

  const putBack = (draft) => {
    if (!body.value) body.value = draft.body;
    if (titleInput && !titleInput.value) {
      titleInput.value = draft.title;
      if (draft.title) titleInput.closest('details')?.setAttribute('open', '');
    }
    if (fileInput && draft.files?.length && !fileInput.files.length) {
      fileInput.files = draft.files;
      showChosen();
    }
  };

  form.addEventListener('submit', (event) => {
    if (event.defaultPrevented) return;
    event.preventDefault();
    if (sending) return;

    const data = new FormData(form);
    // A copy of the chosen file, to put back if the send fails.
    let files = null;
    if (fileInput?.files.length) {
      const transfer = new DataTransfer();
      for (const file of fileInput.files) transfer.items.add(file);
      files = transfer.files;
    }
    const draft = {
      body: body.value,
      title: titleInput?.value ?? '',
      files,
      file: files?.[0] ?? null,
    };
    sending = true;
    sendButton.disabled = true;
    showError(sendError, '');
    clearComposer();

    const slow = setTimeout(() => showSending(draft), draft.file ? 0 : 150);
    const fail = (message) => {
      putBack(draft);
      showError(sendError, message);
      body.focus();
    };

    const request = new XMLHttpRequest();
    request.open('POST', form.action);
    request.responseType = 'document';
    request.upload.addEventListener('progress', (event) => {
      if (progress && event.lengthComputable) progress.value = event.loaded / event.total;
    });
    request.addEventListener('load', () => {
      const page = request.response;
      const landed = new URL(request.responseURL || location.href);
      if (landed.pathname !== location.pathname) {
        fail('You were signed out. Sign in again in another tab, then send.');
      } else if (request.status >= 200 && request.status < 300) {
        takeHiddenFields(page);
        if (page) swapFeed(page);
        announce('Sent.');
      } else {
        takeHiddenFields(page);
        const message = page?.querySelector('main .error[role="alert"]')?.textContent.trim();
        fail(message || 'The push could not be sent. Try again.');
      }
    });
    request.addEventListener('error', () => {
      fail('Could not reach the server. Check the connection and send again.');
    });
    request.addEventListener('loadend', () => {
      clearTimeout(slow);
      dropSendingRow();
      sending = false;
      sendButton.disabled = false;
    });
    request.send(data);
  });

  // ---------------------------------------------------------------------------
  // Keyboard: "/" searches, "c" writes a push, Escape closes an open menu.

  document.addEventListener('keydown', (event) => {
    if (event.defaultPrevented || event.isComposing || event.ctrlKey || event.metaKey || event.altKey) return;
    if (event.key === 'Escape') {
      if ('popover' in HTMLElement.prototype && document.getElementById('account-panel')?.matches(':popover-open')) return;
      const menu = document.activeElement?.closest('details[open]') ?? document.querySelector('main details[open]');
      if (menu) {
        event.preventDefault();
        menu.open = false;
        menu.querySelector('summary')?.focus();
      }
      return;
    }
    if (event.target.closest?.('input, textarea, select, [contenteditable]')) return;
    if (event.key === '/' && search) {
      event.preventDefault();
      search.focus();
      search.select();
    } else if (event.key === 'c') {
      event.preventDefault();
      body.focus();
    }
  });

  // ---------------------------------------------------------------------------
  // Live updates. The server sends a "changed" hint over server-sent events; the
  // page then reads itself again and swaps in the new list.

  if (!window.EventSource || !live) return;
  let loading = false;
  let again = false;
  let source;

  const status = (message, state) => {
    live.textContent = message;
    live.dataset.state = state;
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
          status('Signed out: reload to sign in', 'problem');
          source?.close();
          return;
        }
        if (!response.ok) {
          throw new Error('status ' + response.status);
        }
        swapFeed(new DOMParser().parseFromString(await response.text(), 'text/html'));
      } while (again);
      status('Live', 'ok');
    } catch {
      status('Retrying…', 'problem');
    } finally {
      loading = false;
    }
  };

  source = new EventSource('/api/v1/live');
  // Each (re)connect reads the list once, for changes made while it was closed.
  source.addEventListener('open', refresh);
  source.addEventListener('changed', refresh);
  source.addEventListener('error', () => {
    if (source.readyState === EventSource.CLOSED) status('Updates stopped: reload the page', 'problem');
    else status('Reconnecting…', 'problem');
  });
})();
