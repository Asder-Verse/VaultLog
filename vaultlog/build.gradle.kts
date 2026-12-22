plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    `maven-publish`
}

android {
    namespace = "com.vaultlog"
    compileSdk = 35

    defaultConfig {
        minSdk = 23
        consumerProguardFiles("consumer-rules.pro")
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    kotlinOptions {
        jvmTarget = "11"
        freeCompilerArgs += "-Xexplicit-api=strict"
    }
    publishing {
        singleVariant("release") { withSourcesJar() }
    }
}

dependencies {
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.androidx.work.runtime)
    implementation(platform(libs.firebase.bom))
    // Host BoM may upgrade this; no Crashlytics types leak into the public API.
    implementation(libs.firebase.crashlytics)
    // Tree adapter only usable when the host ships Timber.
    compileOnly(libs.timber)
    // FirebaseStorageUploader only usable when the host ships firebase-storage
    // (LogDestination.FirebaseStorage); fails cleanly to local-only otherwise.
    compileOnly(platform(libs.firebase.bom))
    compileOnly(libs.firebase.storage)

    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.timber)
    testImplementation(libs.mockwebserver)
    testImplementation(libs.androidx.work.testing)
}

publishing {
    publications {
        register<MavenPublication>("release") {
            groupId = project.property("GROUP") as String
            artifactId = "vaultlog"
            version = project.property("VERSION_NAME") as String
            afterEvaluate { from(components["release"]) }
            pom {
                name.set("VaultLog")
                description.set("Loss-proof logging companion for Firebase Crashlytics")
            }
        }
    }
    repositories {
        maven {
            name = "internal"
            url = uri(System.getenv("INTERNAL_MAVEN_URL") ?: "https://maven.yourcompany.com/releases")
            credentials(PasswordCredentials::class)
        }
    }
}
