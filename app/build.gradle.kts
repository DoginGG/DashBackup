plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.dashbackup.app"
    compileSdk = 36
    buildToolsVersion = "36.1.0"

    defaultConfig {
        applicationId = "com.dashbackup.app"
        minSdk = 30
        targetSdk = 36
        versionCode = 13
        versionName = "0.10.0"
    }

    // CI uses exactly the existing installation's key, never a runner-generated debug key.
    val ciKey = System.getenv("DASHBACKUP_KEYSTORE_PATH")
    if (!ciKey.isNullOrBlank()) {
        signingConfigs.getByName("debug") {
            storeFile = file(ciKey)
            storePassword = requireNotNull(System.getenv("DASHBACKUP_STORE_PASSWORD"))
            keyAlias = requireNotNull(System.getenv("DASHBACKUP_KEY_ALIAS"))
            keyPassword = requireNotNull(System.getenv("DASHBACKUP_KEY_PASSWORD"))
        }
    }
    buildTypes {
        getByName("release") { signingConfig = signingConfigs.getByName("debug") }
    }
    buildFeatures {
        compose = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    jvmToolchain(21)

    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.16.0")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.compose.material3:material3:1.3.2")
}
dependencies {
    testImplementation("junit:junit:4.13.2")
}
