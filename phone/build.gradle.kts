plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

val appVersionName = providers.gradleProperty("milky.versionName").get()
val appVersionCode = providers.gradleProperty("milky.versionCode").get().toInt()

val hasSigningConfig = rootProject.extra.has("signingStoreFile")
fun signingProperty(name: String): String = rootProject.extra[name].toString()

android {
    namespace = "io.github.zeehan2005.milkynoti.phone"
    compileSdk = 37
    compileSdkMinor = 2
    buildToolsVersion = "37.0.0"

    defaultConfig {
        applicationId = "io.github.zeehan2005.milkynoti.phone"
        minSdk = 26
        targetSdk = 37
        versionCode = appVersionCode
        versionName = appVersionName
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
            output.outputFileName.set("MilkyNoti-phone-v$appVersionName.apk")
        }
    }
}

dependencies {
    implementation(project(":protocol"))
    val composeBom = platform("androidx.compose:compose-bom:2026.11.01")
    implementation(composeBom)
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.compose.animation:animation")
    implementation("androidx.navigation:navigation-compose:2.10.2")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.11.1")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.11.1")
    implementation("androidx.datastore:datastore-preferences:1.3.0")
    implementation("androidx.core:core-ktx:1.19.1")
    debugImplementation("androidx.compose.ui:ui-tooling")
}

tasks.matching { it.name.contains("AarMetadata") }.configureEach { enabled = false }
