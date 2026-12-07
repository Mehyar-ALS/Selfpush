# Agent instructions

## Website and web UI

The server's web UI lives in `server/web/` (templates rendered by the Rust server, `style.css`, and small vanilla scripts).

- Before adding or changing any HTML, CSS, or client-side JavaScript, use the `modern-web-guidance` skill: search for the capability, retrieve the matching guides, apply them, and check the result against them.
- **Browser support:** Baseline Widely available features need no fallback. Baseline Newly available or limited-availability features are allowed only as progressive enhancement or with the fallback the guide prescribes. Do not add polyfills or front-end dependencies.
- Every page must work without JavaScript. Scripts only enhance a form or page that already works. The Content Security Policy forbids inline scripts and styles, so keep code in the served `.js` and `.css` files.
- Keep the design tokens in `style.css` (raw `*-light` and `*-dark` values, combined with `light-dark()` and the `prefers-color-scheme` fallback). The brand accent is emerald (`#047857` light, `#6ee7b7` dark). Check text contrast (4.5:1) and control and border contrast (3:1) when changing colors.
- Do not set a font size on `:root` or `html`; pages opt in to OS text scaling with `<meta name="text-scale" content="scale">`.

## Files

- Write text files as UTF-8 without a BOM, with LF line endings and a trailing newline.

## Docs

- `README.md`, `docs/operations.md` and release notes are for people: short, plain English (the `orwell-writing` skill), no implementation detail.
- Put full detail (every setting, route, behavior and design choice) in `docs/reference.md`, and keep it current when the code changes.
