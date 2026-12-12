---
title: "Releasing"
description: "Kinuvo releasing."
---

Push a `v*` tag; [the release workflow](../.github/workflows/release.yml) builds everything and publishes a GitHub release. Tags with a suffix (`v0.2.0-beta.1`) become prereleases.

Before tagging, record the protocol schema baseline with `./gradlew :protocol:generateSchemas -PreleaseSchemas` and commit `protocol/schema/released/` ([protocol schemas](contributing/protocol-schemas.md)).

```sh
git tag v0.1.0 && git push origin v0.1.0
```

| Asset | Built by |
|---|---|
| `kinuvo.jar` | `./gradlew :apps:cli:packageJar`: the Server and CLI with the web app, for any Java 25+ on macOS arm64, Linux x64/arm64 or Windows x64 (its SQLite driver has no Intel macOS library) |
| `kinuvo-<os>-<arch>.tar.gz` / `.zip` | `./gradlew :apps:cli:packageCli`: the same jar with a bundled runtime, for `install.sh` / `install.ps1` |
| `Kinuvo-desktop-macos-arm64.dmg` and `.zip`, `Kinuvo-desktop-linux-<arch>.deb` and `.AppImage`, `Kinuvo-desktop-windows-x64.exe` (per-user NSIS installer) | `./gradlew :apps:desktop:packageDistributionForCurrentOS -PkinuvoVersion=<version>` (the Nucleus plugin; macOS runs `notarizeDistributionForCurrentOS`) |
| `latest-mac.yml`, `latest.yml`, `latest-linux.yml` and the `*.blockmap` files | the desktop packaging tasks write them next to the installers; `scripts/merge-update-feeds.py` merges the runners' feeds. They are what the desktop auto-updater reads |
| `Kinuvo-android.apk` | bundletool, from the release AAB |
| `ghcr.io/<repo>:<version>` | the [Dockerfile](../Dockerfile), linux/amd64 and linux/arm64 |
| `SHA256SUMS` | checksums of all of the above, with build provenance attestations |

The packaging tasks also run locally. CLI archives target this machine's OS and architecture and use Gradle's JBR 25 toolchain for the bundled runtime. Run `mise run libs:fetch` once to download Tailcat. Use `-PkinuvoVersion=<version>` to set the jar version and `-PkinuvoJar=/path/to/kinuvo.jar` to build a CLI archive from a prebuilt portable jar. `-PkinuvoVoiceWorkers=/path/to/workers` or `KINUVO_VOICE_WORKERS` supplies a directory containing `server-voice/`; otherwise the jar includes the local worker on supported hosts.

## Desktop auto-update

The desktop app (`apps/desktop/src/DesktopUpdates.kt`) reads the public GitHub releases through Nucleus's `GitHubProvider`: a check shortly after launch and every four hours, a background download for minor and patch versions, and a held major version until the UI approves it. Dev runs and Mac App Store style builds report `Unsupported`. A build whose version has a suffix (`1.2.0-rc.1`) follows only rc tags; a plain version follows only plain tags. The provider reads just the 10 newest releases, which is why the Tailcat prebuilts share the single `libs-tailcat` release instead of one release per stamp.

## Android signing

Generate the key once and keep it backed up; installed apps only accept upgrades signed with the same key.

```sh
keytool -genkeypair -keystore release.keystore -alias kinuvo -keyalg RSA -keysize 4096 -validity 10000
base64 -i release.keystore | gh secret set ANDROID_KEYSTORE_BASE64
gh secret set ANDROID_KEYSTORE_PASSWORD
gh secret set ANDROID_KEY_ALIAS --body kinuvo
gh secret set ANDROID_KEY_PASSWORD
```

Without these secrets the release skips the APK.

Android release builds use the tag without `v` as `versionName` and the Release workflow's run number as `versionCode`. Each new run increases the code; reruns keep it. Local builds default to `0.1.0-dev` with code `1`.

## macOS signing and notarization

New macOS desktop releases require Developer ID signing and Apple notarization.
The Release workflow imports the certificate into a temporary Keychain, publishes
only an accepted and stapled DMG, and deletes the Keychain afterward.

Configure these repository Actions secrets before pushing a release tag:

| Secret | Value |
|---|---|
| `MACOS_CERTIFICATE_P12_BASE64` | Base64 of a Developer ID Application certificate exported with its private key as `.p12` |
| `MACOS_CERTIFICATE_PASSWORD` | The `.p12` export password |
| `APPLE_ID` | The Apple Account email used for notarization |
| `APPLE_TEAM_ID` | The developer Team ID |
| `APPLE_APP_SPECIFIC_PASSWORD` | An app-specific password generated at account.apple.com |

For local packaging, set `KINUVO_MACOS_SIGN_IDENTITY` to the Developer ID identity
shown by `security find-identity -v -p codesigning`. Set
`KINUVO_MACOS_NOTARY_PROFILE` to a stored `notarytool` profile to also notarize;
`KINUVO_MACOS_KEYCHAIN` selects an explicit Keychain when needed.

