# Unpackr

Unpackr is an Android application for inspecting, unpacking, and extracting flashable partition images (`boot.img`, `init_boot.img`, `vbmeta.img`, `vendor_boot.img`, `super.img`, `system.img`, etc.) directly on Android devices.

The entire container parser, Protobuf payload decoder, and block reconstruction engine is written in **Kotlin and pure JVM libraries** (with no custom C/C++ NDK code, using `zstd-jni` for Zstandard-compressed A/B payload chunks).

---

## Key Features & Technical Highlights

- **Kotlin/JVM Engine with No Custom NDK Code**: Runs inside the standard Android application sandbox using NIO channels (`FileChannel`, `ByteBuffer`) and JVM decoders.
- **Fastest Server Selection & HTTP Range Streaming**: Automatically benchmarks DNS IP latency (TCP RTT) and races supported CDN mirrors concurrently (`FastestServerResolver`) before inspecting remote OTA `.zip` URLs via HTTP `Range` requests—avoiding full downloads just to list partitions.
- **Multi-Stream ROM Downloader**: Integrated **Downloads** tab featuring 4-stream parallel HTTP Range downloading (`RomDownloader`), live progress bars with speed (`MB/s`) and ETA, **Pause / Resume / Cancel** controls, and direct handoff from the Archive Inspector (**Download Full ROM**).
- **Scoped Public Downloads Storage**: Extracted partition images are saved directly to `/sdcard/Download/Unpackr/<archive_name>/` and full ROM downloads to `/sdcard/Download/Unpackr/` via `MediaStore.Downloads` without requiring broad storage permissions (`MANAGE_EXTERNAL_STORAGE`).
- **Pre-Operation Storage Estimation**: Checks available internal storage via `StatFs` (`StorageHelper`) before downloading ROMs or extracting partitions and warns if free space is insufficient.
- **3-Tab Interface & Persistent History**: Clean navigation across **Home**, **History**, and **Downloads**, backed by Jetpack DataStore (`UnpackrPreferences`) with persistable SAF URI access and long-press multi-select (**Select All** / individual selection) to delete history entries.
- **Safety & Back Navigation Guards**: Prevents accidental exits with confirmation dialogs when cancelling an active inspection, aborting extraction, or leaving from the Home tab.
- **Unified Partition Selection**: Lists all detected partitions cleanly with search filtering, **Select All**, and contextual **Clear Selection** once all partitions are selected.
- **High-Speed Inspection Engine**: Deferred Protobuf operation parsing, head/tail pre-buffering, and positional ZIP32/ZIP64 Central Directory indexing.
- **Cryptographic Verification**: Automatically verifies block-level and partition-level SHA-256 hashes against embedded payload manifests when available.
- **Background Extraction Service**: Long-running extraction tasks run inside an Android Foreground Service (`ExtractionService`) with notification progress updates.
- **Material 3 & Dynamic Monet UI**: Uses official Google Material `Unarchive` adaptive & themed monochrome icons and an Android 12+ dynamic Monet splash screen (`Theme.App.Starting`).

---

## Supported Formats & Architecture

