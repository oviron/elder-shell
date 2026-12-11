import com.android.build.api.variant.BuildConfigField
import java.util.Base64
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.serialization")
}

/**
 * Test admin PIN "2468" for the pilotDebug variant ONLY (emulator / bench device).
 * The hash is derived at build time in the same format verifyPin() accepts:
 * pbkdf2-sha256$<iterations>$<base64 salt>$<base64 hash>. Every other variant, and in particular
 * production, gets an empty PILOT_ADMIN_PIN_HASH, so its adminPinHash comes from the signed config only.
 */
fun pilotDebugPinHash(): String {
    val pin = "2468"
    val iterations = 100_000 // Lowest value verifyPin() accepts; keeps the emulator responsive.
    val salt = "elder-shell-pilot-debug-salt-v1".toByteArray(Charsets.UTF_8)
    val spec = PBEKeySpec(pin.toCharArray(), salt, iterations, 256)
    val hash = try {
        SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
    } finally {
        spec.clearPassword()
    }
    val encoder = Base64.getEncoder()
    return listOf("pbkdf2-sha256", iterations.toString(), encoder.encodeToString(salt), encoder.encodeToString(hash))
        .joinToString("\$")
}

android {
    namespace = "io.github.oviron.eldershell"
    compileSdk = 34

    defaultConfig {
        applicationId = "io.github.oviron.eldershell"
        minSdk = 34
        targetSdk = 34
        versionCode = 1
        versionName = "0.1.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        manifestPlaceholders["pilotOnly"] = "false"
        val publicKey = providers.gradleProperty("elderConfigPublicKey").orElse("").get()
        val configUrl = providers.gradleProperty("elderConfigUrl").orElse("").get()
        require(publicKey.matches(Regex("[A-Za-z0-9+/=]*"))) { "Expected base64 Ed25519 public key" }
        require(configUrl.none { it in "\"\\\r\n" }) { "Invalid config URL" }
        buildConfigField("String", "CONFIG_PUBLIC_KEY", "\"$publicKey\"")
        buildConfigField("String", "CONFIG_URL", "\"$configUrl\"")
    }

    providers.environmentVariable("ANDROID_USER_HOME").orNull?.let { androidUserHome ->
        signingConfigs.getByName("debug").storeFile = file("$androidUserHome/debug.keystore")
    }

    testOptions { unitTests.isIncludeAndroidResources = true }

    flavorDimensions += "deployment"
    productFlavors {
        create("production") { dimension = "deployment" }
        create("pilot") {
            dimension = "deployment"
            manifestPlaceholders["pilotOnly"] = "true"
        }
    }

    buildFeatures {
        buildConfig = true
        compose = true
    }
    composeOptions { kotlinCompilerExtensionVersion = "1.5.14" }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    packaging {
        // BouncyCastle ships multi-release OSGi metadata that is irrelevant on Android.
        resources.excludes += "META-INF/versions/9/OSGI-INF/MANIFEST.MF"
    }
}

androidComponents {
    onVariants { variant ->
        val pinHash = if (variant.name == "pilotDebug") pilotDebugPinHash() else ""
        variant.buildConfigFields.put(
            "PILOT_ADMIN_PIN_HASH",
            BuildConfigField("String", "\"$pinHash\"", "Test admin PIN 2468 in pilotDebug only; empty elsewhere")
        )
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-compose:1.9.0")
    implementation(platform("androidx.compose:compose-bom:2024.06.00"))
    implementation("androidx.compose.material3:material3")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.6.3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    // 2.9.x is the last line that supports compileSdk 34 (2.10 requires compileSdk 35).
    implementation("androidx.work:work-runtime-ktx:2.9.1")
    // 1.3.x is the last CameraX line that builds with compileSdk 34; used by the built-in magnifier.
    implementation("androidx.camera:camera-camera2:1.3.4")
    implementation("androidx.camera:camera-lifecycle:1.3.4")
    implementation("androidx.camera:camera-view:1.3.4")
    // Pure-Java Ed25519 (lightweight API only); see Ed25519 in Configuration.kt.
    implementation("org.bouncycastle:bcprov-jdk18on:1.78.1")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.13")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test:core:1.6.1")
}
