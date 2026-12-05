plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.google.devtools.ksp")
    id("com.google.dagger.hilt.android")
    id("androidx.room")
    id("androidx.baselineprofile")
}

fun String.asBuildConfigString(): String =
    "\"${replace("\\", "\\\\").replace("\"", "\\\"")}\""

val telegramApiId = providers.gradleProperty("MEOWZIX_TELEGRAM_API_ID")
    .orElse(providers.environmentVariable("MEOWZIX_TELEGRAM_API_ID"))
    .getOrElse("")
val telegramApiHash = providers.gradleProperty("MEOWZIX_TELEGRAM_API_HASH")
    .orElse(providers.environmentVariable("MEOWZIX_TELEGRAM_API_HASH"))
    .getOrElse("")
val releaseKeystorePath = providers.gradleProperty("MEOWZIX_RELEASE_KEYSTORE")
    .orElse(providers.environmentVariable("MEOWZIX_RELEASE_KEYSTORE"))
    .getOrElse("")
val releaseStorePassword = providers.gradleProperty("MEOWZIX_RELEASE_STORE_PASSWORD")
    .orElse(providers.environmentVariable("MEOWZIX_RELEASE_STORE_PASSWORD"))
    .getOrElse("")
val releaseKeyAlias = providers.gradleProperty("MEOWZIX_RELEASE_KEY_ALIAS")
    .orElse(providers.environmentVariable("MEOWZIX_RELEASE_KEY_ALIAS"))
    .getOrElse("")
val releaseKeyPassword = providers.gradleProperty("MEOWZIX_RELEASE_KEY_PASSWORD")
    .orElse(providers.environmentVariable("MEOWZIX_RELEASE_KEY_PASSWORD"))
    .getOrElse("")
val releaseSigningConfigured = listOf(
    releaseKeystorePath,
    releaseStorePassword,
    releaseKeyAlias,
    releaseKeyPassword,
).all(String::isNotBlank)

// Opt-in side-by-side installation for Phase 5 physical-device verification.
val phase5IsolatedDeviceTest = providers.gradleProperty("MEOWZIX_PHASE5_DEVICE_TEST")
    .map(String::toBooleanStrict)
    .orElse(false)

android {
    namespace = "dev.behradhz.meowzix"
    // Build against the standard API 37 SDK required by current AndroidX.
    // Runtime behavior intentionally stays targeted to Android 16 / API 36.
    compileSdk = 37

    defaultConfig {
        applicationId = "dev.behradhz.meowzix"
        minSdk = 26
        targetSdk = 36
        versionCode = 16
        versionName = "1.0.2"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        buildConfigField("String", "TELEGRAM_API_ID", telegramApiId.asBuildConfigString())
        buildConfigField("String", "TELEGRAM_API_HASH", telegramApiHash.asBuildConfigString())
        // Public channel identity is build-time configuration, never a bot token or credential.
        buildConfigField("String", "ANNOUNCEMENT_CHANNEL", providers.gradleProperty("MEOWZIX_ANNOUNCEMENT_CHANNEL")
            .orElse(providers.environmentVariable("MEOWZIX_ANNOUNCEMENT_CHANNEL")).getOrElse("meowzix_player").asBuildConfigString())
        buildConfigField("String", "ANNOUNCEMENT_CHAT_ID", providers.gradleProperty("MEOWZIX_ANNOUNCEMENT_CHAT_ID")
            .orElse(providers.environmentVariable("MEOWZIX_ANNOUNCEMENT_CHAT_ID")).getOrElse("-1006097118396").asBuildConfigString())
    }

    signingConfigs {
        if (releaseSigningConfigured) {
            create("release") {
                storeFile = file(releaseKeystorePath)
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }

    buildTypes {
        getByName("debug") {
            if (phase5IsolatedDeviceTest.get()) applicationIdSuffix = ".phase5test"
        }
        getByName("release") {
            if (releaseSigningConfigured) {
                signingConfig = signingConfigs.getByName("release")
            }
            isDebuggable = false
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"
    }
}

kotlin {
    compilerOptions {
        optIn.add("androidx.compose.material3.ExperimentalMaterial3Api")
    }
}

room {
    schemaDirectory("$projectDir/schemas")
}

// MigrationTestHelper reads schemas from androidTest assets. Room writes the current generated
// schema into app/schemas via copyRoomSchemas, so finish that staging step before the test-assets
// task snapshots the directory. This keeps historical schemas as migration inputs while ensuring
// the current target schema is available for validation in the same clean CI checkout.
tasks.configureEach {
    if (name.startsWith("copyRoomSchemasToAndroidTestAssets")) {
        dependsOn("copyRoomSchemas")
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2026.08.00")
    val serializationBom = platform("org.jetbrains.kotlinx:kotlinx-serialization-bom:1.8.1")
    implementation(composeBom)
    implementation(serializationBom)
    androidTestImplementation(composeBom)
    androidTestImplementation(serializationBom)

    implementation("androidx.core:core-ktx:1.19.0")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.animation:animation")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    debugImplementation("androidx.compose.ui:ui-tooling")

    // Stable Haze v1 preserves backdrop blur without requiring the Android 37.2 preview SDK.
    implementation("dev.chrisbanes.haze:haze:1.6.10")

    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.11.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.11.0")
    implementation("androidx.hilt:hilt-lifecycle-viewmodel-compose:1.3.0")
    implementation("androidx.navigation:navigation-compose:2.9.8")
    implementation("androidx.work:work-runtime-ktx:2.11.2")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-guava:1.10.2")

    implementation("androidx.room:room-runtime:2.8.5")
    implementation("androidx.room:room-ktx:2.8.5")
    implementation("androidx.room:room-paging:2.8.5")
    implementation("androidx.paging:paging-runtime-ktx:3.5.1")
    implementation("androidx.paging:paging-compose:3.5.1")
    ksp("androidx.room:room-compiler:2.8.5")

    implementation("com.google.dagger:hilt-android:2.60.1")
    ksp("com.google.dagger:hilt-compiler:2.60.1")

    implementation("androidx.datastore:datastore-preferences:1.2.0")
    implementation("androidx.media3:media3-exoplayer:1.11.1")
    implementation("androidx.media3:media3-session:1.11.1")
    implementation("androidx.profileinstaller:profileinstaller:1.4.1")
    implementation("io.github.tdlib-android:core:0.1.0")
    implementation("com.googlecode.libphonenumber:libphonenumber:9.0.43")

    baselineProfile(project(":baselineprofile"))

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    androidTestImplementation("androidx.test:core-ktx:1.7.0")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.7.0")
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    androidTestImplementation("androidx.room:room-testing:2.8.5")
    androidTestImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}
