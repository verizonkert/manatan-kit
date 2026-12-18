# manatan-kit

An Android / Kotlin library (`com.manatan.kit:manatan-core`)—similar in ergonomics to Mihon / Usagi extension kits—for reading Manatan v2 extension repositories (`manga.min.json`), verifying `.manatan2` packages, and executing `.manatan2` WebAssembly Component extensions (`manatan:extensions@2.0.0`).

`manatan-core` is packaged as an **Android Library (`.aar`)** with the native Wasmtime JNI runtime (`libmanatan_runtime_jni.so` for `arm64-v8a` and `x86_64`) pre-bundled inside `jniLibs/`. Apps using the library do **not** need Rust or the Android NDK installed.

---

## Extension Source & Repository (`manga.min.json`)

Manatan manga extensions are hosted by [Manatan-Community/extensions](https://github.com/Manatan-Community/extensions) ([https://manatan-community.github.io/extensions/](https://manatan-community.github.io/extensions/)) and distributed via the repository index JSON file:

```text
https://raw.githubusercontent.com/Manatan-Community/extensions/main/manga.min.json
```

`ManatanRepoClient` parses `manga.min.json` into `List<RepoExtensionEntry>` and resolves relative `packageUrl` / `iconUrl` paths automatically.

---

## Using `manatan-core` in Your Android App

### Option 1: Publish to `mavenLocal()`

In this repo:

```powershell
gradle :manatan-core:publishToMavenLocal
```

Then in your app's `settings.gradle.kts`:

```kotlin
dependencyResolutionManagement {
    repositories {
        mavenLocal()
        mavenCentral()
        google()
    }
}
```

And in your app's `build.gradle.kts`:

```kotlin
dependencies {
    implementation("com.manatan.kit:manatan-core:0.1.0")
}
```

### Option 2: Direct AAR / Gradle Module

- Build the `.aar` with `gradle :manatan-core:assembleRelease` (output at `manatan-core/build/outputs/aar/manatan-core-release.aar`).
- Or include `:manatan-core` as a module in your `settings.gradle.kts`.

---

## Quick Start (Kotlin / Android)

```kotlin
val repoUrl = "https://raw.githubusercontent.com/Manatan-Community/extensions/main/manga.min.json"
val repoClient = ManatanRepoClient()

// 1. Fetch repository index
val entries = repoClient.fetchRepository(repoUrl)

// 2. Download & verify .manatan2 (SHA-256 + Ed25519 signature + closed-archive check)
val entry = entries.first()
val pkgFile = File(context.filesDir, "extensions/${entry.id ?: entry.pkgName}.manatan2")
val validatedPkg = repoClient.downloadAndValidate(repoUrl, entry, pkgFile)

// 3. Load into Wasmtime with .cwasm pre-compiled cache
val cwasmCacheDir = File(context.cacheDir, "cwasm")
val runtime = WasmtimeJniRuntime(cacheDir = cwasmCacheDir)
val hostBridge = ManatanHostBridge(validatedPkg)
val instance = runtime.load(validatedPkg, hostBridge)

// 4. Use the Mihon/Usagi-style source API
val source = ManatanMangaSource(
    descriptor = validatedPkg.manifest.sources.first(),
    instance = instance,
    hostBridge = hostBridge,
)

val popular = source.getPopular(page = 1)
val latest = source.getLatest(page = 1)
val search = source.search(query = "one piece", page = 1)
val details = source.getDetails(popular.entries.first())
val chapters = source.getChapters(details)
val pages = source.getPages(details, chapters.first())

// Fetch cover or page image bytes through the host bridge
val coverBytes = details.cover?.let { source.fetchImage(it) }
```

---

## Project Structure

- **`manatan-core/`** — Android Library (`.aar`) containing models, repo reader, Ed25519 validator, host capability bridge (`OkHttp`, `Jsoup`, `CookieStore`, `KeyValueStore`), `ManatanMangaSource`, `WasmtimeJniRuntime`, and bundled `jniLibs/`.
- **`sample-app/`** — Jetpack Compose sample app demonstrating repository browsing, `.manatan2` installation, popular/latest/search grids, details, chapters, and page reader.
- **`manatan-runtime-jni/`** — Rust `wasmtime` Component Model JNI crate bound to `wit/world.wit` (`manatan:extensions@2.0.0`).

---

## Running Tests & Building

```powershell
# Run unit & live repo validation tests
gradle :manatan-core:testDebugUnitTest

# Build release AAR
gradle :manatan-core:assembleRelease

# Publish to local Maven (~/.m2)
gradle :manatan-core:publishToMavenLocal

# Build sample app APK
gradle :sample-app:assembleDebug
```
