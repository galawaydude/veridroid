plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}

val sdkRoot = providers.environmentVariable("ANDROID_HOME").orNull
    ?: providers.environmentVariable("ANDROID_SDK_ROOT").orNull
val hasNdk = providers.environmentVariable("ANDROID_NDK_HOME").orNull?.let { file(it).isDirectory } == true
    || (sdkRoot != null && file("$sdkRoot/ndk").listFiles()?.any { it.isDirectory } == true)
val hasLlamaSubmodule = file("src/main/cpp/llama.cpp/CMakeLists.txt").isFile
val enableNativeBuild = providers.gradleProperty("buildNativeLlama").orNull?.toBoolean()
    ?: (hasNdk && hasLlamaSubmodule)

android {
    namespace = "dev.veridroid.llama"
    compileSdk = 36
    buildToolsVersion = "37.0.0"

    defaultConfig {
        minSdk = 33
        if (enableNativeBuild) {
            ndk {
                abiFilters += listOf("arm64-v8a", "x86_64")
            }
            externalNativeBuild {
                cmake {
                    arguments += listOf(
                        "-DGGML_BACKEND_DL=ON",
                        "-DGGML_CPU_ALL_VARIANTS=ON",
                        "-DGGML_NATIVE=OFF",
                        "-DGGML_LLAMAFILE=OFF",
                        "-DLLAMA_OPENSSL=OFF",
                        "-DLLAMA_BUILD_TESTS=OFF",
                        "-DLLAMA_BUILD_EXAMPLES=OFF",
                        "-DLLAMA_BUILD_SERVER=OFF"
                    )
                }
            }
        }
    }

    if (enableNativeBuild) {
        externalNativeBuild {
            cmake {
                path = file("src/main/cpp/CMakeLists.txt")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation(project(":core"))
    implementation(libs.kotlinx.coroutines.android)
}
