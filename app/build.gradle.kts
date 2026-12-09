plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.serialization")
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
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-compose:1.9.0")
    implementation(platform("androidx.compose:compose-bom:2024.06.00"))
    implementation("androidx.compose.material3:material3")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.6.3")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.13")
}
