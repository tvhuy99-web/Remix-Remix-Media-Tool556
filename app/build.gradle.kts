import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

val keystoreProperties = Properties()
val keystorePropertiesFile = rootProject.file("keystore.properties")
val hasReleaseKeystore = keystorePropertiesFile.isFile
val ciKeystoreFile = rootProject.file(".ci/mediatool-ci-debug.keystore")
val hasCiKeystore = ciKeystoreFile.isFile
if (hasReleaseKeystore) {
    keystorePropertiesFile.inputStream().use(keystoreProperties::load)
}

android {
    namespace = "com.aistudio.mediatool"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.aistudio.mediatool"
        minSdk = 24
        targetSdk = 36
        versionCode = 8
        versionName = "1.3.3"
        // Float32 spatial preview is now the default playback path for modes 1/2.
        // Retain the existing build property for an explicit compatibility build.
        buildConfigField("boolean", "SPATIAL_FLOAT_PREVIEW",
            providers.gradleProperty("spatialFloatPreview").orNull?.toBooleanStrictOrNull()?.toString() ?: "true")

        // FFmpegKit maintained chỉ phát hành binary Maven cho arm64-v8a.
        // Giới hạn cả APK và App Bundle để không tạo artifact cài được nhưng
        // lỗi native ngay khi gọi FFmpeg trên ABI khác.
        ndk {
            abiFilters += "arm64-v8a"
        }
        externalNativeBuild {
            cmake {
                cppFlags += listOf("-std=c++17")
                arguments += listOf("-DANDROID_STL=c++_shared")
            }
        }

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        vectorDrawables.useSupportLibrary = true
    }

    signingConfigs {
        if (hasCiKeystore) {
            create("ciDebug") {
                storeFile = ciKeystoreFile
                storePassword = "android"
                keyAlias = "androiddebugkey"
                keyPassword = "android"
            }
        }
        if (hasReleaseKeystore) {
            create("release") {
                storeFile = file(requireNotNull(keystoreProperties.getProperty("storeFile")) {
                    "Thiếu storeFile trong keystore.properties"
                })
                storePassword = requireNotNull(keystoreProperties.getProperty("storePassword")) {
                    "Thiếu storePassword trong keystore.properties"
                }
                keyAlias = requireNotNull(keystoreProperties.getProperty("keyAlias")) {
                    "Thiếu keyAlias trong keystore.properties"
                }
                keyPassword = requireNotNull(keystoreProperties.getProperty("keyPassword")) {
                    "Thiếu keyPassword trong keystore.properties"
                }
            }
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
            if (hasCiKeystore) {
                signingConfig = signingConfigs.getByName("ciDebug")
            }
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            if (hasReleaseKeystore) {
                signingConfig = signingConfigs.getByName("release")
            } else if (hasCiKeystore) {
                signingConfig = signingConfigs.getByName("ciDebug")
            }
        }
        create("internal") {
            initWith(getByName("release"))
            applicationIdSuffix = ".internal"
            versionNameSuffix = "-internal"
            signingConfig = if (hasCiKeystore) {
                signingConfigs.getByName("ciDebug")
            } else {
                signingConfigs.getByName("debug")
            }
            matchingFallbacks += listOf("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
        freeCompilerArgs += listOf("-Xjvm-default=all")
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    androidResources {
        // Model được tải vào filesDir, nhưng giữ quy tắc này cho các model LiteRT nhỏ có thể đóng gói sau này.
        noCompress += listOf("tflite", "wav", "ogg")
    }

    packaging {
        resources.excludes += setOf(
            "/META-INF/{AL2.0,LGPL2.1}",
            "META-INF/DEPENDENCIES",
            "META-INF/LICENSE*",
            "META-INF/NOTICE*",
        )
        jniLibs {
            useLegacyPackaging = false
            // FFmpegKit, ONNX Runtime và LiteRT có thể cùng đóng gói libc++_shared.so.
            // CI mở từng APK để xác nhận ARM64 chỉ còn một bản.
            pickFirsts += setOf("lib/**/libc++_shared.so")
        }
    }

    lint {
        abortOnError = true
        checkReleaseBuilds = true
        warningsAsErrors = false
        disable += setOf("ObsoleteSdkInt")
    }

    testOptions {
        unitTests.isIncludeAndroidResources = true
    }
}

dependencies {
    implementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(platform(libs.androidx.compose.bom))

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.viewmodel.ktx)
    implementation(libs.androidx.navigation.compose)

    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.extended)

    implementation(libs.androidx.media3.common)
    implementation(libs.androidx.media3.exoplayer)
    implementation(libs.androidx.media3.ui)
    implementation(libs.androidx.media3.transformer)
    implementation(libs.androidx.media3.effect)

    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.okhttp)
    implementation(libs.onnxruntime.android)
    implementation(libs.litert)
    implementation(libs.ffmpeg.kit.full)
    // FFmpegKit 8.1.7 AAR currently does not reliably expose this runtime dependency.
    implementation(libs.smart.exception.java)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation("org.json:json:20240303")
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)

    debugImplementation(libs.androidx.compose.ui.tooling)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
}


if (!hasReleaseKeystore && !hasCiKeystore) {
    afterEvaluate {
        tasks.matching { task ->
            task.name.contains("Release", ignoreCase = false) &&
                (task.name.startsWith("assemble") || task.name.startsWith("bundle") || task.name.startsWith("package"))
        }.configureEach {
            doFirst {
                error("Bản release yêu cầu keystore.properties hoặc .ci/mediatool-ci-debug.keystore. Dùng assembleInternal để tạo APK cài thử bằng debug key.")
            }
        }
    }
}
