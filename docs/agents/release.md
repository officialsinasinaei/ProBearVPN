# Multi-OS Desktop CI & Release

- **GitHub remote:** `origin` (`officialsinasinaei/QobearVPN`) hosts the desktop CI/release workflows (`upstream` is `Qorvhex/QobearVPN`). Always pass `--repo officialsinasinaei/QobearVPN` to `gh run` and `gh release` commands.
- **Private repo verification:** Because `officialsinasinaei/QobearVPN` is private, unauthenticated browser requests to release URLs return 404. Verify published releases with `gh release view <tag> --repo officialsinasinaei/QobearVPN` and `gh release download <tag> --repo officialsinasinaei/QobearVPN -p SHA256SUMS.txt --output -`.
- **Single source of truth:** All 4 OS/arch build, packaging, and `--smoke-test` steps live in `.github/workflows/reusable-desktop-smoke.yml`, called by both `.github/workflows/ci.yml` and `.github/workflows/release.yml`.
- **macOS Gatekeeper:** Desktop `.dmg` builds are unsigned open-source builds; release notes must retain the `xattr -cr /Applications/ProBearVPN.app` instruction.
