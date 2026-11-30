# Unpackr

Unpackr is an Android application for inspecting, unpacking, and extracting flashable partition images (`boot.img`, `init_boot.img`, `vbmeta.img`, `vendor_boot.img`, `super.img`, `system.img`, etc.) directly on Android devices.

The entire container parser, Protobuf payload decoder, and block reconstruction engine is written in **Kotlin and JVM libraries** (with no custom C/C++ NDK code, using `zstd-jni` for Zstandard-compressed A/B payload chunks).

---

## Key Features & Technical Highlights

- **Kotlin/JVM Engine with No Custom NDK Code**: Runs inside the standard Android application sandbox using NIO channels (`FileChannel`, `ByteBuffer`) and pure/JVM decoders (`commons-compress`, `tukaani-xz`, `brotli-dec`, `lz4-java`, `zstd-jni`).
- **Google Drive & Fastest Server HTTP Range Inspection**: Resolves public Google Drive file links automatically (`GoogleDriveResolver`, handling large-file confirmation HTML forms), benchmarks DNS IP latency (TCP RTT), and races supported Xiaomi CDN mirrors (`FastestServerResolver`) before inspecting remote OTA `.zip` packages via HTTP `Range` requests without downloading the full archive first.
- **Multi-Stream ROM Downloader**: Integrated **Downloads** tab featuring 4-stream parallel HTTP Range downloading (`RomDownloader`), live progress bars with speed (`MB/s`) and ETA, **Pause / Resume / Cancel** controls, and direct **Download Full Original ROM** handoff from the Archive Inspector.
- **Scoped Public Downloads Storage**: Extracted partition images are saved directly to `/sdcard/Download/Unpackr/<archive_name>/` and full ROM downloads to `/sdcard/Download/Unpackr/` via `MediaStore.Downloads` without requiring broad storage permissions (`MANAGE_EXTERNAL_STORAGE`).
- **Pre-Operation Storage Estimation**: Checks available internal storage via `StatFs` (`StorageHelper`) before starting downloads or partition extractions and warns when free space is insufficient.
- **3-Tab Interface & Persistent History**: Navigation across **Home**, **History**, and **Downloads**, backed by Jetpack DataStore (`UnpackrPreferences`) with persistable SAF URI access and long-press multi-select (**Select All** and individual selection) to delete history entries.
- **Material 3, Dynamic Monet & Android 16 Motion**: Uses a dynamic Monet color scheme (`dynamicLightColorScheme` / `dynamicDarkColorScheme`), Android 12+ dynamic Monet splash screen (`Theme.App.Starting`), official Google Material `Archive` adaptive & themed monochrome icons, expressive spring animations, native Predictive Back gestures, and confirmation dialogs for exiting or cancelling inspections/extractions.
- **Unified Partition Selection**: Lists all detected partitions with search filtering, **Select All**, and contextual **Clear Selection** when all partitions are selected.
- **High-Speed Inspection Engine**: Deferred Protobuf operation parsing, head/tail pre-buffering, and positional ZIP32/ZIP64 Central Directory indexing.
- **Cryptographic Verification**: Verifies block-level and partition-level SHA-256 hashes against embedded payload manifests when available (with optional Strict Mode).
- **Background Extraction Service**: Long-running extraction tasks run inside an Android Foreground Service (`ExtractionService`) with progress notifications.

---

## Supported Formats & Architecture

