# Android Web2APK Template

A lightweight, production-ready native Android WebView wrapper template built with **Kotlin** and **Android Gradle Plugin (AGP) 9.0+**. Turn any local dev server or web application into a minimal-footprint Android APK without Material Design bloat.

![Android API](https://img.shields.io/badge/API-26%2B%20(Target%2037)-3DDC84?logo=android&logoColor=white)
![Kotlin](https://img.shields.io/badge/Kotlin-Built--in%20AGP%209.0%2B-7F52FF?logo=kotlin&logoColor=white)
![R8](https://img.shields.io/badge/R8-Minify%20%26%20Shrink-blue)
![No Material](https://img.shields.io/badge/UI-AppCompat%20Only-lightgrey)
[![Ko-fi](https://img.shields.io/badge/Ko--fi-Support%20me-FF5E5B?logo=ko-fi&logoColor=white)](https://ko-fi.com/polythron)

---

## Key Features

- **Native Resource Configuration (`config.xml`)** — Configure the application name, startup URL (defaulting to `http://192.168.1.4:3000` with `usesCleartextTraffic="true"`), and caching mode directly in `res/values/config.xml`.
- **Smart Caching & Background Revalidation** — Runs with `LOAD_CACHE_ELSE_NETWORK`, JavaScript, and DOM Storage (`localStorage`) enabled. When online, the app verifies server reachability in the background and refreshes cached assets via `LOAD_DEFAULT` without breaking offline availability. Can be disabled (`LOAD_NO_CACHE`) with a single boolean flag.
- **Resilient Offline Fallback & Auto-Reconnect** — Displays a native offline screen featuring the centered app icon, a cache-aware status description, and a pulsing orange indicator dot. Automatically retries connecting every **2 seconds** while in the foreground and pauses when sent to the background.
- **Native File Export & Downloads (`ACTION_CREATE_DOCUMENT`)** — Intercepts exact filenames from `<a download="...">` attributes (both DOM clicks and programmatic `.click()` / `dispatchEvent` calls), shields `blob:` URLs from premature `URL.revokeObjectURL()`, and saves `blob:`, `data:`, and `http(s):` files via the system file picker. Protected with `@Keep` annotations for R8 safety.
- **Filtered File Import (`<input type="file">`)** — Maps file extensions (e.g., `.csv`, `.xlsx`, `.json`, `.pdf`) and MIME types from the HTML `accept` attribute to Android's native `ACTION_GET_CONTENT` chooser (single and multiple selection).
- **Edge-to-Edge & Dynamic Status Bar Theming** — Implements `WindowInsetsCompat` with a dedicated top bar beneath the system status bar. Reads opaque colors from `<meta name="theme-color">`, `body`, or `html`, observes root theme mutations via `MutationObserver`, smoothly animates color transitions (`ValueAnimator`), and automatically toggles light/dark status bar icons based on luminance.
- **Minimal APK Footprint** — Built purely on `androidx.appcompat` (zero Material Design dependencies), restricts packaged language resources to `pl` and `en`, and enables full R8 code minification and resource shrinking in release builds.

---

## Project Structure

```text
android-web2apk-template/
├── app/
│   ├── build.gradle.kts                                   # SDK 37/26 config, AGP 9.0+ Kotlin, R8 & pl/en locales
│   ├── proguard-rules.pro                                 # ProGuard/R8 rules
│   └── src/main/
│       ├── AndroidManifest.xml                            # Permissions, cleartext traffic & activity config
│       ├── java/com/template/webview/
│       │   └── MainActivity.kt                            # WebView engine, offline loop, JS bridge & Edge-to-Edge
│       └── res/
│           ├── drawable/
│           │   ├── bg_orange_dot.xml                      # Pulsing indicator dot for offline screen
│           │   └── ic_launcher_foreground.xml             # Adaptive launcher foreground icon
│           ├── layout/
│           │   └── activity_main.xml                      # Edge-to-Edge status spacer, WebView & offline layout
│           ├── mipmap-anydpi-v26/
│           │   └── ic_launcher.xml                        # Adaptive app icon definition
│           ├── values/
│           │   ├── colors.xml                             # Base UI palette
│           │   ├── config.xml                             # App name, target URL & cache toggle
│           │   ├── ic_launcher_background.xml             # Adaptive launcher background color
│           │   ├── strings.xml                            # Localized UI and file transfer messages
│           │   └── themes.xml                             # Light AppCompat theme (NoActionBar)
│           ├── values-night/
│           │   └── themes.xml                             # Night AppCompat theme (NoActionBar)
│           └── xml/
│               ├── backup_rules.xml
│               └── data_extraction_rules.xml
├── build.gradle.kts
├── gradle.properties
├── settings.gradle.kts
└── gradlew / gradlew.bat
```

---

## Getting Started

### Prerequisites

- **Android Studio** with support for **AGP 9.0+** and **Gradle 9.1+**
- **JDK 17** or newer
- **Android SDK 37** (`compileSdk = 37`, `targetSdk = 37`, `minSdk = 26`)

### 1. Configure Target URL, App Name & Cache

Edit `app/src/main/res/values/config.xml` to point the wrapper at your web app:

```xml
<resources>
    <!-- Native application name referenced by AndroidManifest.xml -->
    <string name="app_name" translatable="false">Template Webview</string>

    <!-- Target local or remote URL loaded on startup -->
    <string name="app_url" translatable="false">http://192.168.1.4:3000</string>

    <!-- Toggle WebView caching (true = LOAD_CACHE_ELSE_NETWORK with auto-refresh, false = LOAD_NO_CACHE) -->
    <bool name="enable_cache">true</bool>
</resources>
```

### 2. Update Package Name & Application ID

Before publishing, replace `com.template.webview` with your own package identifier in:
1. `app/build.gradle.kts` (`namespace` and `applicationId`)
2. The package directory and declaration in `app/src/main/java/com/template/webview/MainActivity.kt`

### 3. Customize Icons & Messages

- **App Icon:** Replace `app/src/main/res/drawable/ic_launcher_foreground.xml` and `app/src/main/res/values/ic_launcher_background.xml` (or generate new assets via **Image Asset Studio** in Android Studio).
- **UI Messages:** All user-facing strings (offline messages, download/upload toasts) are isolated in `app/src/main/res/values/strings.xml`.

### 4. Production HTTPS Security Note

`AndroidManifest.xml` includes `android:usesCleartextTraffic="true"` out of the box so local HTTP development servers (such as `http://192.168.1.4:3000`) work immediately. If your production app exclusively uses `https://`, set `android:usesCleartextTraffic="false"` before release.

---

## Building a Release APK

Release builds automatically run R8 code shrinking, obfuscation, and unused resource removal:

```bash
./gradlew assembleRelease
```

The generated APK will be located at:

```text
app/build/outputs/apk/release/app-release-unsigned.apk
```

---

## License

This project is provided as an open template. Feel free to adapt and distribute it according to your project's needs.