plugins { id("com.android.application"); id("org.jetbrains.kotlin.android"); id("com.google.gms.google-services") }

// Release signing comes ONLY from these settings (env vars or gradle properties). It must be the SAME keystore for every ECHO release,
// otherwise Android refuses the update ("package conflicts with an existing package").
fun cfg(name: String): String? = System.getenv(name) ?: (project.findProperty(name) as String?)

android {
    namespace = "com.echo.app"
    compileSdk = 34
    defaultConfig { applicationId = "com.echo.app"; minSdk = 26; targetSdk = 34; versionCode = 18; versionName = "2.5" }   // versionCode must go UP every release
    signingConfigs {
        create("release") {
            val ks = cfg("ECHO_KEYSTORE_FILE")
            if (ks != null) {
                storeFile = file(ks)
                storePassword = cfg("ECHO_KEYSTORE_PASSWORD")
                keyAlias = cfg("ECHO_KEY_ALIAS")
                keyPassword = cfg("ECHO_KEY_PASSWORD") ?: cfg("ECHO_KEYSTORE_PASSWORD")
            }
        }
    }
    buildTypes { release { signingConfig = signingConfigs.getByName("release") } }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
}

// A release build without the production keystore FAILS instead of silently producing a debug-signed / unsigned APK.
gradle.taskGraph.whenReady {
    if (allTasks.any { it.name in setOf("assembleRelease", "bundleRelease", "packageRelease") }) {
        val ks = cfg("ECHO_KEYSTORE_FILE")
        if (ks == null || !file(ks).exists() || cfg("ECHO_KEYSTORE_PASSWORD") == null || cfg("ECHO_KEY_ALIAS") == null)
            throw GradleException("Release build refused: production keystore not configured (ECHO_KEYSTORE_FILE / ECHO_KEYSTORE_PASSWORD / ECHO_KEY_ALIAS).")
    }
}

dependencies {
    // Firebase Cloud Messaging only (push transport). No Analytics / Auth / Firestore / other Firebase products.
    implementation(platform("com.google.firebase:firebase-bom:33.1.2"))
    implementation("com.google.firebase:firebase-messaging")
}