| Container Format | Key Signatures / Structure | Extraction Pipeline |
| :--- | :--- | :--- |
| **Android A/B Payload** | `CrAU` (`payload.bin`, OTA `.zip`) | Custom Protobuf wire decoder (`PayloadProto.kt`), extent-based block mapping, chunk decompression (`REPLACE`, `REPLACE_BZ` / BZIP2, `REPLACE_XZ` / XZ, `ZSTD`, `ZERO` / `DISCARD`), per-operation & partition SHA-256 verification. |
| **Android Sparse Images** | `0xED26FF3A` (`SPARSE_HEADER_MAGIC`) | Resolves `CHUNK_TYPE_RAW`, `FILL`, `DONT_CARE`, and `CRC32` chunks to reconstruct standard unsparse raw `.img` files. |
| **Dynamic Partitions (`super.img`)** | `0x616C0D41` (`LP_METADATA_GEOMETRY_MAGIC`) | Parses `liblp` metadata tables, partition descriptor groups, and extent maps from raw or sparse `super.img`. Assembles logical partitions (`system`, `vendor`, `product`, `odm`, `system_ext`, etc.). |
| **Fastboot Factory ZIP / ZIP64** | `PK\x03\x04` / `PK\x01\x02` (ZIP32/ZIP64) | Positional ZIP32/ZIP64 Central Directory parser with nested `image-*.zip` support and Zip-Slip path traversal verification. |
| **Fastboot TGZ / TAR Archives** | `.tgz`, `.tar.gz`, `.tar` | Stream-optimized GZIP decompressor and POSIX USTAR record parser with early-stop inspection. |
| **Android Block OTA (`new.dat`)** | `*.transfer.list` + `*.new.dat[.br/.xz]` | Decodes `new`, `zero`, and `erase` transfer commands, decompresses Brotli (`brotli-dec`) or XZ streams, and writes block extents into raw images. |
| **Samsung Odin Archives** | POSIX USTAR (`.tar` / `.tar.md5`) | Parses USTAR headers and streams LZ4 frame decompression (`.img.lz4`) and sparse images directly to storage. |
| **Encrypted Vendor Containers** | Oppo/Realme `.ozip`, Huawei `UPDATE.APP`, LG `.kdz` | Diagnostic probe identifies vendor-encrypted packages and explains why they cannot be decrypted on-device without vendor tools. |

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
       FileChannelSource (NIO)                       + GoogleDriveResolver / FastestServerResolver
                 │                                             │
                 └──────────────────────┬──────────────────────┘
                                        │
                                        ▼
                             FormatDetector (Probing)
                                        │
         ┌──────────────────────────────┼──────────────────────────────┐
         ▼                              ▼                              ▼
  AbPayloadHandler              SuperImageHandler              SamsungTarHandler
  (CrAU Engine)                (liblp Metadata Engine)         (TAR + LZ4 Frame)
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
                                                 (/sdcard/Download/Unpackr/)
