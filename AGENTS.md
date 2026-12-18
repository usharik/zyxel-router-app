# Router Manager for Zyxel

Unofficial manager for Zyxel routers: an Android app (`android/`, Kotlin + Compose, published in Google Play as
`com.usharik.routermanager`), a macOS app and diagnostic tools (`macos/`, Swift), a mock router (`mock/`) and store
materials (`store/`). The project history and details are in `README.md` (Russian); publishing notes are in
`store/README.md`.

This repository is **public**: never commit secrets, key files, real router data or personal identifiers.

## Before any task: merge Dependabot updates

Do this first, at the start of **every** task in this repository, before your own changes:

1. List open Dependabot PRs:
   `gh pr list --author app/dependabot --state open --json number,title,mergeable,statusCheckRollup`.
   If there are none (or the repository has no `.github/dependabot.yml`), go on with the task.
2. Take them one at a time, oldest first:
   - **CI must be green** on the PR (`gh pr checks <n>`). A pending check: wait for it; a red one: do not merge.
   - **Verify locally** in a separate worktree, never in the owner's main checkout (it may hold uncommitted work):
     `git fetch origin pull/<n>/head:dependabot-<n> && git worktree add ~/dev/<repo>-dependabot-<n> dependabot-<n>`.
     Run the commands of "Local build and test" plus a debug build. If the update touches the build or release
     toolchain (Gradle wrapper, AGP, Kotlin, Google/Firebase/Crashlytics plugins, `Gemfile`/fastlane, Xcode project,
     SPM/CocoaPods, GitHub Actions used by the fallback workflows), also run the release dry run from the
     "Release, signing & secrets" section (`scripts/release.sh android build dry_run:true`, and the iOS archive dry run
     where the app has iOS). Dry runs only: never a real upload.
   - **All green:** `gh pr merge <n> --squash`, then `git worktree remove ~/dev/<repo>-dependabot-<n>` and
     `git branch -D dependabot-<n>`. Re-check the next PR's `mergeable` after each merge.
   - **Conflict** (`CONFLICTING`): comment `@dependabot rebase` on the PR and return to it after the others.
   - **Anything fails:** do not merge. Comment on the PR with the failing command and a short error excerpt (no secret
     values), and tell the owner. Do not start a migration on your own (major-version API changes, code rewrites):
     report it and continue with the task.
3. Never merge with failing or skipped checks, never use `--admin`, never push to a Dependabot branch.
4. After merging, start your own work from the updated `origin/main` (`git fetch origin` and branch or rebase from it).
Here: commands run from `android/`; the repository has no CI, so a Dependabot PR has no checks: local verification is the only gate (`.github/dependabot.yml`: Gradle and bundler in `android/`, Swift in `macos/`; for `macos/` updates build the macOS app with `swift build` in `macos/`).

## Release, signing & secrets

App slug: `routermanager` · Android package: `com.usharik.routermanager` · iOS bundle id: `none` · fastlane root: `android/`
(all commands below run from `android/`, so the entry point is `android/scripts/release.sh`).

### Rules for coding agents

- **Secrets come from Infisical, through `scripts/release.sh` only.** It runs
  `msec run routermanager -- bundle exec fastlane "$@"`, which puts the secrets into the environment of that one process and
  creates temporary key files that are deleted when it exits.
- **Never ask for, print, log, copy or save a secret value** (keystore, passwords, service-account JSON, `.p8`, `.p12`).
  To see what is available, list names only: `msec names routermanager`.
- **Never create** `keystore.properties`, `pc-api-key.json`, `*.jks` / `*.keystore`, `AuthKey_*.p8`, or `signing.*`
  entries in `local.properties`. If a build cannot find a secret, the fix is to run it through `scripts/release.sh`.
- **Never commit** `google-services.json` or `GoogleService-Info.plist`. They are git-ignored and are written from
  Infisical by `Msec.firebase!` during `android build` (or by `msec firebase routermanager [<git-toplevel>]`; pass the
  toplevel when you work in a git worktree). Do not remove them from `.gitignore`.