| Container Format | Key Signatures / Structure | Extraction Pipeline |
| :--- | :--- | :--- |
| **Android A/B Payload** | `CrAU` (v2), `payload.bin`, OTA ZIP | Custom Protobuf wire decoder (`update_metadata.proto`), extent-based block mapping, chunk decompression (LZ4, ZSTD, BZIP2, XZ), per-operation SHA-256 validation. |
| **Android Sparse Images** | `0xED26FF3A` (`SPARSE_HEADER_MAGIC`) | Resolves `CHUNK_TYPE_RAW`, `CHUNK_TYPE_FILL`, and `CHUNK_TYPE_DONT_CARE`. Reconstructs standard unsparse raw block images. |
| **Dynamic Partitions (`super.img`)** | `0x616C0D41` (`LP_METADATA_GEOMETRY_MAGIC`) | Parses `liblp` metadata tables, partition descriptor groups, and extent maps. Assembles contiguous or sparse logical partitions (`system`, `vendor`, `product`, `odm`, `system_ext`). |
| **Fastboot Factory ZIP / ZIP64** | `PK\x03\x04` / `PK\x01\x02` (ZIP32/ZIP64) | Positional Zip64 Central Directory parser with nested `image-*.zip` discovery and anti-Zip-Slip path traversal verification. |
| **Fastboot TGZ / TAR Archives** | `.tgz`, `.tar.gz`, POSIX USTAR | Stream-optimized GZIP decompressor and USTAR record parser with early-stop inspection to save network data. |
| **Android Block OTA (`new.dat.br`)** | `*.transfer.list` + `system.new.dat[.br/.xz]` | Decodes transfer list commands (`new`, `erase`, `zero`), decompresses Brotli (`brotli-dec`) or XZ streams, and re-orders sparse block extents into linear disk images. |
| **Samsung Odin Archives** | USTAR POSIX TAR (`.tar` / `.tar.md5`) | Parses 512-byte USTAR record headers and streams LZ4 frame decompression (`.img.lz4`) directly to storage. |
| **Proprietary Vendor Archives** | OFP (Oppo/Realme), OZIP, NB0, PAC | Diagnostic probe identifies the container, explains vendor encryption constraints, and recommends desktop tools. |

---

## Architecture Overview

```
                          ┌──────────────────────────┐
                          │   FirmwareSource (NIO)   │
                          └─────────────┬────────────┘
                                        │
                 ┌──────────────────────┴──────────────────────┐
                 ▼                                             ▼
       UriFirmwareSource (SAF)                       HttpFirmwareSource (Range)
       LocalFileSource (NIO)                         + FastestServerResolver
                 │                                             │
                 └──────────────────────┬──────────────────────┘
                                        │
                                        ▼
                             FormatDetector (Probing)
                                        │
         ┌──────────────────────────────┼──────────────────────────────┐
         ▼                              ▼                              ▼
  AbPayloadHandler              SuperImageHandler              SamsungTarHandler
  (CrAU v2 Engine)             (liblp Metadata Engine)         (TAR + LZ4 Frame)
         │                              │                              │
         └──────────────────────────────┼──────────────────────────────┘
                                        │
                                        ▼
                           FirmwareHandler (Flow API)
                                        │
                 ┌──────────────────────┴──────────────────────┐
                 ▼                                             ▼
       ExtractionService (Worker)                     UnpackrViewModel
                 │                                     + RomDownloader / DataStore
                 ▼                                             ▼
      System Notification                           Jetpack Compose UI
                                                 (/sdcard/Download/Unpackr/<zip>/)
```

### IO & Memory Efficiency
Unpackr avoids buffering entire archives in RAM:
- Reads are performed through targeted byte windows using NIO channels and bounded buffers.
- Archive structures (ZIP Central Directory, Protobuf headers, TAR records) are indexed positionally from the source without scanning every intervening byte.
- Streamed decompressors pipe directly into staged files before exporting cleanly to public storage via `MediaStore`.

---

## Project Structure

