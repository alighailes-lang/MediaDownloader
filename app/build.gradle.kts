plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

val commercialVersionName: String =
    providers.gradleProperty("commercialVersionName").orNull?.takeIf { it.isNotBlank() }
        ?: providers.environmentVariable("COMMERCIAL_VERSION_NAME").orNull?.takeIf { it.isNotBlank() }
        ?: "1.0.0"
val commercialVersionCode: Int =
    providers.environmentVariable("COMMERCIAL_VERSION_CODE").orNull
        ?.trim()
        ?.toIntOrNull()
        ?: 18

fun configurableValue(envName: String, propertyName: String): String {
    return providers.environmentVariable(envName).orNull?.trim()?.takeIf { it.isNotEmpty() }
        ?: providers.gradleProperty(propertyName).orNull?.trim()?.takeIf { it.isNotEmpty() }
        ?: providers.gradleProperty(envName).orNull?.trim()?.takeIf { it.isNotEmpty() }
        ?: ""
}

fun buildConfigString(value: String): String {
    return "\"${value.replace("\\", "\\\\").replace("\"", "\\\"")}\""
}

val telemetryEndpoint: String = configurableValue("TELEMETRY_ENDPOINT", "telemetryEndpoint")
val revocationEndpoint: String = configurableValue("REVOCATION_ENDPOINT", "revocationEndpoint")
val errorReportEndpoint: String = configurableValue("ERROR_REPORT_ENDPOINT", "errorReportEndpoint")

val keystorePath: String? = providers.environmentVariable("KEYSTORE_PATH").orNull
    ?.takeIf { it.isNotBlank() }
val releaseKeystoreFile = keystorePath?.let { file(it) }
val hasReleaseSigning = releaseKeystoreFile?.exists() == true
if (!keystorePath.isNullOrBlank() && !hasReleaseSigning) {
    throw GradleException("KEYSTORE_PATH is set but does not point to an existing keystore file")
}
if (hasReleaseSigning) {
    val missingSigningVars = listOf("RELEASE_STORE_PASSWORD", "RELEASE_KEY_ALIAS", "RELEASE_KEY_PASSWORD")
        .filter { providers.environmentVariable(it).orNull.isNullOrBlank() }
    if (missingSigningVars.isNotEmpty()) {
        throw GradleException(
            "Missing signing environment variables: ${missingSigningVars.joinToString(", ")}"
        )
    }
}

android {
    namespace = "com.mediadownloader"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.mediadownloader"
        minSdk = 24
        targetSdk = 35
        versionCode = commercialVersionCode
        versionName = commercialVersionName
        buildConfigField("String", "TELEMETRY_ENDPOINT", buildConfigString(telemetryEndpoint))
        buildConfigField("String", "REVOCATION_ENDPOINT", buildConfigString(revocationEndpoint))
        buildConfigField("String", "ERROR_REPORT_ENDPOINT", buildConfigString(errorReportEndpoint))

        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
    }

    flavorDimensions += "distribution"

    productFlavors {
        create("commercial") {
            dimension = "distribution"
            versionCode = commercialVersionCode
            versionName = commercialVersionName
        }
    }

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                releaseKeystoreFile?.let { storeFile = it }
                storePassword = providers.environmentVariable("RELEASE_STORE_PASSWORD").orNull
                keyAlias = providers.environmentVariable("RELEASE_KEY_ALIAS").orNull
                keyPassword = providers.environmentVariable("RELEASE_KEY_PASSWORD").orNull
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
            if (hasReleaseSigning) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a", "armeabi-v7a")
            isUniversalApk = true
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.10.01")
    implementation(composeBom)

    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    debugImplementation("androidx.compose.ui:ui-tooling")

    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jsoup:jsoup:1.18.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    implementation("io.github.junkfood02.youtubedl-android:library:0.17.4")
    implementation("io.github.junkfood02.youtubedl-android:ffmpeg:0.17.4")
    implementation("io.github.junkfood02.youtubedl-android:aria2c:0.17.4")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}




