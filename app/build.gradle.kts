plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.tyy.aitranslate"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.tyy.aitranslate"
        minSdk = 26
        targetSdk = 34
        versionCode = 87
        versionName = "2.3.39"

        vectorDrawables {
            useSupportLibrary = true
        }
    }

    signingConfigs {
        create("release") {
            // 签名密钥与密码通过环境变量提供（CI 用 GitHub Secrets 注入），
            // 不要把 keystore 或明文密码提交进仓库。
            val storePwd = System.getenv("KEYSTORE_PASSWORD").orEmpty()
            storeFile = file("../keystore/release.p12")
            storeType = "PKCS12"
            storePassword = storePwd
            keyAlias = System.getenv("KEY_ALIAS") ?: "aitranslate"
            keyPassword = System.getenv("KEY_PASSWORD") ?: storePwd
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("release")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    buildFeatures {
        buildConfig = true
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
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.activity:activity-ktx:1.9.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("androidx.drawerlayout:drawerlayout:1.2.0")
    implementation("androidx.exifinterface:exifinterface:1.3.7")
}
