# 🛡️ VaultLog

> **Loss-proof logging companion for Firebase Crashlytics.**

[![JitPack](https://jitpack.io/v/Asder-Verse/VaultLog.svg)](https://jitpack.io/#Asder-Verse/VaultLog)
[![License: Apache 2.0](https://img.shields.io/badge/License-Apache_2.0-blue.svg)](LICENSE)

Every log line survives on the device, encrypted. Crashlytics gets a budget-managed subset that never overflows its buffer. The full session log is one lookup away from any crash report.

## 🎬 Watch: How VaultLog Works

https://github.com/user-attachments/assets/bec2ac4f-befa-46c4-b96e-c0ba2dfd4218

An animated 5-minute walkthrough, from the first log line to finding the full log for a crash. [Download in Full HD (98 MB)](https://github.com/Asder-Verse/VaultLog/releases/download/v0.3.0/VaultLog-story-v2.mp4).

---

## 📖 Table of Contents

- ❓ Why
- 🏗️ Architecture
- ⚙️ How It Works
- 🚀 Quick Start (📥 Installation)
- 🔥 Firebase Integration
- 🔍 Retrieving Logs
- 🌐 Backend API
- ⚙️ Configuration
- 🧠 Design Details
- 🧭 Log Priority Under Failure
- 📦 Module Structure
- 📋 Requirements
- 📚 Documentation
- 📄 License

---

## ✨ Features

- 🔒 Encrypted on-device log storage — AES-256-GCM with a non-exportable Android Keystore key
- 🚫 Zero-loss logging by policy — crash-time flushing, bounded loss only on hard process kills
- 📊 Crashlytics-aware budget management — never overflows the 64 KB per-session buffer
- 🔁 Smart non-fatal deduplication — fingerprint-based, 8 slots spent on 8 distinct problems
- 📝 Full session log retrieval via the vaultlog_session_id key on every crash report
- 🌲 Optional Timber tree adapter — existing Timber.* call sites work unchanged
- ⚡ Asynchronous, non-blocking logging pipeline (<50 µs on the caller thread)
- 🧹 Built-in PII redactors — email, card PAN (Luhn-verified), phone; enabled per app at init
- 📦 WorkManager-based upload — automatic for crash/ANR sessions, on-demand otherwise, via a pluggable LogUploader
- 🛠️ Local-only mode — fully functional without Firebase

---

## ❓ Why?

Firebase Crashlytics is an excellent crash reporter, but it is **not** a logging system.

It has several limitations that make production debugging difficult:

| Limitation | Problem |
|------------|---------|
| **64 KB log buffer per session** | Oldest breadcrumbs are silently discarded in chatty sessions. |
| **Logs uploaded only with crash/non-fatal reports** | Buggy sessions without uploads contribute zero diagnostic logs. |
| **Only 8 non-fatal exceptions retained** | Retry loops can consume all available non-fatal slots. |

VaultLog treats **Crashlytics as a crash index**, not the source of truth.

The **device stores everything**.

Crashlytics stores only the pointer.

---

## 🏗️ Architecture

```text
 App code (Logger / Timber / VaultLog API)
      |
      |  fire-and-forget (<50µs, never blocks)
      v

+------------------------- VaultLog --------------------------+

    Async Pipeline
         |
         +----------------------------+
         |                            |
         |                            |
         v                            v
Encrypted Session Store        Crashlytics Budget Manager
(AES-256-GCM)                  (<64KB rolling budget)

         |                            |
         |                            |
         |                     Crashlytics Dashboard
         |                    (report + session id)
         |
         v
Upload Worker
(gzip + retry)
         |
         v
Diagnostics Backend
(full session logs)

         ^
         |
On-call Engineer
(fetch using session id)
```

---

## ⚙️ How It Works

<img width="8192" height="1729" alt="VaultLog Library Async-2026-07-08-055223" src="https://github.com/user-attachments/assets/5df8279e-e2d6-4f61-922a-7268c8422677" />


### 💾 1. Persist First

Every accepted log is written into an encrypted on-device session store.

- Single background writer
- Chunked storage
- Batched disk I/O
- Source of truth

---

### 📤 2. Forward Deliberately

Only important logs are forwarded to Crashlytics.

The budget manager keeps total log size safely below Crashlytics' buffer.

| Budget Used | Minimum Level Sent |
|-------------|--------------------|
| 0–80% | INFO |
| 80–95% | WARN |
| 95–100% | ERROR |

Duplicate log suppression further reduces wasted space.

---

### 🔗 3. Correlate

Each Crashlytics report contains

```text
vaultlog_session_id
```

The same identifier is used for

- Local encrypted session
- Uploaded session archive
- Backend lookup

---

## 📥 4. Retrieve

### Crash Sessions

Automatically uploaded on next launch.

- WorkManager
- gzip compression
- retry policy

### Non-Crash Sessions

Upload on demand:

```kotlin
VaultLog.uploadCurrentSession()
```

or

```kotlin
VaultLog.uploadPendingSessions()
```

Useful for:

- "Report a problem"
- Remote diagnostics
- QA builds

---

## 🚀 Quick Start

### 📥 Installation

VaultLog is published via [JitPack](https://jitpack.io/#Asder-Verse/VaultLog).

**1. Add the JitPack repository** (`settings.gradle.kts`):

```kotlin
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
        maven { url = uri("https://jitpack.io") }
    }
}
```

**2. Add the dependency** (`app/build.gradle.kts`) — use the latest tag from [Releases](https://github.com/Asder-Verse/VaultLog/releases):

```kotlin
dependencies {
    implementation("com.github.Asder-Verse:VaultLog:v0.3.0")
}
```

<details>
<summary>Groovy DSL</summary>

```groovy
// settings.gradle
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
        maven { url 'https://jitpack.io' }
    }
}

// app/build.gradle
dependencies {
    implementation 'com.github.Asder-Verse:VaultLog:v0.3.0'
}
```
</details>

> The `FirebaseStorage` log destination is optional — only add `implementation("com.google.firebase:firebase-storage")` if you select it. `firebase-crashlytics` and its Gradle plugin are expected in the host app (see [Firebase Integration](#-firebase-integration)).

---

## ⚡ Initialization

```kotlin
class App : Application() {

    override fun onCreate() {
        super.onCreate()

        VaultLog.init(this) {

            crashlytics {
                minLevel = LogLevel.INFO
            }

            localStore {
                maxTotalBytes = 20L * 1024 * 1024
                retentionDays = 7
            }

            redact(
                Redactors.EMAIL,
                Redactors.CARD_PAN,
                Redactors.PHONE
            )

            uploader(MyBackendUploader(api))
        }
    }
}
```

---

## 📝 Logging

```kotlin
VaultLog.d(
    "Payments",
    "UPI flow started orderId=$orderId"
)

VaultLog.e(
    "Payments",
    "Mandate failed",
    throwable
)

VaultLog.issue(
    "mandate-failure",
    throwable
)
```

---

## 🌲 Timber Support

```kotlin
Timber.plant(VaultLogTree())
```

Existing Timber logging continues to work automatically.

---

## 🔥 Firebase Integration

VaultLog requires the host application's Firebase setup.

- `google-services.json`
- Crashlytics Gradle Plugin

VaultLog automatically attaches to the default `FirebaseApp`.

It also supports

- manual Firebase configuration
- white-label builds
- local-only mode (without Firebase)

---

## 🔍 Retrieving Logs

From Crashlytics:

```
Crash Report
    ↓
Keys Tab
    ↓
Copy vaultlog_session_id
    ↓
GET /sessions/{id}
    ↓
gunzip
    ↓
Complete chronological JSONL logs
```

Including

- DEBUG
- INFO
- WARN
- ERROR

Even if they never reached Firebase.

---

## 🌐 Backend API

The server contract for the host-server destination lives **in this repo**:

```text
api/vaultlog-diagnostics-openapi.yaml
```

It is kept here — not in a backend repo — because the SDK owns the wire format: the spec and `HttpLogUploader` version together, in the same PRs.

Backend teams should **consume it by pinned tag/URL** (codegen, Postman, contract tests), never maintain their own copy.

The SDK calls exactly **one** endpoint:

```text
PUT /v1/diagnostics/sessions/{sessionId}
```

- Body: gzip JSON Lines
- Metadata: `X-VaultLog-*` headers
- Semantics: idempotent upsert (latest write wins)

Response contract (do not get this wrong):

| Server returns | SDK behavior |
|----------------|--------------|
| 2xx | Stored. A closed session is never resent; a live one may be sent again |
| 408 / 429 / 5xx | Retry with backoff |
| Any other 4xx | No more retries for this attempt. Crash sessions are queued again at the next app start |

Fetch and search endpoints in the spec are for internal tooling only.

Full narrative spec — flows, storage and index guidance, security checklist, acceptance tests — is in the Diagnostics API doc (see Documentation).

---

## ⚙️ Configuration

### 🧩 Initialization Options

| Option | Default | Description |
|---------|----------|-------------|
| `crashlytics.minLevel` | INFO | DEBUG/VERBOSE never go to Crashlytics |
| `localStore.maxTotalBytes` | 20 MB | Global storage cap |
| `localStore.retentionDays` | 7 | Session retention |
| `localStore.encrypted` | true | Android Keystore AES-256-GCM |
| `localStore.allowPlaintextFallback` | false | If the Keystore fails: `false` drops local logs and counts them, `true` stores them unencrypted |
| `logcatMirror` | true | Mirror logs to Logcat |
| `enabled` | true | Global kill switch |

---

## 🎛️ Runtime Controls

```kotlin
VaultLog.setEnabled(true)

VaultLog.setCrashlyticsMinLevel(LogLevel.WARN)
```

While disabled, nothing is logged or uploaded, and `setUser` and `key` are ignored. Call them again after enabling. Switching off survives app restarts until you call `setEnabled(true)`, so call that whenever your remote flag says on.

On logout or account removal, delete everything stored on the device:

```kotlin
val cleared = VaultLog.clearLogs()
```

This also removes the user ID and custom keys and cancels queued uploads. Copies already uploaded and Crashlytics data are not touched. It returns `false` if it timed out or another running process still holds a session.

`VaultLog.selfCheck()` shows whether logging and uploads work. `enabled=false` means the kill switch is on. `uploader=true` only means a destination is set; `lastUpload` is the latest result since app start (`none`, `ok`, `retrying` or `failed`, with the cause).

Storage configuration is intentionally immutable after initialization.

---

## 🧠 Design Details

### 💽 Zero-Loss Logging

Logs are kept unless a storage limit, queue overflow, write failure or Keystore failure prevents it. Queue, write and Keystore losses are counted in `VaultLog.selfCheck()`.

Flush occurs when any of the following happens:

- 50 log entries accumulated
- 2 seconds since the oldest unsaved entry
- ERROR logged
- Application lifecycle stop
- Crash interception

A hard process kill can also lose the current unflushed batch (at most about 2 seconds of logs).

---

## 💥 Crash Handling

Crash chain:

```text
VaultLog
    ↓
Crashlytics
    ↓
Android Runtime
```

Before delegating to Crashlytics, VaultLog synchronously flushes pending logs with a **2-second watchdog**.

---

## 🚨 ANRs & Native Crashes

These cannot be intercepted in-process.

Instead, on the next startup VaultLog reconciles previous execution using:

- `ApplicationExitInfo`
- `Crashlytics.didCrashOnPreviousExecution()`

The session is then sealed and queued for upload.

On Android 11+, system kills are labelled too. If the app was visible, the session is marked `low_memory` or `killed` and uploaded. Kills in the background are routine, so they are marked `background_kill` and only uploaded by the periodic sweep or `uploadPendingSessions()`.

---

## 🔐 Encryption

Every write batch is stored as an independent

```
AES-256-GCM
```

frame protected by Android Keystore.

Design goals:

- No Google Tink dependency
- No `security-crypto`
- No protobuf conflicts

If the Keystore fails, affected batches are dropped and counted, never written unencrypted. Set `localStore { allowPlaintextFallback = true }` to store them as marked plaintext instead.

---

## 🧹 Smart Non-Fatal Deduplication

Instead of consuming Crashlytics' eight non-fatal slots with retries:

```kotlin
VaultLog.issue(
    fingerprint,
    throwable
)
```

Behavior:

- First occurrence → Real Crashlytics non-fatal
- Repeated occurrences → Counted log entries
- Exception message changed by a redactor → Crashlytics gets a `RedactedException` copy with the original stack trace

Result:

> Eight unique production issues instead of eight copies of the same one.

---

## 🛡️ Safe by Default

VaultLog never breaks the host application.

Features:

- No-op before initialization
- Sink failures isolated
- Missing Firebase → local logging only
- Multi-process safe
- Consumer R8 rules included

---

## 🧭 Log Priority Under Failure

What survives when queues fill, budgets run out, or storage overflows — green is kept or protected, red is dropped or evicted:

```mermaid
flowchart TD
    A[New log call] --> B{Memory queue full?}
    B -- yes --> C[Drop oldest queued entry, counted]
    C --> D[Redact PII once]
    B -- no --> D
    D --> E{Keystore encrypt ok?}
    E -- no --> F{Plaintext fallback allowed?}
    F -- "no (default)" --> G[Batch dropped, counted]
    F -- yes --> H{Disk write ok?}
    E -- yes --> H
    H -- no --> G
    H -- yes --> I{Over quota or retention?}
    I -- yes --> J[Evict oldest closed sessions, then oldest live chunks]
    I -- no --> K[Kept on device]
    D --> L{Severity at or above Crashlytics gate?}
    L -- yes --> M[Sent to Crashlytics]
    L -- no --> N[Local only]
    classDef kept fill:#eaf3de,stroke:#3b6d11,color:#173404
    classDef lost fill:#fcebeb,stroke:#a32d2d,color:#501313
    class K,M,N kept
    class C,G,J lost
```


Priority order, spelled out:

1. **Crash / ERROR wins everywhere** — ERROR flushes to disk immediately, always passes the Crashlytics gate, and a crash flushes everything before the report is handed over.

2. **New beats old in bounded spaces** — queue overflow drops the *oldest queued* entry (counted); store quota and retention evict the *oldest sessions* first, then the current session's oldest chunks if it exceeds the quota alone.

3. **Old beats new in Crashlytics** — already-sent lines are never evicted; instead *new low-severity* lines are filtered as budget is spent. Filtered lines stay on disk.

4. **First beats duplicates for non-fatals** — `issue()` gives the first fingerprint a Crashlytics slot; newer repeats become counted log lines.

5. **Never silent** - Keystore and disk failures drop the affected batch, log a warning and add to the `selfCheck()` dropped count. Plaintext fallback is opt-in.

---

## 📦 Module Structure

```text
vaultlog/
└── src/main/kotlin/com/vaultlog/
    ├── VaultLog.kt
    ├── VaultLogConfig.kt
    ├── core/
    ├── redact/
    ├── sink/
    ├── store/
    ├── timber/
    └── upload/
```

| Module | Responsibility |
|---------|----------------|
| `VaultLog.kt` | Public facade |
| `VaultLogConfig.kt` | DSL configuration |
| `core` | Pipeline, crash handler, startup reconciler |
| `store` | Encrypted session storage |
| `sink` | Crashlytics budget manager & Logcat |
| `redact` | PII redaction |
| `upload` | Backend uploader & WorkManager |
| `timber` | Timber adapter |

---

## 📋 Requirements

- Android **minSdk 23**
- AGP **8+**
- Kotlin **1.9+ / 2.x**
- Firebase BoM **33+**
- WorkManager

---

## 📚 Documentation

- 📄 [**Product Specification**](https://docs.google.com/document/d/1iaw6iNwK-XlZz3XhCGrKx9T347MpOJ8emYyfXAE_NpM/edit?usp=drive_link)

- 🏗️ [**Technical Design**](https://docs.google.com/document/d/1eI4Wq3N44DtMmLHf5lmUnjaOXtTJ2JMzqnjmCMrMXA8/edit?usp=drive_link)

- 🚀 [**Integration Guide (v0.3)**](https://docs.google.com/document/d/1hgeN2r7CHpt1os1o0_e1mf405o5S19I2ghVTB_VPNsA/edit?usp=drive_link)

- 🌐 [**Diagnostics API Spec — Host Server**](https://docs.google.com/document/d/1wss6CVQvtGeFGbS2ZO2M0sEF4kY4-Fs5dfr0Dl1TftQ/edit?usp=drive_link)

- ☁️ [**Firebase Cloud Storage Setup — FirebaseStorage destination**](https://docs.google.com/document/d/16gH4FK7HEKzGj-6cJvf14OOyQpuY7VjZpQ0kNXfuIK4/edit?usp=drive_link)

- 🧾 [`api/vaultlog-diagnostics-openapi.yaml`](api/vaultlog-diagnostics-openapi.yaml) — machine-readable contract (lint in CI: `spectral lint api/*.yaml`)

---

## 📄 License

VaultLog is licensed under the **Apache License 2.0**.

This is a permissive open-source license that allows both individuals and organizations to use VaultLog in open-source and commercial applications, including proprietary software, while preserving the required copyright and license notices. It also includes an explicit patent grant, making it a common choice for Android libraries.

For the full license text, see the [`LICENSE`](LICENSE) file included in this repository.

