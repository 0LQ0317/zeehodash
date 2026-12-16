plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.iris.zeehodash"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.iris.zeehodash"
        minSdk = 26
        targetSdk = 35
        versionCode = 2
        versionName = "1.2.0"
    }

    signingConfigs {
        create("stable") {
            storeFile = rootProject.file("keystore.jks")
            storePassword = "zeehodash"
            keyAlias = "zeehodash"
            keyPassword = "zeehodash"
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("stable")
        }
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("stable")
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
    // 无第三方依赖：仅 Android SDK + Kotlin stdlib
}
