# VaultLog consumer rules — shipped inside the AAR, nothing for hosts to add.

# Timber is compileOnly; hosts without it must not fail the R8 pass.
-dontwarn timber.log.**
