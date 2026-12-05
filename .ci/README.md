# Preview signing

`preview.keystore` is an intentionally public **test-only** signing identity, generated specifically for this project. Alias: `tonekeep-preview`; both passwords: `android`.

It lets preview APKs built locally and in GitHub Actions update one another. It is not a private production credential. Never use it for production distribution, payments, trusted integrations, or sensitive data. A production app must use a private release key supplied through protected CI secrets and a different application ID.

Local debug builds use jp.tonekeep.app.debug. Tagged previews use jp.tonekeep.app.offlineverify so users can update the offline-lyrics preview. The two can be installed side by side. See the [release guide](../docs/releases.md).
