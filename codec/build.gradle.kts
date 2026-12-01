plugins {
    id("com.android.library")
}

// Image codecs without the editor: Android's ImageDecoder plus native decoders for the files it
// rejects or decodes inaccurately, animation frames, TIFF pages and the metadata that orients them,
// and the native encoders. One native library, since libtiff already links the JPEG and WebP encoders.
android {
    namespace = "io.github.nielstron.brushkin.codec"
    compileSdk = 36
    ndkVersion = "27.1.12297006"
    externalNativeBuild { cmake { path = file("src/main/cpp/CMakeLists.txt"); version = "3.22.1" } }

    defaultConfig {
        minSdk = 29
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }
        consumerProguardFiles("consumer-rules.pro")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation("org.aomedia.avif.android:avif:1.3.0.841110fd")
}

kotlin {
    compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }
}
