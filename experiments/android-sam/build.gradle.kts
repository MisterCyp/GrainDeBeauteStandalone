plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("com.chaquo.python")
}

android {
    namespace = "com.grainbeaute.samlab"
    compileSdk = 34
    defaultConfig {
        applicationId = "com.grainbeaute.samlab"
        minSdk = 24
        targetSdk = 34
        versionCode = 1
        versionName = "0.1"
        ndk { abiFilters += listOf("arm64-v8a", "x86_64") }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    androidResources { noCompress += "onnx" }
    packaging { resources.excludes += "/META-INF/{AL2.0,LGPL2.1}" }
}

chaquopy {
    sourceSets.getByName("main") {
        srcDir(rootProject.file("app/src/main/python"))
    }
    defaultConfig {
        pip {
            install("numpy")
            install("opencv-python-headless")
        }
    }
}

dependencies {
    implementation("androidx.activity:activity-ktx:1.8.2")
    implementation("androidx.exifinterface:exifinterface:1.3.7")
    implementation("androidx.camera:camera-camera2:1.3.1")
    implementation("androidx.camera:camera-lifecycle:1.3.1")
    implementation("androidx.camera:camera-view:1.3.1")
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.22.0")
}

tasks.named("preBuild") {
    doFirst {
        for (name in listOf("encoder.onnx", "decoder.onnx", "SAM2-LICENSE.txt")) {
            check(file("src/main/assets/$name").isFile) {
                "Poids SAM manquants. Exécuter experiments/android-sam/download-model.ps1."
            }
        }
    }
}
