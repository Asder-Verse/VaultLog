# VaultLog consumer rules — shipped inside the AAR, nothing for hosts to add.

# Timber is compileOnly; hosts without it must not fail the R8 pass.
-dontwarn timber.log.**

# firebase-storage is compileOnly (only needed for LogDestination.FirebaseStorage).
-dontwarn com.google.firebase.storage.**
