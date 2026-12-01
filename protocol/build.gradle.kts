plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.plugin.serialization")
}

android {
    namespace = "io.github.zeehan2005.milkynoti.protocol"
    compileSdk = 37
    compileSdkMinor = 2
    buildToolsVersion = "37.0.0"
    defaultConfig { minSdk = 26 }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-cbor:1.7.3")
}

// AGP 未声明 bundle*LocalLintAar 对 check*AarMetadata 的依赖，却把其输出目录当作必填输入，需手动补齐
tasks.matching { it.name.startsWith("bundle") && it.name.endsWith("LocalLintAar") }.configureEach {
    val variant = name.removePrefix("bundle").removeSuffix("LocalLintAar")
    dependsOn("check${variant}AarMetadata")
}
