# Neblium

Neblium is a private, fast Android browser with a built-in cookie checker for
**Roblox, Cursor, Netflix and Claude**. It is an original native Android app
(Kotlin + WebView, Material 3) — not a port of the desktop Helium/Chromium
project, which has no Android build target.

Package: `official.neblium.browse` · Min Android 8.0 (API 26)

## Features

### Browser
- Multiple WebView tabs with a tab switcher, new-tab page and per-tab history
- DuckDuckGo search from the address bar and the start page
- Privacy shield: blocks common analytics/ad hosts, with a live blocked counter
- Downloads through Android's DownloadManager
- Bottom navigation: Back, Forward, Tabs, Checker, Menu
- Custom animated nebula start page and a matching adaptive launcher icon

### Cookie Checker
- Import a **ZIP** (folders and nested archives are scanned) or pick multiple
  `.txt` / `.json` cookie exports. **Every file is checked separately.**
- Also accepts raw `Cookie:` headers, EditThisCookie / Cookie-Editor JSON,
  Netscape `cookies.txt`, JSON dictionaries and bare session tokens
- Platform auto-detection: a mixed ZIP is checked for every platform it contains
- **Live check board** with running counters for premium, free, hits, invalid,
  dead and errors, plus a row per file showing its session number
- **Results window** when a run finishes, grouping premium, free and hit sessions
- Every checked cookie keeps a stable **Session 1, Session 2, …** label that
  survives tab switches, Direct/Open and leaving the checker
- Result cards show account details:
  - **Roblox** — username, display name, Roblox ID, Robux, Premium, created date
  - **Cursor** — email, name, plan, billing cycle, user ID
  - **Netflix** — plan, streams, quality, country, membership status, email
  - **Claude** — email, name, organization, plan
- **Use cookie** pins the session at the top of the checker, with its session
  number and subscription plan
- **Direct** pins the session and opens the site already signed in
- **Copy** copies the full cookie header
- Pinned cookies survive app restarts and stay active until you log out on the
  site, clear them, or replace them with another session

### Updates
- Checks `https://api.github.com/repos/gabcodes19-qpp/Neblium/releases/latest`
- In-app update banner + dialog with the release notes and a download button
- Notification with the new features listed
- Downloads the signed APK and opens Android's installer
- Same release key every build, so updates install over older versions

## Checking API endpoints

| Platform | Validation | Details |
|----------|------------|---------|
| Roblox | `users.roblox.com/v1/users/authenticated` | `economy.roblox.com/v1/users/{id}/currency`, `premiumfeatures.roblox.com/v1/users/{id}/validate-membership`, `users.roblox.com/v1/users/{id}` |
| Cursor | `cursor.com/api/usage-summary` (401 = dead) | `cursor.com/api/auth/me` for email when available |
| Netflix | `netflix.com/YourAccount` HTML | `countryOfSignup`, `membershipStatus`, plan/streams/quality fields |
| Claude | `claude.ai/api/organizations` | `claude.ai/api/account` for email/name when available |

Required cookies: `.ROBLOSECURITY`, `WorkosCursorSessionToken`, `NetflixId`,
`sessionKey`.

## Build

The APK is built and published by GitHub Actions (`.github/workflows/android.yml`):

- JDK 17, Gradle 8.9, AGP 8.7.3, Kotlin 2.0.21
- `compileSdk 35`, `targetSdk 34`, `minSdk 26`
- Version: `1.0.<GitHub run number>` (version code = run number)
- Every push to `main` builds a signed APK, verifies it with `apksigner`, and
  publishes a GitHub Release with `Neblium.apk` + SHA-256

### Signing secrets

The workflow expects four repository secrets:

| Secret | Value |
|--------|-------|
| `KEYSTORE_BASE64` | base64 of `release.jks` |
| `KEYSTORE_PASSWORD` | keystore password |
| `KEY_ALIAS` | key alias |
| `KEY_PASSWORD` | key password |

The signing key must never change: Android only installs an update over an
existing app when the signature matches. Keep an offline backup of `release.jks`
and the passwords. The keystore is git-ignored and removed from the runner after
each build.

To build locally, open the project in Android Studio (or install Gradle 8.9) and
provide `KEYSTORE_FILE`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD` as
environment variables to produce a signed release build.

## Project layout

```
app/src/main/
├── assets/newtab.html                  animated start page
├── java/official/neblium/browse/
│   ├── MainActivity.kt                 browser, tabs, menu, updates
│   ├── CheckerActivity.kt              ZIP/files/paste imports, live checking
│   ├── CheckerAdapter.kt               pinned card + result cards
│   ├── Checkers.kt                     Roblox/Cursor/Netflix/Claude validation
│   ├── CookieParser.kt                 all supported cookie formats
│   ├── CookieStore.kt                  pinned sessions + WebView CookieManager
│   ├── Models.kt                       platforms, cookies, results
│   └── UpdateManager.kt                GitHub Releases + installer
└── res/                                Material 3 theme, layouts, icons
```

## Notes

- Only check accounts you own.
- Neblium does not upload cookie files anywhere; checks go directly to the
  platform APIs from your device.
