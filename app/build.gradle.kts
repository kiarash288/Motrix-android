plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val runtime = layout.buildDirectory.dir("runtime")
val keystore = providers.environmentVariable("MOTRIX_KEYSTORE")

android {
    namespace = "app.motrix.android"
    compileSdk = 35

    defaultConfig {
        applicationId = "app.motrix.android"
        minSdk = 26
        // On purpose, like Termux: a newer target may not run tools it downloads
        // (yt-dlp, FFmpeg) and loses plain file paths on shared storage. This app
        // is installed by hand and does not go to Google Play.
        targetSdk = 28
        versionCode = 1
        versionName = "0.1.0"
    }

    signingConfigs {
        if (keystore.isPresent) {
            create("personal") {
                storeFile = file(keystore.get())
                storePassword = System.getenv("MOTRIX_KEYSTORE_PASSWORD")
                keyAlias = "motrix"
                keyPassword = System.getenv("MOTRIX_KEYSTORE_PASSWORD")
            }
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("personal") ?: signingConfigs.getByName("debug")
        }
    }
    sourceSets["main"].apply {
        assets.srcDir(runtime.map { it.dir("assets") })
        jniLibs.srcDir(runtime.map { it.dir("jniLibs") })
    }
    packaging.jniLibs {
        // The programs must exist as files, because Android has to execute them.
        useLegacyPackaging = true
        keepDebugSymbols += "**/*.so"
    }
    androidResources.noCompress += "zip"
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures.buildConfig = true
    lint {
        // See targetSdk above.
        disable += listOf("ExpiredTargetSdkVersion", "OldTargetApi")
        checkReleaseBuilds = false
    }
}

kotlin.compilerOptions.jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17

val checkRuntime by tasks.registering {
    val id = runtime.map { it.file("assets/runtime.id") }
    doLast {
        check(id.get().asFile.exists()) { "Run `node runtime/build.mjs` first." }
    }
}
tasks.named("preBuild") { dependsOn(checkRuntime) }