- **Always run `dry_run:true` first. Do a real upload only when the owner explicitly asks for it** in the current task.
  A dry run publishes nothing: it does not commit a Play edit and does not upload to App Store Connect.
  The option is strict: only `dry_run:true` (or `1`/`yes`) is a dry run and only an absent option or
  `dry_run:false` (`0`/`no`) is a real run. Any other value (a typo such as `dry_run:treu`) stops the lane with
  `Invalid dry_run value` before anything is uploaded. The value is trimmed and compared without regard to case, so
  `dry_run:FALSE` is a real run and `dry_run:TRUE` is a dry run.
- **Options are a whitelist, in the script and in the lanes.** `scripts/release.sh` accepts only
  `[platform] lane key:value …` (lower-case names, each key once). It rejects every argument that starts with `-`
  (fastlane options such as `--env`, `--verbose`, `--troubleshoot` cannot be passed through it), bare words after the
  lane, and every other spelling of the dry-run option (`dry_run=true`, `dry_run`, `dryRun:true`, `dryrun:true`,
  `--dry-run`). Do not weaken or bypass this check, and do not call `bundle exec fastlane` directly for a lane that
  needs secrets.
- **Every lane starts with `opts = Msec.lane_options!(options, :key1, :key2, …)`** listing exactly the options it
  supports (`dry_run` is always allowed), and then reads only `opts` (`opts[:dry_run]` is always `true` or `false`).
  An option the lane does not list, or a misspelled `dry_run` key, stops the lane before anything is uploaded. This is
  mandatory for lanes that change anything in Play / App Store Connect and expected for the others. When you add an
  option to a lane, add it to that list; when a lane calls another lane, pass only the keys that lane supports.
- **A dry run sends nothing to Firebase either.** In a dry run the Android build lane passes the Gradle property
  `msec.dryRun=true`, and the release build type sets Crashlytics `mappingFileUploadEnabled = !msecDryRun`, so the R8
  mapping file is uploaded only by a real release. Keep it.
- **Store-admin scripts outside fastlane** (listing, screenshots, in-app products and prices, App Store Connect setup)
  change the live store and have no dry-run guarantee. Run them only on the owner's explicit request, through
  `msec run routermanager -- …`; read-only subcommands (status, show) are fine. Builds are never published by such scripts.
  They reject unknown, extra or abbreviated arguments with exit 2 before any API call; keep it that way.
  In this repository (the `tools/` paths are relative to the repository root, not to `android/`):
  - `tools/play-remove-ads-product.rb <price>` **changes the store** (creates or updates the one-time product
    `remove_ads`) and has no dry-run mode of its own. Without an argument it only reads and prints the product. It
    takes at most one argument, a USD price such as `2.99`; anything else (a second argument, `dry_run:true`,
    `--dry-run`) exits 2 before any API call. Use the lane instead:
    `scripts/release.sh android product price:<P> dry_run:true` (read-only), then without `dry_run`.
  - `tools/play-remove-ads-sale.rb <offer-id> <percent> <start> <end>` / `<offer-id> off` **changes the store**
    (creates, activates or deactivates a discount offer of `remove_ads`) and has no dry-run mode. Without arguments it
    only lists the offers. Any other argument shape exits 2 before any API call. See `store/README.md`.
  - `tools/publish_apk.sh` only copies a debug APK into a local or Google Drive folder; it does not touch Play.
  - No standalone script uploads a build or commits a Play edit; builds reach Play only through `scripts/release.sh`.
- Deploy only through the fastlane lanes below. No manual uploads, no ad-hoc `curl`/API calls to Play or App Store Connect.
- `fastlane/msec.rb` is an identical copy of `~/dev/mobile-secrets/templates/fastlane/msec.rb`. Do not edit it here.

