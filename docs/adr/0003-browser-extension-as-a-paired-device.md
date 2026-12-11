# The browser extension is a paired device

Status: accepted (2026-12-08)

The owner wants to read and send texts from the browser, as from a second
phone. Texts and mirrored notifications travel end-to-end encrypted (ADR
0001), so the browser must hold its own keys and pair like a phone does. The
extension therefore runs the same protocol as the Android app, written again
in plain JavaScript with WebCrypto (X25519, Ed25519, HKDF and AES-GCM). It
has no dependencies.

- The keys are non-extractable WebCrypto keys in IndexedDB. Scripts can use
  them but cannot read them out.
- The browser pairs by QR code and matching words, and accepts vouches (ADR
  0002), as a phone does.
- The background page alone sends and receives encrypted messages. The
  extension pages ask it through `runtime.sendMessage`.
- Texts and mirrored notifications stay in `storage.session`. The browser
  keeps them in memory and drops them when it closes.

## Considered options

- Receive texts as ordinary pushes. Rejected: the server would then read
  them, which ADR 0001 rules out.
- A crypto library such as libsodium. Rejected: WebCrypto in Chrome 137 and
  Firefox 140 has every function the protocol needs, and a library adds code
  to review and update.

## Consequences

- Chrome 137 is now the oldest supported Chrome, the first with X25519 and
  Ed25519 in WebCrypto.
- The Kotlin and JavaScript code must agree byte for byte. A change to the
  protocol in one needs the same change in the other. The tests check the key
  schedule against the RFC 9180 test vectors.
- Firefox shows no buttons on notifications. There, a click on a text with a
  code copies the code, and other clicks open the page.
- Chrome copies through an offscreen document, which needs the `offscreen`
  permission. The Firefox package leaves it out.
- Removing the extension or clearing its data deletes its keys. The phone then
  sees changed keys, and the user must pair again.
