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

// 临时：让现有的 :app:assembleDebug 工作流同时产出 SU7 模拟器 APK
// （把 sim-debug.apk 复制到 workflow 固定的 app-debug.apk 输出路径）
tasks.matching { it.name == "assembleDebug" }.configureEach {
    dependsOn(":sim:assembleDebug")
    doLast {
        val simApk = rootProject.file("sim/build/outputs/apk/debug/sim-debug.apk")
        val outDir = file("build/outputs/apk/debug")
        if (simApk.exists()) {
            outDir.mkdirs()
            simApk.copyTo(File(outDir, "app-debug.apk"), overwrite = true)
        }
    }
}
