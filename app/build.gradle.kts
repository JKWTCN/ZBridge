plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "com.icloudwar.zbridge"
    ndkVersion = "28.0.12674087"
    compileSdk {
        version = release(36)
    }

    defaultConfig {
        applicationId = "com.icloudwar.zbridge"
        minSdk = 24
        targetSdk = 36
        versionCode = 2
        versionName = "1.1"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64")
        }
        externalNativeBuild {
            ndkBuild {
                arguments += "BIRD_WEIGHTS_DIR=${layout.buildDirectory.dir("generated/bird").get().asFile.absolutePath}"
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    buildFeatures {
        compose = true
    }
    androidResources.noCompress += "tflite"
    externalNativeBuild {
        ndkBuild {
            path = file("src/main/cpp/Android.mk")
        }
    }
}

// Keep the binary model in source control; generate a portable C include for NDK Clang.
val generateBirdWeights by tasks.registering {
    val weights = layout.projectDirectory.file("src/main/cpp/bird_weights.bin")
    val header = layout.buildDirectory.file("generated/bird/bird_weights.inc")
    inputs.file(weights)
    outputs.file(header)
    doLast {
        header.get().asFile.apply {
            parentFile.mkdirs()
            writeText(weights.asFile.readBytes().asList().chunked(32).joinToString(",\n") { row ->
                row.joinToString(",") { (it.toInt() and 255).toString() }
            })
        }
    }
}
tasks.configureEach {
    if (name.startsWith("configureNdkBuild") || name.startsWith("buildNdkBuild")) {
        dependsOn(generateBirdWeights)
    }
}

dependencies {
    implementation(libs.litert.core)
    implementation(libs.litert.gpu)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    debugImplementation(libs.androidx.compose.ui.tooling)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
}
