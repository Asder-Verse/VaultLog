# VaultLog

Loss-proof logging companion for Firebase Crashlytics.

Crashlytics keeps only 64 KB of logs per session (oldest evicted), surfaces logs only when a crash/non-fatal is reported, and stores just the 8 most recent non-fatals. VaultLog works around all three: every log line is persisted to an encrypted on-device store, a budget-managed subset is forwarded to Crashlytics so nothing sent is ever evicted, and the full session log is retrievable via the `vaultlog_session_id` custom key stamped on every report.

## Layout

- `vaultlog/` — the Android library module (Kotlin, minSdk 23, published via `maven-publish`)
- `docs/01-product-spec.html` — product specification
- `docs/02-technical-design.html` — technical design (architecture, algorithms, trade-offs)
- `docs/03-integration-guide.html` — host-app integration guide

## Quick start

```kotlin
// Application.onCreate — every process
VaultLog.init(this) {
    crashlytics { minLevel = LogLevel.INFO }
    localStore { maxTotalBytes = 20L * 1024 * 1024; retentionDays = 7 }
    redact(Redactors.EMAIL, Redactors.CARD_PAN, Redactors.PHONE)
    uploader(BackendLogUploader(api))
}

VaultLog.d("Payments", "UPI flow started")
VaultLog.issue("mandate-failure", throwable)   // dedupe-aware non-fatal
Timber.plant(VaultLogTree())                    // existing Timber calls just work
```

See the integration guide for Firebase connection modes, upload wiring, retrieval runbook, and the Play Data safety disclosure.

## Build

Generate a Gradle wrapper (`gradle wrapper --gradle-version 8.9`) or open in Android Studio; requires AGP 8.7 / Kotlin 2.0 / JDK 17 toolchain.
