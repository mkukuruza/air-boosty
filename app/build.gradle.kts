plugins {
    id("com.android.application") version "8.13.1"
    id("org.jetbrains.kotlin.android") version "2.2.0"
}

val targets = listOf("armeabi-v7a", "arm64-v8a", "x86_64")
val selected = providers.gradleProperty("abis").orNull?.split(",") ?: targets
require(selected.isNotEmpty() && targets.containsAll(selected))

android {
    namespace = "local.tv.client"
    compileSdk = 35
    ndkVersion = "28.2.13676358"
    defaultConfig {
        applicationId = "io.github.mkukuruza.airboosty"
        minSdk = 24
        targetSdk = 34
        testInstrumentationRunner = "local.tv.client.ViewerChecks"
        versionCode = 3
        versionName = "1.1.0"
    }
    splits {
        abi {
            isEnable = true
            reset()
            include(*selected.toTypedArray())
            isUniversalApk = false
        }
    }
    buildTypes {
        debug { applicationIdSuffix = ".debug" }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    sourceSets["main"].jniLibs.srcDir(layout.buildDirectory.dir("native/jni"))
}

kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }

val compileFeed by tasks.registering(Exec::class) {
    val core = rootProject.file("feed-core")
    val dest = layout.buildDirectory.dir("native")
    inputs.files(fileTree(core) { include("src/**", "Cargo.*", "glue.c") }, rootProject.file("tools/native.sh"))
    inputs.property("abis", selected)
    outputs.dir(dest.map { it.dir("jni") })
    workingDir = rootDir
    commandLine("bash", "tools/native.sh", dest.get().asFile.absolutePath, *selected.toTypedArray())
}
tasks.named("preBuild") { dependsOn(compileFeed) }

dependencies {
    val media3 = "1.7.1"
    implementation("androidx.media3:media3-exoplayer:$media3")
    implementation("androidx.media3:media3-exoplayer-hls:$media3")
    implementation("androidx.media3:media3-exoplayer-dash:$media3")
    implementation("com.google.zxing:core:3.5.3")
    implementation("com.neovisionaries:nv-websocket-client:2.14")
    testImplementation("junit:junit:4.13.2")
}
