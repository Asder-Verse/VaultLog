# 🛡️ VaultLog

> **Loss-proof logging companion for Firebase Crashlytics.**

Every log line survives on the device, encrypted. Crashlytics gets a budget-managed subset that never overflows its buffer. The full session log is one lookup away from any crash report.

---

## 📖 Table of Contents

- ❓ Why
- 🏗️ Architecture
- ⚙️ How It Works
- 🚀 Quick Start
- 🔥 Firebase Integration
- 🔍 Retrieving Logs
- ⚙️ Configuration
- 🧠 Design Details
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

# ❓ Why?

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

# 🏗️ Architecture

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

# ⚙️ How It Works

<img width="8192" height="1729" alt="VaultLog Library Async-2026-07-08-055223" src="https://github.com/user-attachments/assets/5df8279e-e2d6-4f61-922a-7268c8422677" />


## 💾 1. Persist First

Every accepted log is written into an encrypted on-device session store.

- Single background writer
- Chunked storage
- Batched disk I/O
- Source of truth

---

## 📤 2. Forward Deliberately

Only important logs are forwarded to Crashlytics.

The budget manager keeps total log size safely below Crashlytics' buffer.

| Budget Used | Minimum Level Sent |
|-------------|--------------------|
| 0–80% | INFO |
| 80–95% | WARN |
| 95–100% | ERROR |

Duplicate log suppression further reduces wasted space.

---

## 🔗 3. Correlate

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

# 🚀 Quick Start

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

# 🔥 Firebase Integration

VaultLog requires the host application's Firebase setup.

- `google-services.json`
- Crashlytics Gradle Plugin

VaultLog automatically attaches to the default `FirebaseApp`.

It also supports

- manual Firebase configuration
- white-label builds
- local-only mode (without Firebase)

---

# 🔍 Retrieving Logs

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

# ⚙️ Configuration

## 🧩 Initialization Options

| Option | Default | Description |
|---------|----------|-------------|
| `crashlytics.minLevel` | INFO | DEBUG/VERBOSE remain local |
| `localStore.maxTotalBytes` | 20 MB | Global storage cap |
| `localStore.retentionDays` | 7 | Session retention |
| `localStore.encrypted` | true | Android Keystore AES-256-GCM |
| `logcatMirror` | true | Mirror logs to Logcat |
| `enabled` | true | Global kill switch |

---

## 🎛️ Runtime Controls

```kotlin
VaultLog.setEnabled(true)

VaultLog.setCrashlyticsMinLevel(LogLevel.WARN)
```

Storage configuration is intentionally immutable after initialization.

---

# 🧠 Design Details

## 💽 Zero-Loss Logging

Logs are never intentionally discarded.

Flush occurs when any of the following happens:

- 50 log entries accumulated
- 2 seconds elapsed
- ERROR logged
- Application lifecycle stop
- Crash interception

Only one loss window exists:

> Hard process termination during an unflushed batch.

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

If Keystore unexpectedly fails, a batch can be explicitly marked as plaintext instead of silently disappearing.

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

# 📦 Module Structure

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

# 📋 Requirements

- Android **minSdk 23**
- AGP **8+**
- Kotlin **1.9+ / 2.x**
- Firebase BoM **33+**
- WorkManager

---

# 📚 Documentation

- 📄 **Product Specification**
  - https://docs.google.com/document/d/1iaw6iNwK-XlZz3XhCGrKx9T347MpOJ8emYyfXAE_NpM/edit?usp=drive_link

- 🏗️ **Technical Design**
  - https://docs.google.com/document/d/1eI4Wq3N44DtMmLHf5lmUnjaOXtTJ2JMzqnjmCMrMXA8/edit?usp=drive_link

- 🚀 **Integration Guide**
  - https://docs.google.com/document/d/11-RXHFy-s1jyEzS19Hwf4-dFj2AEGBvF2-3vzGDZGiY/edit?usp=drive_link

---

# 📄 License

VaultLog is licensed under the **Apache License 2.0**.

This is a permissive open-source license that allows both individuals and organizations to use VaultLog in open-source and commercial applications, including proprietary software, while preserving the required copyright and license notices. It also includes an explicit patent grant, making it a common choice for Android libraries.

For the full license text, see the [`LICENSE`](LICENSE) file included in this repository.

