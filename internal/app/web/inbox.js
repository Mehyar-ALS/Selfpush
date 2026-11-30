'use strict';

// Check the file size before sending, so a large file is not uploaded only
// to be refused. The server checks again.
(() => {
  const input = document.getElementById('file');
  const error = input && document.getElementById(input.dataset.error);
  const max = input ? Number(input.dataset.maxBytes) : 0;
  if (!error || !max) {
    return;
  }
  const hint = input.getAttribute('aria-describedby');
  input.addEventListener('change', () => {
    const file = input.files[0];
    const message = file && file.size > max
      ? 'This file is too large. Choose a file of at most ' + input.dataset.maxText + '.'
      : '';
    input.setCustomValidity(message);
    error.textContent = message;
    error.hidden = !message;
    input.setAttribute('aria-describedby', message ? hint + ' ' + error.id : hint);
  });
})();

// Live updates for the inbox. The server sends a "changed" hint over
// server-sent events; the page then reads /api/v1/events from its cursor.
(() => {
  const list = document.getElementById('pushes');
  const live = document.getElementById('live');
  const empty = document.getElementById('empty');
  if (!list || !window.EventSource) {
    return;
  }
  let cursor = list.dataset.cursor;
  let syncing = false;
  let again = false;
  let source;

  const formatTime = (iso) => iso.slice(0, 10) + ' ' + iso.slice(11, 16) + ' UTC';

  // statusText matches recipientStatus in inbox_http.go.
  const statusText = (r) => {
    if (r.opened_at) return ['Opened on device', ''];
    if (r.fetched_at) return ['Received by device', ''];
    switch (r.state) {
      case 'sent': return ['Sent to push service', ''];
      case 'pending': return r.attempts > 0 ? ['Retrying', r.last_error || ''] : ['Waiting to send', ''];
      case 'failed': return ['Push failed', r.last_error || ''];
      case 'no_endpoint': return ['Device has no push registration', ''];
      default: return ['Cancelled (device revoked)', ''];
    }
  };

  // sizeText matches sizeText in attachments_http.go.
  const sizeText = (n) => {
    if (n < 1024) return n + ' bytes';
    let value = n;
    let suffix = '';
    for (const s of ['KiB', 'MiB', 'GiB']) {
      value /= 1024;
      suffix = s;
      if (value < 1024) break;
    }
    return value.toFixed(1) + ' ' + suffix;
  };

  const element = (tag, className, text) => {
    const node = document.createElement(tag);
    if (className) node.className = className;
    if (text !== undefined) node.textContent = text;
    return node;
  };

  const defaultTitles = { link: 'Link', file: 'File' };

  const render = (push) => {
    const item = element('li');
    item.id = 'push-' + push.id;
    item.append(element('strong', 'push-title', push.title || defaultTitles[push.type] || 'Note'));
    // The server only stores http and https links; check again before linking.
    if (push.url && /^https?:\/\//i.test(push.url)) {
      const link = element('a', 'push-link', push.url);
      link.href = push.url;
      link.rel = 'noopener noreferrer nofollow';
      const line = element('p');
      line.append(link);
      item.append(line);
    }
    const file = push.file;
    if (file) {
      const line = element('p', 'push-file');
      // Only link to this server's own download path.
      if (file.expired || !file.content_url.startsWith('/api/v1/attachments/')) {
        line.append(element('span', 'push-file-name', file.name), ' ',
          element('span', 'help', sizeText(file.size) + ', expired and deleted'));
      } else {
        const link = element('a', 'push-file-name', file.name);
        link.href = file.content_url;
        line.append(link, ' ',
          element('span', 'help', sizeText(file.size) + ', available until ' + formatTime(file.expires_at)));
      }
      item.append(line);
    }
    if (push.body) {
      item.append(element('p', 'push-body', push.body));
    }
    let from = 'the web';
    if (push.sender.kind === 'device') {
      from = push.sender.device_name || 'a removed device';
    }
    item.append(element('p', 'help push-meta', 'Sent ' + formatTime(push.created_at) + ' from ' + from));
    if (push.recipients.length === 0) {
      item.append(element('p', 'help recipients', 'No devices were addressed.'));
      return item;
    }
    const recipients = element('ul', 'recipients');
    for (const r of push.recipients) {
      const [status, detail] = statusText(r);
      const row = element('li');
      row.append(element('span', '', r.device_name), ': ' + status + (detail ? ' (' + detail + ')' : ''));
      recipients.append(row);
    }
    item.append(recipients);
    return item;
  };

  const upsert = (push) => {
    const next = render(push);
    const current = document.getElementById(next.id);
    if (current) {
      current.replaceWith(next);
    } else {
      list.prepend(next);
    }
    empty.hidden = true;
  };

  const stop = (message) => {
    live.textContent = message;
    if (source) source.close();
  };

  const sync = async () => {
    if (syncing) {
      again = true;
      return;
    }
    syncing = true;
    try {
      do {
        again = false;
        let more = true;
        while (more) {
          const response = await fetch('/api/v1/events?cursor=' + encodeURIComponent(cursor),
            { credentials: 'same-origin', headers: { Accept: 'application/json' } });
          if (response.status === 410) {
            window.location.reload();
            return;
          }
          if (response.status === 401) {
            stop('You were signed out. Sign in again to see updates.');
            return;
          }
          if (!response.ok) {
            throw new Error('status ' + response.status);
          }
          const page = await response.json();
          for (const event of page.events) {
            upsert(event.push);
          }
          cursor = String(page.cursor);
          more = page.has_more;
        }
      } while (again);
      live.textContent = 'Live updates are on.';
    } catch {
      live.textContent = 'Could not load updates; retrying.';
    } finally {
      syncing = false;
    }
  };

  source = new EventSource('/api/v1/live');
  source.addEventListener('open', sync);
  source.addEventListener('changed', sync);
  source.addEventListener('error', () => {
    if (source.readyState === EventSource.CLOSED) {
      live.textContent = 'Live updates stopped. Reload the page to see new notes.';
    } else {
      live.textContent = 'Reconnecting for live updates.';
    }
  });
})();
