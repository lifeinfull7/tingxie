plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.local.pureime"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.local.pureime"
        minSdk = 26
        targetSdk = 34
        versionCode = 6
        versionName = "1.0.6"

        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    // 固定持久签名证书：从 v1.0.6 起每次更新均可直接覆盖安装，不再需要卸载旧版
    signingConfigs {
        create("release") {
            storeFile = file("keystore/tingxie-release.jks")
            storePassword = System.getenv("KEYSTORE_PASSWORD") ?: "tingxie2026"
            keyAlias = System.getenv("KEY_ALIAS") ?: "tingxie"
            keyPassword = System.getenv("KEY_PASSWORD") ?: "tingxie2026"
            storeType = "PKCS12"
        }
    }

    androidResources {
        noCompress += listOf("onnx", "db", "txt", "bin")
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("release")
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
    implementation(fileTree(mapOf("dir" to "libs", "include" to listOf("*.aar", "*.jar"))))
}
