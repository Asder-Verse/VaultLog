VAULTLOG
========
Loss-proof logging companion for Firebase Crashlytics.
Every log line survives on the device, encrypted. Crashlytics gets a
budget-managed subset that never overflows its buffer. The full session
log is one lookup away from any crash report.


WHY
---
Crashlytics is a crash reporter, not a logging system. Three hard limits
make production debugging painful:

  1. 64 KB log buffer per session, rotating
     -> oldest breadcrumbs silently deleted in chatty sessions
  2. Logs surface only when a crash or non-fatal report is uploaded
     -> sessions with a bug but no crash upload NOTHING
  3. Only the 8 most recent non-fatals are stored per session
     -> retry loops burn the quota with duplicates

VaultLog treats Crashlytics as a crash index with a small context
window. The device is the source of truth; Firebase carries the pointer.


DESIGN DIAGRAM
--------------

  App code (Logger / Timber / VaultLog API)
      |
      |  fire-and-forget, < 50 microseconds, never blocks
      v
  +---------------------------- VaultLog library -----------------------------+
  |                                                                           |
  |   Async pipeline  --  batches entries, redacts PII once                   |
  |        |                                                                  |
  |        +--- every log, all builds ---> Encrypted session store            |
  |        |                               (Keystore AES-256-GCM,             |
  |        |                                source of truth, 20 MB / 7 days)  |
  |        |                                       |                          |
  |        +--- INFO and above ---------> Budget manager                      |
  |                                       (stays under Crashlytics 64 KB)     |
  |                                               |                           |
  |   Crash handler: flush store in <= 2 s,       |     Upload worker         |
  |   then hand over to Crashlytics handler       |     (gzip + retry) <------+
  |                                               |           |
  +-----------------------------------------------|-----------|---------------+
                                                  v           v
                                     Crashlytics dashboard   Diagnostics backend
                                     (report + session key)  (host-owned, full logs)
                                                  |           ^
                                                  |           |
                                          copy vaultlog_session_id
                                                  |           |
                                                  v           |
                                            On-call engineer -+
                                            (fetches complete session log)


HOW IT WORKS
------------
1. Persist first. Every accepted log is appended to an encrypted,
   chunked on-device store. Single background writer, batched I/O.
2. Forward deliberately. A budget manager sends INFO+ to Crashlytics
   with compact encoding and duplicate suppression, staying under a
   60 KB budget so Crashlytics never evicts what was sent. The gate
   rises to WARN at 80 percent spend, ERROR at 95 percent.
3. Correlate. Every Crashlytics report carries a vaultlog_session_id
   custom key -- the same ID that names the local store directory and
   the uploaded file.
4. Retrieve. Crashed sessions upload automatically at next launch
   (WorkManager, gzip, retry). No-crash sessions upload on demand:
   uploadCurrentSession() behind a "Report a problem" button, or a
   remote pull flag plus uploadPendingSessions().


QUICK START
-----------
  // Application.onCreate -- every process
  VaultLog.init(this) {
      crashlytics { minLevel = LogLevel.INFO }
      localStore { maxTotalBytes = 20L * 1024 * 1024; retentionDays = 7 }
      redact(Redactors.EMAIL, Redactors.CARD_PAN, Redactors.PHONE)

      // Integration-time choice of full-log destination (pick one, or omit
      // to keep logs on-device only):
      uploadTo(LogDestination.HostServer("https://api.example.com/v1/diagnostics/sessions"))
      // uploadTo(LogDestination.FirebaseStorage())  // Blaze plan + firebase-storage dep
      // uploader(MyCustomUploader())                // bespoke transports
  }

  VaultLog.d("Payments", "UPI flow started orderId=" + orderId)
  VaultLog.e("Payments", "mandate failed", throwable)
  VaultLog.issue("mandate-failure", throwable)   // dedupe-aware non-fatal
  Timber.plant(VaultLogTree())                   // existing Timber calls just work

