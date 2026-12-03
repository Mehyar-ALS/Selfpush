# End-to-end encryption for every account on a multi-user server

Status: accepted (2026-12-03)

Selfpush is a small multi-user server: one operator runs it for a trusted
circle, and every user trusts the server and its operator. Notes, links and
files stay readable by the server and the website says so. Mirrored content
(notifications and SMS) is end-to-end encrypted for every account, not only
when a single account is enabled, because device keys are confirmed in person
by QR pairing and the server never decides who a recipient is. The
encryption protects content against a breached server (a stolen database or
disk, read access to logs, a hosting provider). Metadata stays visible:
which device sends to which, when, and how much.

## Considered options

- Keep encryption only while exactly one account is enabled (the first T7
  draft). Rejected: the rule existed because the operator was assumed to be
  the only user, but QR pairing does not rely on the server, so the rule
  only blocked other users from the same protection.

## Consequences

- The single-enabled-account check on the crypto endpoints and the
  `CRYPTO_SINGLE_ACCOUNT_REQUIRED` error go away.
- A live attacker in control of the server can still withhold, delay or
  replay ciphertext, and can serve modified website code; the website never
  handles mirrored content.
