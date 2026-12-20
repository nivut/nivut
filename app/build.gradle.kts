import java.util.Properties

plugins {
  alias(libs.plugins.android.application)
  alias(libs.plugins.compose.compiler)
}

android {
    namespace = "org.nivut.app"
    compileSdk = 36
    defaultConfig {
        applicationId = "org.nivut.app"
        minSdk = 24
        targetSdk = 34
        versionCode = 1
        versionName = "0.05"

        ndk {
            // 64 bits (arm64-v8a) y 32 bits (armeabi-v7a): muchos equipos económicos
            // siguen siendo de 32 bits.
            abiFilters.addAll(setOf("arm64-v8a", "armeabi-v7a"))
        }

        // Default Factory Reset Protection account id(s), comma-separated Google
        // numeric account ids. Injected from local.properties (NOT committed); the
        // repo keeps it empty. Empty => no default FRP account, app falls back to
        // standard Android FRP. NOTE: whatever is set here ships inside the APK and
        // can be extracted; do not treat it as a secret.
        run {
            val props = Properties()
            val f = project.rootProject.file("local.properties")
            if (f.exists()) f.inputStream().use { props.load(it) }
            val frpId = props.getProperty("FRP_DEFAULT_ACCOUNT_ID", "")
            buildConfigField("String", "FRP_DEFAULT_ACCOUNT_ID", "\"$frpId\"")

            // Ed25519 public key (base64 of 32 raw bytes) for the signed emergency
            // Device-Owner release (SOS). The matching PRIVATE key lives only in the
            // support's offline signer tool, NEVER in this repo or the APK. Empty here =>
            // the SOS feature is inert (no emergency release is possible on that build).
            val sosPubKey = props.getProperty("SOS_RELEASE_PUBKEY", "")
            buildConfigField("String", "SOS_RELEASE_PUBKEY", "\"$sosPubKey\"")
        }
    }

    signingConfigs {
        // The release signing config is created ONLY when a keystore is configured in
        // local.properties and the file exists. That lets a fresh clone run assembleDebug and
        // ./gradlew test with no keystore at all (debug falls back to the default debug keystore).
        // The release keystore is only needed to produce an installable release build.
        val releaseProps = Properties()
        val localPropertiesFile = project.rootProject.file("local.properties")
        if (localPropertiesFile.exists()) {
            localPropertiesFile.inputStream().use { releaseProps.load(it) }
        }
        val releaseStorePath = releaseProps.getProperty("RELEASE_STORE_FILE")
        if (releaseStorePath != null && file(releaseStorePath).exists()) {
            create("release") {
                keyAlias = releaseProps.getProperty("RELEASE_KEY_ALIAS")
                keyPassword = releaseProps.getProperty("RELEASE_KEY_PASSWORD")
                storeFile = file(releaseStorePath)
                storePassword = releaseProps.getProperty("RELEASE_STORE_PASSWORD")
            }
        }
    }

    buildTypes {
        val releaseSigning = signingConfigs.findByName("release")
        release {
            // R8 activado: las reglas de conservación están en proguard-rules.pro.
            // Antes de publicar un release, probarlo en un equipo real (VPN,
            // accesibilidad, actualización de apps, presets), no solo que compile.
            isMinifyEnabled = true
            isShrinkResources = true
            // Firmado cuando hay keystore de release configurado; si no, el APK de release queda
            // SIN firmar (compila, pero no se puede instalar — un release real exige el keystore).
            signingConfig = releaseSigning
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
        debug {
            // Usa la clave de release cuando está disponible (mantiene estable la firma para las
            // pruebas de alta como Device Owner); en un clon sin keystore, usa el debug keystore.
            if (releaseSigning != null) signingConfig = releaseSigning
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures {
        compose = true
        aidl = false
        buildConfig = true
        shaders = false
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }

    lint {
        // Corre lint (incluido en builds de release) y reporta, pero no frena el build por
        // hallazgos, para que una nimiedad nunca bloquee un release. Ver el informe en
        // build/reports/lint-results-*.
        checkReleaseBuilds = true
        abortOnError = false
    }
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    val composeBom = platform(libs.androidx.compose.bom)
    implementation(composeBom)
    androidTestImplementation(composeBom)

    // Core Android dependencies
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.activity.compose)

    // Arch Components
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)

    // Compose
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.core)
    implementation("androidx.compose.material:material-icons-extended")
    // Tooling
    debugImplementation(libs.androidx.compose.ui.tooling)
    // Instrumented tests
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    debugImplementation(libs.androidx.compose.ui.test.manifest)

    // Local tests: jUnit, coroutines, Android runner
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)

    // Instrumented tests: jUnit rules and runners
    androidTestImplementation(libs.androidx.test.core)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.espresso.core)

    // Security (EncryptedSharedPreferences)
    implementation(libs.androidx.security.crypto)

    // WorkManager (Watchdog y chequeo diario de versión nueva en GitHub)
    implementation(libs.androidx.work.runtime.ktx)

    // Escáner de QR del microvisor de verificaciones de Google.
    // CameraX para la vista previa y los cuadros; ZXing (solo Java, sin servicios de
    // Google ni red) para leer el QR. Ver ui/verification/GoogleQrScanner.kt.
    implementation(libs.androidx.camera.camera2)
    implementation(libs.androidx.camera.lifecycle)
    implementation(libs.androidx.camera.view)
    implementation(libs.zxing.core)
    implementation(libs.androidx.webkit)
    // ADB inalámbrico (emparejamiento TLS 1.3 y SPAKE2) para el alta como Device Owner.
    implementation(libs.bouncycastle.bcprov)
    implementation(libs.bouncycastle.bcpkix)
    implementation(libs.bouncycastle.bctls)
}
