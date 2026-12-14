import java.io.File
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val keystoreProperties: Properties? = listOf(
    rootProject.file("release-keystore.properties"),
    rootProject.file("../android/release-keystore.properties"),
).firstOrNull { it.exists() }?.let { propFile ->
    Properties().apply { propFile.inputStream().use { load(it) } }
}

fun resolveKeystoreFile(props: Properties): File {
    val path = props.getProperty("storeFile")
    val localFile = rootProject.file(path)
    return if (localFile.exists()) localFile else rootProject.file("../android/$path")
}

android {
    namespace = "com.zulip.webview"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.zulipmobile.webview"
        minSdk = 26
        targetSdk = 35
        versionCode = 9
        versionName = "1.2.3"
        ndk {
            abiFilters += "arm64-v8a"
        }
    }

    testOptions {
        unitTests.isIncludeAndroidResources = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    signingConfigs {
        create("release") {
            val envStore = System.getenv("SIGNING_STORE_FILE")?.takeIf { it.isNotBlank() }
            if (envStore != null) {
                storeFile = file(envStore)
                storePassword = System.getenv("SIGNING_STORE_PASSWORD")
                keyAlias = System.getenv("SIGNING_KEY_ALIAS")
                keyPassword = System.getenv("SIGNING_KEY_PASSWORD")
                enableV1Signing = true
                enableV2Signing = true
                enableV3Signing = true
            } else if (keystoreProperties != null) {
                storeFile = resolveKeystoreFile(keystoreProperties)
                storePassword = keystoreProperties.getProperty("storePassword")
                keyAlias = keystoreProperties.getProperty("keyAlias")
                keyPassword = keystoreProperties.getProperty("keyPassword")
                enableV1Signing = true
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            isShrinkResources = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            val releaseConfig = signingConfigs.getByName("release")
            if (releaseConfig.storeFile != null) {
                signingConfig = releaseConfig
            }
        }
    }

    lint {
        checkAllWarnings = true
        warningsAsErrors = true
        disable += "AndroidGradlePluginVersion"
        disable += "GradleDependency"
        disable += "OldTargetApi"
        disable += "SetTextI18n"
        disable += "ChromeOsAbiSupport"
    }
}

kotlin {
    compilerOptions {
        jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17
    }
}

tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinJvmCompile>().configureEach {
    compilerOptions.allWarningsAsErrors = name.contains("Release")
}

dependencies {
    implementation("androidx.core:core-ktx:1.17.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.activity:activity-ktx:1.10.1")
    implementation("androidx.work:work-runtime-ktx:2.10.0")
    implementation("org.mozilla.geckoview:geckoview-arm64-v8a:150.0.20260511200624")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    testImplementation("org.robolectric:robolectric:4.14.1")
    testImplementation("androidx.test:core:1.6.1")
    testImplementation("androidx.work:work-testing:2.10.0")
}
