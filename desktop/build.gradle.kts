plugins {
    kotlin("jvm") version "2.3.21"
    id("org.jetbrains.kotlin.plugin.compose") version "2.3.21"
    id("org.jetbrains.compose") version "1.10.3"
}

kotlin {
    jvmToolchain(21)
    sourceSets.main {
        // The JVM can now use the full document dispatcher in Import.kt. Its real definitions
        // replace the original EpubSupport.kt desktop shims. Keep Android UI and storage out.
        kotlin.srcDir("../app/src/main/java/cn/tingmo/app/importer")
        kotlin.srcDir("../app/src/main/java/cn/tingmo/app/sources")
        kotlin.include(
            "BookInput.kt", "ChapterWriter.kt", "TextInput.kt", "EpubReader.kt", "Import.kt",
            "ExtraDocuments.kt", "ExtraFormats.kt", "ExtraPalm.kt", "ExtraUmd.kt", "WordBody.kt",
            "SourceClient.kt", "SourceRules.kt", "cn/tingmo/desktop/**"
        )
    }
}
dependencies {
    implementation(compose.desktop.currentOs)
    implementation("org.jetbrains.compose.material:material:1.10.3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
    implementation("org.xerial:sqlite-jdbc:3.50.3.0")
    implementation("org.json:json:20250107")
    implementation("org.jsoup:jsoup:1.18.3")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.google.re2j:re2j:1.8")
    implementation("com.ibm.icu:icu4j:76.1")
    testImplementation("junit:junit:4.13.2")
}
compose.desktop {
    application {
        mainClass = "cn.tingmo.desktop.MainKt"
        nativeDistributions {
            packageName = "TingMo"
            packageVersion = "0.4.0"
            modules("java.sql")
        }
    }
}

// Native graphics caches in tests belong to the build, not a developer's home directory.
tasks.withType<Test>().configureEach {
    val home = layout.buildDirectory.dir("test-home").get().asFile
    doFirst { home.mkdirs(); home.resolve("cache").mkdirs() }
    systemProperty("user.home", home.absolutePath)
    environment("XDG_CACHE_HOME", home.resolve("cache").absolutePath)
    providers.gradleProperty("tingmoPreview").orNull?.let { systemProperty("tingmo.preview", it) }
}

// The studio talks to a private JVM over stdio. It needs neither Compose nor the Android SDK.
tasks.register<Sync>("studioRuntime") {
    dependsOn(tasks.jar)
    from(tasks.jar)
    from(configurations.runtimeClasspath.get().filter {
        it.name.startsWith("kotlin-stdlib-") || it.name.startsWith("json-") ||
            it.name.startsWith("sqlite-jdbc-") || it.name.startsWith("slf4j-api-") ||
            it.name.startsWith("jsoup-") || it.name.startsWith("okhttp-") ||
            it.name.startsWith("okio-") || it.name.startsWith("kotlinx-coroutines-core-") ||
            it.name.startsWith("re2j-") || it.name.startsWith("icu4j-")
    })
    into(layout.buildDirectory.dir("studio/lib"))
}
