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
        versionCode = 10700
        versionName = "1.7.0"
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
            if (providers.gradleProperty("previewSigning").orNull == "true") {
                signingConfig = signingConfigs.getByName("debug")
            }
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
    if (providers.gradleProperty("tingmoCorpus").orNull == "true") {
        sourceSets.getByName("test").kotlin.directories.add("src/corpusTest/kotlin")
    }
    testOptions {
        unitTests.isIncludeAndroidResources = true
        unitTests.all {
            it.maxHeapSize = "1536m"
            it.systemProperty("user.home", rootProject.file(".local").absolutePath)
            it.jvmArgs("-XX:ActiveProcessorCount=3")
            val sdkCache = rootProject.file(".local/robolectric")
            if (sdkCache.isDirectory) it.systemProperty("robolectric.dependency.dir", sdkCache.absolutePath)
        }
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
    implementation("de.sciss:jump3r:1.0.5")
    testImplementation("androidx.compose.ui:ui-test-junit4")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20250107")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    testImplementation("org.robolectric:robolectric:4.15.1")
}
