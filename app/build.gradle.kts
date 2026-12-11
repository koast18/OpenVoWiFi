import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.furwolf.openvowifi"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.furwolf.openvowifi"
        minSdk = 28
        targetSdk = 37
        versionCode = 6
        versionName = (project.findProperty("appVersionName") as? String) ?: "2.3.0"
    }

    // 可选签名：通过环境变量注入（CI 用 9eSIM 社区证书）。未注入时产出 unsigned APK。
    val signingEnvFile: String? = System.getenv("OVW_KS_FILE")
    signingConfigs {
        if (signingEnvFile != null) {
            create("release") {
                storeFile = file(signingEnvFile)
                storePassword = System.getenv("OVW_KS_PASS")
                keyAlias = System.getenv("OVW_KEY_ALIAS")
                keyPassword = System.getenv("OVW_KEY_PASS")
                storeType = "JKS"
                // 同时开启 v1/v2/v3，保证老解析器与第三方工具都能读到 package info
                enableV1Signing = true
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            // 由 AGP 在打包阶段完成对齐 + 签名，避免签名后再 zipalign 破坏签名块
            if (signingEnvFile != null) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    packaging {
        resources {
            excludes += setOf(
                "/META-INF/{AL2.0,LGPL2.1}",
                "META-INF/*.version",
                "DebugProbesKt.bin"
            )
        }
    }

    buildFeatures {
        compose = true
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_21)
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2026.09.00")
    implementation(composeBom)

    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")

    // 外置 USB CCID 读卡器（io.ustun.ccid，Apache-2.0，已 vendor 到 src/main/java/io/ustun/ccid）
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
}
