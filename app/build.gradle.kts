plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}
android {
    namespace = "cn.tingmo.app"
    compileSdk = 36
    defaultConfig {
        applicationId = "cn.tingmo.app"
        minSdk = 26
        targetSdk = 36
        versionCode = 11000
        versionName = "1.10.0"
        // A local build can load the same signed-off packs through Android's file picker.
        val soundBase = providers.gradleProperty("tingmoSoundBase").orNull.orEmpty().trimEnd('/')
        require(soundBase.isEmpty() || soundBase.matches(Regex("https://[a-zA-Z0-9._~:/-]+"))) {
            "tingmoSoundBase must be an HTTPS directory"
        }
        buildConfigField("String", "SOUND_BASE", "\"$soundBase\"")
    }
    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
        }
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
dependencies {
    implementation(platform("androidx.compose:compose-bom:2025.10.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended:1.7.8")
    implementation("androidx.activity:activity-compose:1.11.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.4")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.9.4")
    implementation("androidx.media3:media3-exoplayer:1.8.0")
    implementation("androidx.media3:media3-session:1.8.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jsoup:jsoup:1.18.3")
    implementation("com.google.re2j:re2j:1.8")
    implementation("com.google.zxing:core:3.6.0")
    implementation("com.journeyapps:zxing-android-embedded:4.3.0") {
        exclude(group = "com.google.zxing", module = "core")
    }
    implementation("de.sciss:jump3r:1.0.5")
}
