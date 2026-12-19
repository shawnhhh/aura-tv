import java.security.MessageDigest

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}
val herrinSourceCommit = providers.exec {
    workingDir(rootProject.projectDir)
    commandLine("git", "rev-parse", "HEAD")
    isIgnoreExitValue = true
}.standardOutput.asText.map { it.trim().takeIf { value -> value.matches(Regex("[0-9a-f]{40}")) } ?: "unknown" }

// Only the four Android native builds are consumed from this GPL source project.
// Compile the decoder bridge against the app's existing Media3 ABI. No second
// ExoPlayer, Java classes, manifest, dependencies or subtitle stack from the AAR.
val decoderNative by configurations.creating {
    isCanBeConsumed = false
    isTransitive = false
}
val decoderDir = layout.buildDirectory.dir("generated/nextlib")
val unpackDecoderNative by tasks.registering {
    val checksum = "792e782e082ed4281f9c583465b46a3cd5cbef8b988186fa8c633e0d8b864c5c"
    val abis = listOf("arm64-v8a", "armeabi-v7a", "x86", "x86_64")
    val libraries = listOf("media3ext", "avcodec", "avutil", "swresample", "swscale")
    val entries = abis.flatMap { abi -> libraries.map { "jni/$abi/lib$it.so" } }
    inputs.files(decoderNative)
    inputs.property("expectedSha256", checksum)
    inputs.property("entries", entries)
    outputs.dir(decoderDir)
    doLast {
        val archive = decoderNative.singleFile
        val digest = MessageDigest.getInstance("SHA-256").digest(archive.readBytes())
        check(digest.joinToString("") { "%02x".format(it) } == checksum) { "Unexpected NextLib native archive" }
        project.sync {
            from(zipTree(archive)) { include(entries) }
            into(decoderDir)
        }
        check(entries.all { decoderDir.get().file(it).asFile.length() > 0L }) { "Incomplete decoder ABI" }
    }
}
tasks.named("preBuild").configure { dependsOn(unpackDecoderNative) }