```

### IO & Memory Efficiency
Unpackr avoids buffering entire firmware archives in RAM:
- Reads are performed through targeted byte windows using NIO channels (`FileChannel`) and bounded `ByteBuffer` windows.
- Archive structures (ZIP Central Directory, Protobuf headers, `liblp` geometry, TAR records) are indexed positionally without scanning every intervening byte.
- Streamed decompressors write to staged files before exporting cleanly to `/sdcard/Download/Unpackr/` via `MediaStore`.

---

## Project Structure

```
unpackr/
├── .github/
│   ├── signing/
│   │   └── ci-signing.bin                   # Deterministic PKCS12 binary keystore for CI updates
│   └── workflows/
│       └── build-apk.yml                    # Automated CI workflow running tests & Release APK build
├── app/
│   ├── build.gradle.kts                     # App module configuration & dependencies
│   ├── proguard-rules.pro                   # Release shrinking & ProGuard keep rules
│   └── src/
│       ├── main/
│       │   ├── AndroidManifest.xml          # Service, FileProvider, Predictive Back & permissions
│       │   ├── java/com/unpackr/
│       │   │   ├── MainActivity.kt          # Entry point, Monet splash, Predictive Back & routing
│       │   │   ├── engine/
│       │   │   │   ├── detector/
│       │   │   │   │   └── FormatDetector.kt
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
│       │   │   │   ├── model/
│       │   │   │   │   └── Models.kt
│       │   │   │   ├── payload/
│       │   │   │   │   └── PayloadProto.kt
│       │   │   │   ├── source/
│       │   │   │   │   ├── FastestServerResolver.kt
│       │   │   │   │   ├── FirmwareSource.kt
│       │   │   │   │   ├── GoogleDriveResolver.kt
│       │   │   │   │   └── HttpFirmwareSource.kt
│       │   │   │   └── zip/
│       │   │   │       └── ZipReader.kt     # Positional ZIP32 & ZIP64 reader
│       │   │   ├── service/
│       │   │   │   └── ExtractionService.kt # Foreground extraction worker
│       │   │   ├── ui/
│       │   │   │   ├── screens/             # Jetpack Compose screens & tabs
│       │   │   │   ├── theme/               # Material 3, dynamic Monet & expressive motion
│       │   │   │   └── viewmodel/
│       │   │   │       └── UnpackrViewModel.kt
│       │   │   └── util/
│       │   │       ├── PublicDownloadsHelper.kt # MediaStore export & folder listing
│       │   │       ├── RomDownloader.kt         # Multi-stream HTTP downloader
│       │   │       ├── StorageHelper.kt         # StatFs free-space estimation
│       │   │       └── UnpackrPreferences.kt    # DataStore history & options persistence
│       │   └── res/                         # Adaptive Monet icons, splash, strings & themes
│       └── test/
│           └── java/com/unpackr/
│               ├── engine/
│               │   └── UnpackrEngineTest.kt
│               └── util/
│                   └── RecentPersistenceAndDownloadsTest.kt
├── build.gradle.kts                         # Root build script
├── gradle/                                  # Gradle version catalog & wrapper
├── metadata.json                            # AI Studio project metadata
├── settings.gradle.kts                      # Gradle settings
└── README.md
```

---

## Building from Source

### Prerequisites
- JDK 17+
- Android SDK (`minSdk = 29`, `targetSdk = 36`, `compileSdk = 36.1`)
- Gradle 9.x

### Build Release APK
To build a signed release APK locally with your own keystore:
```bash
export KEYSTORE_PATH="/path/to/your/upload-keystore.jks"
export STORE_PASSWORD="your-keystore-password"
export KEY_ALIAS="upload"
export KEY_PASSWORD="your-key-password"

gradle :app:assembleRelease
```
The compiled release APK is output to:
`app/build/outputs/apk/release/app-release.apk`

### Run Unit Tests
```bash
gradle :app:testDebugUnitTest
```

---

## Continuous Integration (GitHub Actions)

`.github/workflows/build-apk.yml` automates testing and APK builds:
1. Restores the repository's deterministic PKCS12 signing binary (`.github/signing/ci-signing.bin`) by default so CI updates install cleanly over previous builds without uninstalling, or decrypts/loads a private release keystore via `KEYSTORE_ENC_PASSWORD` (for `.github/signing/release-signing.bin.enc`), `KEYSTORE_BASE64`, `STORE_PASSWORD`, `KEY_ALIAS`, and `KEY_PASSWORD` in GitHub Secrets.
2. Runs `gradle :app:testDebugUnitTest`.
3. Builds the signed **Release APK** (`gradle :app:assembleRelease`) and prints certificate fingerprints via `apksigner`.
4. Uploads the APK as a workflow artifact and attaches it to GitHub Releases on version tags (`v*`).

---

## Security & Scoped Storage

- **Storage Access Framework (SAF) & MediaStore**: Complies with Android Scoped Storage without requesting `MANAGE_EXTERNAL_STORAGE` or broad media permissions.
- **Path Traversal Protection**: Archive entry names and export paths are sanitized against Zip-Slip directory traversal.
- **Integrity Validation**: SHA-256 verification digests are computed against payload manifests when available.

---

## License

Licensed under the Apache License 2.0. Format handlers were implemented from publicly available AOSP specifications.
