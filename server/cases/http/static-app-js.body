'use strict';

// Enhancements shared by the tab pages; every page works without them.
document.documentElement.classList.add('js');

// Tell the server the browser's time zone, so later pages show local times.
(() => {
  let zone;
  try {
    zone = Intl.DateTimeFormat().resolvedOptions().timeZone;
  } catch {
    return;
  }
  if (!zone) {
    return;
  }
  const value = encodeURIComponent(zone);
  if (!document.cookie.split('; ').includes('tz=' + value)) {
    const secure = location.protocol === 'https:' ? '; secure' : '';
    document.cookie = 'tz=' + value + '; path=/; max-age=34560000; samesite=lax' + secure;
  }
})();

// A filter applies as soon as another option is chosen.
for (const select of document.querySelectorAll('select[data-auto-submit]')) {
  select.addEventListener('change', () => select.form.requestSubmit());
}
