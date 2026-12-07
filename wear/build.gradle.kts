plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

val appVersionName = providers.gradleProperty("milky.versionName").get()
val appVersionCode = providers.gradleProperty("milky.versionCode").get().toInt()

val hasSigningConfig = rootProject.extra.has("signingStoreFile")
fun signingProperty(name: String): String = rootProject.extra[name].toString()

android {
    namespace = "io.github.zeehan2005.milkynoti.wear"
    compileSdk = 37
    compileSdkMinor = 2
    buildToolsVersion = "37.0.0"

    defaultConfig {
        applicationId = "io.github.zeehan2005.milkynoti.wear"
        minSdk = 26
        targetSdk = 36
        versionCode = appVersionCode
        versionName = appVersionName
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures { compose = true }

    signingConfigs {
        if (hasSigningConfig) {
            create("release") {
                storeFile = rootProject.file(signingProperty("signingStoreFile"))
                storePassword = signingProperty("signingStorePassword")
                keyAlias = signingProperty("signingKeyAlias")
                keyPassword = signingProperty("signingKeyPassword")
            }
        }
    }
    buildTypes {
        named("release") {
            if (hasSigningConfig) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }
}

androidComponents {
    onVariants { variant ->
        variant.outputs.forEach { output ->
            output.outputFileName.set("MilkyNoti-wear-v$appVersionName.apk")
        }
    }
}

dependencies {
    implementation(project(":protocol"))
    val composeBom = platform("androidx.compose:compose-bom:2026.11.01")
    implementation(composeBom)
    implementation("androidx.wear.compose:compose-material3:1.7.2")
    implementation("androidx.wear.compose:compose-foundation:1.7.2")
    implementation("androidx.wear.compose:compose-navigation:1.7.2")
    implementation("androidx.navigation:navigation-compose:2.10.2")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.compose.material:material-icons-core")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.wear.tiles:tiles:1.6.2")
    implementation("androidx.wear.tiles:tiles-material:1.6.2")
}

tasks.matching { it.name.contains("AarMetadata") }.configureEach { enabled = false }
