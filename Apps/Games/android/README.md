# Games Studio — Single Android App (All Games + Future Games)

A single offline-ready Android APK (`GamesStudio.apk`, `com.gamesstudio.app`) that is **100% self-contained** — all games live independently inside `Apps/Games/android/games/`, and **any future game** added there is automatically discovered and bundled.

## Direct Download (Always Latest — No Manual Tag Needed)

Every push to `main` touching `Apps/Games/**` automatically builds `GamesStudio.apk` via GitHub Actions and updates the rolling GitHub Release (`latest-apk`):

- **[Download GamesStudio.apk](https://github.com/shahir-ali-0139/Ideas/releases/latest/download/GamesStudio.apk)**
- [SHA256SUMS.txt](https://github.com/shahir-ali-0139/Ideas/releases/latest/download/SHA256SUMS.txt)

## Adding a Future Game

1. Create a new folder under `Apps/Games/android/games/<YourGame>/` with an `index.html` (optional: `logo.svg`, `favicon.svg`).
2. Optional: set preferred orientation via `<meta name="games-studio-orientation" content="landscape|portrait|auto">` in `index.html` (or add an entry in `Apps/Games/android/games/games.json`).
3. Push to `main`.

The Gradle task `syncGamesLibraryRelease` automatically copies the new game, updates the bundled `games.json` / `games-registry.js`, the portal renders its card automatically, and GitHub Actions publishes the updated `GamesStudio.apk` to the direct download URL above.

## Local Build

```powershell
cd C:\Ideas\Apps\Games\android
.\gradlew.bat exportReleaseApk
```

Output: `Apps\Games\android\app\build\outputs\release-apks\GamesStudio.apk`

## Optional Persistent Release Signing

By default, CI signs with the Android debug keystore so APKs are always immediately installable with zero setup. For consistent in-place upgrades across releases, add these repository secrets under **Settings → Secrets and variables → Actions**:

- `ANDROID_KEYSTORE_BASE64`
- `ANDROID_KEYSTORE_PASSWORD`
- `ANDROID_KEY_ALIAS`
- `ANDROID_KEY_PASSWORD`
