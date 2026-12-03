# Paired devices vouch for new devices

Status: accepted (2026-12-03)

A new device pairs in person, by QR code and matching words, with one paired
device of its account. That device then signs a vouching statement (this
account's device has these keys), and the server carries it to the other
devices. They check the signature against the voucher's key they already
accepted and accept the new device without pairing with it directly. The
owner chose this so that each new device is paired once, rather than with
every other device. The server cannot create a statement, because it never
holds a device's private signing key.

## Considered options

- Pairwise trust only (the first T7 draft): every pair of devices pairs
  directly. Rejected: four devices already need six pairings.

## Consequences

- Any paired device can vouch, including one that was itself accepted
  through vouching.
- A compromised paired device can add a recipient. As a safeguard, every
  device announces each newly accepted device and who paired it.
- Revoking a voucher does not remove the devices it vouched for; each device
  is revoked on its own.
- Statements that disagree about a device's keys, or disagree with keys
  already accepted, mark that device as having changed keys everywhere, and
  it receives nothing.