android {
    namespace = "tv.herrin.app"
    compileSdk = 35
    defaultConfig {
        applicationId = "tv.herrin.app"
        minSdk = 26
        targetSdk = 35
        buildConfigField("String", "SOURCE_COMMIT", "\"${herrinSourceCommit.get()}\"")
        versionCode = 84
        versionName = "0.4.80-alpha"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    packaging {
        jniLibs {
            // Compress FFmpeg/NextLib .so payloads inside the APK instead of storing all 4 ABIs
            // uncompressed (~30 MiB bloat), while preserving full ARM + x86 emulator parity.
            useLegacyPackaging = true
        }
    }
    buildFeatures { compose = true; buildConfig = true }
    sourceSets.getByName("main").java.srcDir("../vendor/nextlib-video/src")
    sourceSets.getByName("main").jniLibs.srcDir(decoderDir.map { it.dir("jni") })
    // Compile the exact Apache-2.0 Sardine v0.9 sources instead of relying on
    // a JitPack-produced AAR. Preserve its public Java ABI and consumer rules.
    sourceSets.getByName("main").java.srcDir("../vendor/sardine-android/src/main/java")
    sourceSets.getByName("main").assets.srcDir("../vendor/sardine-android/assets")
    buildTypes {
        getByName("release") {
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
                "../vendor/sardine-android/proguard-rules.pro"
            )
        }
        // R8-optimized, non-debuggable performance build signed with the standard
        // Android debug key (no committed secrets) so TV users can upgrade in-place
        // over debug builds and evaluate full release-grade Compose frame pacing.
        create("perf") {
            initWith(getByName("release"))
            isDebuggable = false
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = signingConfigs.getByName("debug")
            matchingFallbacks += listOf("release", "debug")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
                "../vendor/sardine-android/proguard-rules.pro"
            )
        }
        // Installable ARM R8 audit build for televisions whose existing package
        // was signed by a different ephemeral CI key. No shared storage or UID.
        create("vidda") {
            initWith(getByName("perf"))
            applicationIdSuffix = ".vidda"
            ndk.abiFilters += setOf("arm64-v8a", "armeabi-v7a")
            matchingFallbacks += listOf("release", "debug")
        }
    }
    // Live provider tests are opt-in, only compiled when explicitly requested.
    // The ordinary 113-case TV suite never downloads or executes remote Spider code.
    if (project.providers.gradleProperty("herrinLiveSourceTest").orNull == "true") {
        sourceSets.getByName("androidTest").java.srcDir("src/liveAndroidTest/java")
        sourceSets.getByName("androidTest").assets.srcDir("build/live-probe-assets")
    }
    // Opt-in test package: let Android's package manager select its ARM native bridge.
    // Only the original arithmetic canary is packaged; no provider JAR/native code is modified.
    if (project.providers.gradleProperty("herrinArmTranslationTest").orNull == "true") {
        sourceSets.getByName("main").jniLibs.srcDir("build/live-probe-jni")
        defaultConfig.ndk.abiFilters.add(
            project.providers.gradleProperty("herrinLiveAbi").orNull ?: "arm64-v8a")
    }
    // Optional stable self-distribution signature. Never commit keys or passwords.
    // Missing values produce normal debug builds; the release workflow refuses
    // to upload unsigned APKs.
    val releaseStorePath = System.getenv("HERRIN_RELEASE_KEYSTORE_PATH")
    val releaseStorePassword = System.getenv("HERRIN_RELEASE_STORE_PASSWORD")
    val releaseKeyAlias = System.getenv("HERRIN_RELEASE_KEY_ALIAS")
    val releaseKeyPassword = System.getenv("HERRIN_RELEASE_KEY_PASSWORD")
    if (listOf(releaseStorePath, releaseStorePassword, releaseKeyAlias, releaseKeyPassword)
            .all { !it.isNullOrBlank() }) {
        signingConfigs.create("herrinRelease") {
            storeFile = file(releaseStorePath!!)
            storePassword = releaseStorePassword
            keyAlias = releaseKeyAlias
            keyPassword = releaseKeyPassword
        }
        buildTypes.getByName("release").signingConfig = signingConfigs.getByName("herrinRelease")
    }
    compileOptions {
        isCoreLibraryDesugaringEnabled = true
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}
dependencies {
    // Shared UI boundary only. Original engine classes are isolated until the
    // complete kernel build and host classpath migration have passed.
    implementation(project(":kernel-contract"))
    // Original SpiderDialog UI is independent of native playback archives.
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.fragment:fragment:1.8.5")
    implementation("com.google.android.material:material:1.12.0")
    implementation("com.github.bumptech.glide:glide:4.16.0")
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs_nio:2.1.5")
    // GPL-3.0 CatVod SDK is source-compiled in this app module to avoid
    // AGP 8.7/D8 cross-module dexing failures; source stays in its own packages.
    implementation("androidx.annotation:annotation:1.9.1")
    implementation("org.brotli:dec:0.1.2")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.squareup.okhttp3:okhttp-tls:4.12.0")
    implementation("com.squareup.okhttp3:okhttp-dnsoverhttps:4.12.0")
    implementation("com.squareup.okhttp3:logging-interceptor:4.12.0")
    implementation("com.google.code.gson:gson:2.14.0")
    implementation("com.google.guava:guava:33.7.2-android")
    implementation("com.googlecode.juniversalchardet:juniversalchardet:1.0.3")
    implementation("com.orhanobut:logger:2.2.0")
    implementation("androidx.preference:preference:1.2.1")
    // Same transitive dependency/exclusions as the pinned Sardine v0.9 build.
    implementation("org.simpleframework:simple-xml:2.7.1") {
        exclude(module = "stax")
        exclude(module = "stax-api")
        exclude(module = "xpp3")
    }
    implementation("com.hierynomus:smbj:0.15.0")
    implementation("androidx.startup:startup-runtime:1.2.0")
    implementation("com.google.zxing:core:3.5.4")
    // Matches FongMi Java Spider.proxy() single NanoHTTPD.Response ABI.
    implementation("org.nanohttpd:nanohttpd:2.3.1")
    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    // Stable Media3 modules provide a real playback engine for an explicitly authorized source.
    // No demo stream or unauthorized provider is bundled.
    val media3 = "1.9.4"
    implementation("androidx.media3:media3-exoplayer:$media3")
    implementation("androidx.media3:media3-datasource-okhttp:$media3")
    implementation("androidx.media3:media3-exoplayer-hls:$media3")
    implementation("androidx.media3:media3-exoplayer-dash:$media3")
    implementation("androidx.media3:media3-ui:$media3")
    implementation("androidx.media3:media3-session:$media3")
    // One FFmpeg runtime for both Media3 software renderers, including PCM at variable speed.
    decoderNative("io.github.anilbeesetti:nextlib-media3ext:1.11.1-0.17.0@aar")
    debugImplementation("androidx.compose.ui:ui-tooling")
    testImplementation("junit:junit:4.13.2")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    testImplementation("org.json:json:20240303")
    androidTestImplementation(platform("androidx.compose:compose-bom:2024.12.01"))
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    androidTestImplementation("com.squareup.okhttp3:okhttp-tls:4.12.0")
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}