### Local build and test (no secrets needed)

```bash
bundle install                          # once
bundle exec fastlane android test       # :app:testDebugUnitTest + :app:lintDebug
```

Day-to-day Gradle/Xcode work (debug builds, unit tests) needs no secrets. Build and test locally first: this repository
has no GitHub Actions workflows, so nothing else checks a change.

### Standard lanes

| Command | What it does |
|---|---|
| `bundle exec fastlane android test` | Local unit tests and lint. No secrets. |
| `scripts/release.sh android build` | Checks the environment, writes the Firebase config, builds the signed release AAB, verifies its signing certificate against `ANDROID_UPLOAD_CERT_SHA256`. Uploads nothing to Play; without `dry_run:true` the build uploads the R8 mapping file to Crashlytics. |
| `scripts/release.sh android deploy track:internal dry_run:true` | test → build → read-only Play access check → Play validation of the AAB (`validate_only`, only if the versionCode is new). Publishes nothing. |
| `scripts/release.sh android deploy track:internal` | test → build → **real upload** to the track. Only on the owner's explicit request. |

This app has no iOS lanes. Other lanes in `fastlane/Fastfile` are project-specific
or aliases of these; read their `desc` before using them.

Project-specific lanes (all through `scripts/release.sh android …`):

| Lane | What it does |
|---|---|
| `check_access` | Read-only check of the Play service-account key and of its access to the app; fails on any authentication, permission or network error. |
| `internal` / `closed` | Aliases of `deploy track:internal` / `deploy track:alpha`; both accept `dry_run:true`. |
| `promote from:internal to:alpha\|production [source_status:draft] [dry_run:true]` | Moves a release between tracks without a rebuild. The source release is the `completed` one on `from` (`source_status:` picks another status); its status on `to` is `RELEASE_STATUS` (default `completed`). `dry_run:true` only validates the move in Play (`validate_only`). **Publishes** otherwise. |
| `metadata [dry_run:true]` | Uploads the store listing texts and graphics from `fastlane/metadata`. `dry_run:true` only validates the change in Play (`validate_only`). **Publishes** otherwise. |
| `product price:1.99 [dry_run:true]` | Creates or updates the one-time product `remove_ads` (`tools/play-remove-ads-product.rb`). `dry_run:true` only reads and prints the product. **Publishes** otherwise, also without `price:` (the price is then `1.99`). |

Release status: the app is live in production (checked 2026-12-18), so uploads use `release_status: completed`. Set
`RELEASE_STATUS=draft` in the environment to upload a draft instead. Before a release raise `versionCode` /
`versionName` in `android/app/build.gradle.kts`: Play rejects a versionCode that is not above the published one.

Gradle guard: `checkReleaseConfig` fails a release build that has test AdMob ids, no `app/google-services.json` or no
upload key. `-PallowTestAds` skips it for a local check of the R8 build, which must never be uploaded. That build is debug-signed
only when there is no upload signing config: with `ANDROID_UPLOAD_*` in the environment or a legacy
`keystore.properties` it is signed with the upload key even with the flag.

Before pushing a change that touches the build, signing, versions or fastlane, run:

```bash
scripts/release.sh android deploy track:internal dry_run:true
```

### Where the secrets live

Infisical project **Main**, environment `prod` (the project id is in `~/dev/mobile-secrets/bin/msec`; this repository is
public, so ids, key paths and fingerprints are not written here):

| Path | Contents |
|---|---|
| `/shared/google-play` | Play service account (one for all apps) |
| `/apps/routermanager/android` | package name, upload keystore, its passwords and alias, upload certificate SHA-256 |
| `/apps/routermanager/firebase` | `google-services.json` (base64) |

There is no `/apps/routermanager/config` folder: the AdMob ids are not secrets and are committed in
`android/app/src/release/res/values/ads.xml`.

