plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.securevault"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.securevault"
        minSdk = 26
        targetSdk = 34
        versionCode = 167
        versionName = "1.6.7"
    }

    buildFeatures { compose = true }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    // === FIX: Tambahin flavorDimensions & productFlavors ===
    flavorDimensions += "edition"
    productFlavors {
        create("free") {
            dimension = "edition"
            applicationId = "com.securevault"
            versionNameSuffix = "-free"
        }
        create("pro") {
            dimension = "edition"
            applicationId = "com.securevault.pro"
            versionNameSuffix = "-pro"
        }
    }

}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2026.04.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.biometric:biometric:1.1.0")
    implementation("androidx.fragment:fragment-ktx:1.9.1")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.10.0")
    implementation("androidx.lifecycle:lifecycle-process:2.10.0")
    implementation("androidx.navigation:navigation-compose:2.10.2")
    implementation("org.apache.commons:commons-compress:1.28.0")
    implementation("commons-codec:commons-codec:1.23.0")
    testImplementation("junit:junit:4.13.2")

    // Libsu cuma di Pro (pakai kurung kurawal biar Kotlin DSL ga bingung)
    add("proImplementation", "com.github.topjohnwu.libsu:core:5.3.0")
}
