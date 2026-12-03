plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

// 发布签名从环境变量读取，切勿把 keystore 或密码提交到仓库
val releaseStorePath = System.getenv("PIBUTLER_KEYSTORE")
val releaseStorePassword = System.getenv("PIBUTLER_KEYSTORE_PASSWORD")
val releaseKeyAlias = System.getenv("PIBUTLER_KEY_ALIAS")
val releaseKeyPassword = System.getenv("PIBUTLER_KEY_PASSWORD")
val hasReleaseSigning = !releaseStorePath.isNullOrBlank() &&
        !releaseStorePassword.isNullOrBlank() &&
        !releaseKeyAlias.isNullOrBlank() &&
        !releaseKeyPassword.isNullOrBlank()

android {
    namespace = "io.workbuddy.pibutler"
    compileSdk = 36

    defaultConfig {
        applicationId = "io.workbuddy.pibutler"
        minSdk = 24
        targetSdk = 35
        versionCode = 13
        versionName = "1.3.0"
    }

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = file(releaseStorePath!!)
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            if (hasReleaseSigning) signingConfig = signingConfigs.getByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures {
        compose = true
    }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2025.06.00"))
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("com.github.mwiede:jsch:2.28.8")
    // JSch 的 ssh-ed25519/ed448 支持需要 Bouncy Castle
    implementation("org.bouncycastle:bcprov-jdk18on:1.78.1")
}