Requires the host app's Firebase setup (google-services.json plus the
Crashlytics Gradle plugin in the app module). VaultLog attaches to the
default FirebaseApp automatically, accepts manual options for
white-label builds, or runs local-only without Firebase.


GETTING LOGS BACK
-----------------
Crash report -> Keys tab -> copy vaultlog_session_id -> fetch
GET /sessions/{id} from your log store -> gunzip -> full chronological
JSONL, including DEBUG lines that never went to Firebase.


CONFIGURATION
-------------
Init options (defaults):
  crashlytics.minLevel      INFO      DEBUG/VERBOSE never go to Crashlytics
  localStore.maxTotalBytes  20 MB     global cap, oldest logs evicted
  localStore.retentionDays  7         align with data-retention policy
  localStore.encrypted      true      Android Keystore AES-256-GCM
  localStore.allowPlaintextFallback
                            false     store unencrypted if Keystore fails
  logcatMirror              true      off if the host already logs to logcat
  enabled                   true      kill switch

Runtime controls (effective immediately, safe for server flags):
  VaultLog.setEnabled(boolean)
  VaultLog.setCrashlyticsMinLevel(level)
  VaultLog.clearLogs()      deletes on-device logs, user ID and keys
setEnabled(false) survives restarts until setEnabled(true).
While disabled, setUser and key are ignored; call them again after enabling.
Storage knobs are deliberately init-only.


DESIGN DETAILS
--------------
Zero-loss, stated precisely: batches flush on 50 entries / 2 seconds /
any ERROR / lifecycle stop / crash, so a hard process kill loses at most
one batch. Queue overflow, write failures and Keystore failures drop
entries too; those are counted in selfCheck().
Intercepted crashes flush synchronously under a 2-second watchdog
before delegating to the Crashlytics handler.

Crash, ANR, native: the uncaught-exception chain is VaultLog ->
Crashlytics -> system. ANRs and native crashes cannot be caught
in-process, so a startup reconciler attributes them at next launch via
ApplicationExitInfo (plus didCrashOnPreviousExecution), seals the
session, and queues its upload. On Android 11+, system kills while the
app is visible are treated the same (low_memory, killed); routine
background kills are only labelled (background_kill).

Encryption without dependencies: each write-batch is an independent
length-prefixed AES-256-GCM frame under a non-exportable Android
Keystore key. No Tink (its transitive protobuf conflicts with hosts
that pin protobuf-javalite); no deprecated security-crypto. A flagged
frame format supports opt-in plaintext fallback; by default a Keystore
failure drops the affected batch and counts it.

Non-fatals that respect the 8-slot cap: issue(fingerprint, t) records
the first occurrence per fingerprint as a real non-fatal; repeats
become counted log lines. Eight slots buy eight distinct problems, not
eight copies of one retry loop.

Never hurts the host: no-op before init, every sink failure contained,
missing Firebase degrades to local-only, multi-process safe
(per-process session files), consumer R8 rules shipped in the AAR.


MODULE LAYOUT
-------------
  vaultlog/src/main/kotlin/com/vaultlog/
    VaultLog.kt          facade (Java-friendly: JvmStatic/JvmOverloads)
    VaultLogConfig.kt    init DSL
    core/                pipeline, crash handler, startup reconciler
    store/               encrypted chunked session store + Keystore crypto
    sink/                Crashlytics budget manager, logcat mirror
    redact/              email / card-PAN (Luhn) / phone redactors
    upload/              LogUploader contract + WorkManager worker
    timber/              VaultLogTree adapter (compileOnly Timber)


REQUIREMENTS
------------
minSdk 23, AGP 8+, Kotlin 1.9+/2.x, Firebase BoM 33+, WorkManager
(transitively included).


DOCS
----
Full specs in docs/: 01-product-spec.html, 02-technical-design.html,
03-integration-guide.html
