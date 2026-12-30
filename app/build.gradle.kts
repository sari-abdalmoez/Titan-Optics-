import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.titan.optics"
    compileSdk = 35

    ndkVersion = "27.2.12479018"

    defaultConfig {
        applicationId = "com.titan.optics"
        minSdk = 30
        targetSdk = 34
        versionCode = 43
        versionName = "26.3.14"
        externalNativeBuild {
            cmake {
                cppFlags += "-std=c++17"
                arguments += "-DANDROID_STL=c++_shared"
            }
        }
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }


    androidResources {
        noCompress += "tflite"
        noCompress += "onnx"
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/titan_astro/CMakeLists.txt")
            version = "3.22.1"
        }
    }

}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-ktx:1.9.0")
    implementation("androidx.exifinterface:exifinterface:1.3.7")

    // Optional, on-device NAFNet GPU restoration. The denoiser is only activated when its
    // validated .tflite asset is present; otherwise Titan uses its existing spatial GL path.
    implementation("com.google.ai.edge.litert:litert:2.3.0")
    implementation("com.google.ai.edge.litert:litert-gpu:2.3.0")

    // 4xPurePhoto-span.onnx super-resolution model for 9x/10x super-zoom (see zoom/ZoomSuperRes.kt).
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.19.2")

    // Bundled ML Kit models: available immediately and run locally without a model download.
    implementation("com.google.mlkit:face-detection:16.1.7")
    implementation("com.google.mlkit:image-labeling:17.0.9")
    // Optional on-device object detection/tracking used only while Smart Focus (F) is enabled.
    // The basic Camera2 continuous AF path remains independent if the Play-services model is unavailable.
    implementation("com.google.mlkit:object-detection:17.0.2")
    implementation("com.google.mlkit:segmentation-selfie:16.0.0-beta6")

    // Offline single-image hair matte from the bundled MediaPipe Image Segmenter model.
    implementation("com.google.mediapipe:tasks-vision:0.10.14")

    testImplementation("junit:junit:4.13.2")
}