Local development builds remain ad hoc signed unless a Developer ID identity is
selected. Existing unsigned downloads may still need **System Settings → Privacy &
Security → Open Anyway** after the first launch attempt. The separate CLI archive
is outside this desktop signing pipeline.

## Windows apps

Windows desktop apps remain unsigned. Choose **More info → Run anyway** in SmartScreen.

## Target native libraries

Tailcat packages prebuilt libraries for macOS and Linux (arm64 and x64), Windows
x64, Android arm64-v8a and x86_64, and iOS. Releases need no native build toolchain.
They are not in git: `libs/tailcat/prebuilt.json` pins each file by URL and sha256
in the rolling `libs-tailcat` prerelease (one release for every stamp, so the desktop updater's window of recent releases stays free for product releases; older stamps live in `libs-tailcat-<stamp>` releases), and `scripts/libs.sh fetch` (the
`.github/actions/fetch-libs` step in CI and release jobs) downloads and verifies
them. The Android apps pick theirs up through symlinks in `apps/android*/jniLibs`.
CI checks `libs/tailcat/STAMP` and that `prebuilt.json` is published for it with
`libs/tailcat/stamp.sh check`. After changing the Tailcat build or its Go sources, run
`mise exec go@1.27.3 zig@0.15.2 -- libs/tailcat/build.sh` on a Mac with Xcode and
Android NDK `28.2.13676358` (set `ANDROID_HOME` or `ANDROID_NDK_HOME`), then
`scripts/libs.sh publish tailcat` (needs `gh` and write access) and commit `STAMP`
and `prebuilt.json`.

The desktop package keeps only the target OS and architecture's natives (`cleanupNativeLibs`). Bundled-runtime CLI packages filter nested jars to the target OS and
architecture, including LiteRT-LM, zstd and WebRTC. The universal `kinuvo.jar`
retains all platforms. WebRTC includes macOS arm64 and x64, Windows x64 and
Linux x64; Linux arm64 does not offer Live voice. Nested jars remain uncompressed for the executable jar
loader; upstream license notices remain intact. Skiko and Rive resolve host
artifacts; filtering also removes extra architectures inside those artifacts. Run `./gradlew :build-logic:test` to
check the packaging filter.

## Downloaded desktop engines

Desktop packages omit the LiteRT-LM JNI payload and the voice worker's ONNX Runtime
and sherpa libraries. First model setup downloads pinned upstream artifacts through
`models`, checking exact size and SHA-256 before extraction. Engines live
under `<Server home>/engines/<engine-version-platform>` (`KINUVO_HOME` is respected
through the Server's home). Setup needs internet access and adds download latency;
subsequent uses work offline. Android and iOS packaging are unchanged. Building the
voice worker fetches only its pinned C header. Packaged macOS, Linux x64 and
Windows x64 Servers include the worker; Linux arm64 does not support downloaded
voice. The universal release jar includes all three platform workers.

The macOS worker uses `dlopen` with an absolute verified-store path, checks every
required inference symbol, and does not depend on `DYLD_*` environment variables.
Upstream's arm64 libraries are ad hoc signed without a Team ID. The worker is
signed with hardened runtime and its own `disable-library-validation` entitlement.
The desktop launcher also declares that entitlement because downloaded LiteRT JNI
runs in the JVM. The old signing script kept the worker's separate entitlements; check that the Nucleus signing still does on a signed build.
[Apple's library-validation rules](https://developer.apple.com/documentation/bundleresources/entitlements/com.apple.security.cs.disable-library-validation)
require an exception for libraries without the executable's Team ID. SHA-256 pins
establish download integrity; receipts detect later size/mtime changes, not hostile
local tampering. Do not replace pins with runtime-fetched checksums.

Gradle resolves the JBR 25 SDK for CLI runtime packaging; no `JAVA_HOME` override is needed.

Developer ID packaging preserves the worker exception and the JVM's native-loading
and JIT entitlements. Engine-load checks and notarization do not replace an
installation and feature check on a clean Mac. Verify a browser-downloaded DMG
with its normal quarantine intact, including voice and permission prompts.

## Documentation website

The docs are served as static assets by the `kinuvo-docs` Cloudflare Worker at
https://kinuvo.feernandooff.com. Build and deploy from the repository root:

```sh
mise run exec -- npm --prefix docs ci
mise run exec -- npm --prefix docs run build
mise run exec -- npm --prefix docs run deploy
```

`docs/wrangler.jsonc` owns the asset directory, custom domain and 404 behavior.
The documentation workflow deploys changes on main using the repository secret
`CLOUDFLARE_API_TOKEN`. Scope it to this Cloudflare account with Workers Scripts
Edit and to feernandooff.com with Zone Read and Workers Routes Edit. Wrangler's
interactive OAuth login is for local deployment; do not copy it into CI secrets.
The old `/kinuvo/` prefix redirects to root paths on the new domain. The legacy
GitHub Pages site remains available until its retirement is separately arranged.