The registry of every secret (Infisical path, origin, expiry, how to recover it) is `~/dev/mobile-secrets/registry.toml`;
the standard is `~/dev/mobile-secrets/docs/standard.md`. A new secret goes into the registry first, then into Infisical.
Adding or rotating secrets is the owner's job: propose the change, do not do it yourself.

### Fallbacks (not the normal path)

- This repository has no GitHub Actions workflows; do not add a deploy workflow.
- **Legacy `android/keystore.properties` signing** is used by Gradle only when
  `ANDROID_UPLOAD_KEYSTORE_PATH` is not set, i.e. for a manual `./gradlew` build, and it logs a warning. Deploy lanes
  never use it: they fail without the Infisical environment. Do not extend this fallback or depend on it.

### Troubleshooting

| Symptom | What to do |
|---|---|
| `Missing in the environment: …` | The lane was started without secrets. Run it through `scripts/release.sh`, not `bundle exec fastlane` directly. |
| Infisical asks to log in / returns 401 / no secrets injected | The session expired. Ask the owner to run `infisical login`; do not look for tokens yourself. |
| `msec` not found | `git clone` the owner's `mobile-secrets` repository into `~/dev/mobile-secrets` (the script falls back to `~/dev/mobile-secrets/bin/msec`), or set `MSEC=/path/to/msec`. |
| `… is not git-ignored (or is already tracked)` | Add the Firebase config path to `.gitignore` and `git rm --cached` it. Never commit the file to make the error go away. |
| `Invalid dry_run value …` | The `dry_run:` option is misspelled. Nothing was uploaded; rerun with `dry_run:true` (or without the option only if the owner asked for a real upload). |
| `Unknown option "…" for this lane. Supported options: …` | The lane got a `key:value` it does not support (usually a typo). Nothing was uploaded; use one of the listed options. If the option is new, add it to the lane's `Msec.lane_options!` list; never remove the check. |
| `Option "…" is not understood: the dry-run option is spelled exactly dry_run:true` | A variant such as `dryRun:true` / `dryrun:true` was passed. Nothing was uploaded; rerun with `dry_run:true`. |
| `release.sh: …` (exit code 2), e.g. options not supported / not in `key:value` form / key repeated | `scripts/release.sh` refused the arguments before starting fastlane, so nothing ran. Use `[platform] lane key:value …` only; no `--options`. |
| `… is a symlink; refusing to write a Firebase config through a link` | The Firebase config path (or a directory above it) is a symlink. Remove the link; the lane writes a regular file there. Do not point the path elsewhere. |
| `… is not fully signed` / `failed signature verification` / `different signers` | **Stop and report to the owner.** The AAB has entries without a valid signature, was changed after signing, or has more than one signer. Rebuild with `scripts/release.sh android build`; never upload such a bundle or bypass `Msec.verify_aab!`. |
| `Cannot verify the AAB signature: … JDK 11+ is required` | `Msec.verify_aab!` runs a small Java verifier with `java` (`$JAVA_HOME/bin/java` if set). Use the JDK the Android build uses. |
| `… is signed with the wrong key` (fingerprint mismatch) | **Stop and report to the owner.** The AAB was not signed with the upload keystore from Infisical (wrong keystore, debug key or the legacy fallback). Do not "fix" it by changing `ANDROID_UPLOAD_CERT_SHA256`, by editing or skipping `Msec.verify_aab!`, or by re-signing by hand. |
| `google-services.json is for X, not for com.usharik.routermanager` | The Firebase secret in Infisical belongs to another app. Stop and report it. |
| Dry run says the validation upload was skipped | The versionCode is not above the published one. That is expected for an unchanged version; bump the version if you need Play to validate the bundle. |
| Play API error in the access check (`check_access` or a dry run fails) | 401 / `invalid_grant`: the service-account key itself is not accepted (authentication). 403: the key works, but the account has no access to `com.usharik.routermanager` (Play Console → Users and permissions). Anything else is the network or the API. In every case report it to the owner; do not create or request another key. |
