# Security Policy

## Reporting a vulnerability

Please do **not** open a public issue or pull request for security problems.
`CONTRIBUTING.md` asks for the same: report security issues through a private
channel published by the maintainers, never publicly.

Report privately through one of these channels:

- GitHub private vulnerability reporting for this repository, when enabled
  (the **Security** tab → *Report a vulnerability*).
- The private contact channel published by the Operit2 maintainers (see the
  project README and the official Discord for the current contact).

Wherever you can, include:

- A description of the issue and its impact.
- Steps to reproduce, or a minimal proof of concept.
- The affected version, platform (Android, iOS, Linux, Windows, macOS,
  OpenHarmony, Web), and commit or release.
- Any suggested fix, if you have one.

The maintainers will acknowledge reports as soon as they can and keep the
reporter informed until the issue is resolved. Please allow a reasonable window
to ship a fix before any public disclosure.

## Areas where reports are especially valuable

Operit2 runs a local agent core with access to files, terminals, browsers, and
model providers, and can pair devices across a personal "device space". Help is
especially valuable around:

- Link Access / PeerLink pairing, authentication, and token handling.
- Terminal, Shizuku, and root-adjacent privilege boundaries on Android.
- Plugin, ToolPkg, MCP, and Skill execution and permission mediation.
- Credential, secret, preference, and snapshot storage, export, and migration.
- Update delivery and integrity (APK updates, incremental updates, the Android
  runtime rootfs).

## Supported versions

Operit2 is a preview release. Security fixes target the latest released version;
earlier preview builds are not maintained.