```
unpackr/
├── .github/
│   └── workflows/
│       └── build-apk.yml                    # Automated CI workflow building debug & release APKs
├── app/
│   ├── build.gradle.kts                     # App module configuration & dependencies
│   └── src/
│       ├── main/
│       │   ├── AndroidManifest.xml          # Service declarations, launcher theme & permissions
│       │   ├── java/com/unpackr/
│       │   │   ├── MainActivity.kt          # Entry point, splash screen, back guards & screen routing
│       │   │   ├── engine/
│       │   │   │   ├── detector/
│       │   │   │   │   └── FormatDetector.kt
│       │   │   │   ├── model/
│       │   │   │   │   └── Models.kt
│       │   │   │   ├── payload/
│       │   │   │   │   └── PayloadProto.kt
│       │   │   │   ├── handler/
│       │   │   │   │   ├── FirmwareHandler.kt
│       │   │   │   │   ├── AbPayloadHandler.kt
│       │   │   │   │   ├── FastbootTarHandler.kt
│       │   │   │   │   ├── FastbootZipHandler.kt
│       │   │   │   │   ├── NewDatHandler.kt
│       │   │   │   │   ├── SamsungTarHandler.kt
│       │   │   │   │   ├── SparseImageHandler.kt
│       │   │   │   │   ├── SuperImageHandler.kt
│       │   │   │   │   └── UnsupportedAndSpecializedHandlers.kt
│       │   │   │   ├── source/
│       │   │   │   │   ├── FirmwareSource.kt
│       │   │   │   │   ├── HttpFirmwareSource.kt
│       │   │   │   │   └── FastestServerResolver.kt
│       │   │   │   └── zip/
│       │   │   │       └── ZipReader.kt     # Positional ZIP32 & ZIP64 reader
│       │   │   ├── service/
│       │   │   │   └── ExtractionService.kt # Foreground extraction worker
│       │   │   ├── util/
│       │   │   │   ├── PublicDownloadsHelper.kt # MediaStore export & subfolder listing
│       │   │   │   ├── RomDownloader.kt         # Multi-stream HTTP downloader
│       │   │   │   ├── StorageHelper.kt         # StatFs free-space estimation
│       │   │   │   └── UnpackrPreferences.kt    # DataStore history & options persistence
│       │   │   └── ui/
│       │   │       ├── screens/             # Jetpack Compose screens & tabs
│       │   │       ├── theme/               # Material 3 & dynamic Monet color theme
│       │   │       └── viewmodel/           # UnpackrViewModel state management
│       │   └── res/                         # Adaptive/Monet icons, splash, strings & themes
│       └── test/                            # JVM unit tests
├── build.gradle.kts                         # Root build script
├── gradle/                                  # Gradle version catalog & wrapper
└── README.md
```

---

## Building from Source

### Prerequisites
- Android Studio Ladybug / Meerkat or standalone JDK 17+
- Android SDK with Platforms 29 through 36 (`minSdk = 29`, `targetSdk = 36`)
- Gradle 8.11+ / 9.x

### Build Release APK
To build a signed release APK:
```bash
export KEYSTORE_PATH="/path/to/your/upload-keystore.jks"
export STORE_PASSWORD="your-keystore-password"
export KEY_PASSWORD="your-key-password"

gradle :app:assembleRelease
```
The compiled release APK will be located at:
`app/build/outputs/apk/release/app-release.apk`

### Run Unit Tests
Unpackr includes JVM unit tests covering Protobuf decoding, sparse/super/ZIP engine parsing, DataStore persistence, and download folder mapping:
```bash
gradle :app:testDebugUnitTest
```

---

## Continuous Integration (GitHub Actions)

This repository includes a GitHub Actions workflow (`.github/workflows/build-apk.yml`) that:
1. Reuses the project's consistent keystore (`debug.keystore.base64`) by default so updates install cleanly without uninstalling, or signs with a private release keystore when `KEYSTORE_BASE64`, `STORE_PASSWORD`, `KEY_ALIAS`, and `KEY_PASSWORD` are set in GitHub Secrets.
2. Runs the unit test suite on pushes and pull requests.
3. Compiles the **Release APK**.
4. Uploads the generated APK as a workflow artifact and attaches it to GitHub Releases on version tags (`v*.*.*`).

---

## Security & Scoped Storage

- **Storage Access Framework (SAF) & MediaStore**: Adheres to Android Scoped Storage without requesting `MANAGE_EXTERNAL_STORAGE` or broad media permissions.
- **Path Traversal Protection**: Archive entry names and export paths are sanitized against Zip-Slip directory traversal.
- **Integrity Validation**: SHA-256 verification digests are computed against payload manifests when available.

---

## License

Licensed under the Apache License 2.0. Format handlers were implemented from publicly available AOSP specifications.
