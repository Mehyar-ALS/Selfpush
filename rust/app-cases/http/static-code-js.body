'use strict';

// Invite links carry the code in the URL fragment, which browsers never send
// to the server. Move it into the form and drop it from the address bar.
(() => {
  const input = document.getElementById('code');
  const code = decodeURIComponent(window.location.hash.slice(1));
  if (input && code) {
    input.value = code;
    history.replaceState(null, '', window.location.pathname + window.location.search);
  }
})();
