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
        versionCode = 37
        versionName = "1.0.37"

        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    // 与 v1.0.6~v1.0.36 完全一致的持久签名证书：直接覆盖升级，免卸载不丢数据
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

    packaging {
        resources {
            excludes += listOf(
                "META-INF/DEPENDENCIES",
                "META-INF/LICENSE",
                "META-INF/LICENSE.txt",
                "META-INF/NOTICE",
                "META-INF/NOTICE.txt"
            )
        }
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
