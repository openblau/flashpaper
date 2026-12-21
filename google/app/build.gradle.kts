import java.io.StringReader
import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

// Automatically activate Firebase / Google Services whenever google/app/google-services.json is dropped in,
// while keeping clean CI and unconfigured local builds green without requiring private Firebase files.
if (layout.projectDirectory.file("google-services.json").asFile.exists()) {
    apply(plugin = "com.google.gms.google-services")
}

val localProps = Properties().apply {
    val content = providers.fileContents(rootProject.layout.projectDirectory.file("local.properties")).asText.orNull
    if (!content.isNullOrBlank()) load(StringReader(content))
}

fun secretProp(name: String): String =
    localProps.getProperty(name)?.trim()?.takeIf { it.isNotEmpty() }
        ?: providers.gradleProperty(name).orNull?.trim()?.takeIf { it.isNotEmpty() }
        ?: providers.environmentVariable(name).orNull?.trim()?.takeIf { it.isNotEmpty() }
        ?: ""

android {
    namespace = "com.joeblau.flashpaper"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.joeblau.flashpaper"
        minSdk = 29
        targetSdk = 36
        versionCode = providers.gradleProperty("FLASHPAPER_VERSION_CODE").orNull?.toIntOrNull() ?: 18
        versionName = providers.gradleProperty("FLASHPAPER_VERSION_NAME").orNull ?: "1.0.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        vectorDrawables { useSupportLibrary = true }

        val spotifyClientId = secretProp("SPOTIFY_CLIENT_ID")
        val mapsApiKey = secretProp("MAPS_API_KEY")
        val weatherApiKey = secretProp("WEATHER_API_KEY")
        val googleWebClientId = secretProp("GOOGLE_WEB_CLIENT_ID")

        buildConfigField("String", "SPOTIFY_CLIENT_ID", "\"$spotifyClientId\"")
        buildConfigField("String", "WEATHER_API_KEY", "\"$weatherApiKey\"")
        buildConfigField("String", "GOOGLE_WEB_CLIENT_ID", "\"$googleWebClientId\"")
        buildConfigField("boolean", "FLASHPAPER_GCP_TESTS", providers.gradleProperty("flashpaperGcpTests").orNull ?: "false")
        buildConfigField("boolean", "FLASHPAPER_SIGN_IN_TESTS", providers.gradleProperty("flashpaperSignInTests").orNull ?: "false")
        buildConfigField("boolean", "FLASHPAPER_WEATHER_TESTS", providers.gradleProperty("flashpaperWeatherTests").orNull ?: "false")

        manifestPlaceholders["MAPS_API_KEY"] = mapsApiKey
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
        unitTests.isIncludeAndroidResources = true
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
            excludes += "/META-INF/versions/9/OSGI-INF/MANIFEST.MF"
        }
    }
}

dependencies {
    implementation(project(":core:model"))
    implementation(project(":core:design"))
    implementation(project(":core:haptics"))
    implementation(project(":core:crypto"))
    implementation(project(":core:metadata"))
    implementation(project(":core:fx"))
    implementation(project(":core:sensors"))
    implementation(project(":core:music"))
    implementation(project(":core:camera"))
    implementation(project(":core:editor"))
    implementation(project(":core:pairing"))
    implementation(project(":core:cloud"))
    implementation(project(":feature:auth"))
    implementation(project(":feature:camera"))
    implementation(project(":feature:playback"))
    implementation(project(":feature:groups"))
    implementation(project(":feature:menu"))
    implementation(project(":feature:saved"))
    implementation(project(":feature:messages"))

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.profileinstaller)
    implementation(libs.androidx.core.splashscreen)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.process)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.okhttp)
    implementation(libs.coil.compose)
    implementation(libs.coil.network.okhttp)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.ui.tooling.preview)
    debugImplementation(libs.androidx.compose.ui.tooling)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.datastore.preferences)
    testImplementation(libs.androidx.compose.ui.test.junit4)
    testImplementation(libs.androidx.compose.ui.test.manifest)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.camera.view)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.rules)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
}
