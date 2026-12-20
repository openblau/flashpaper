plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "com.joeblau.flashpaper.core.cloud"
    compileSdk = 36

    defaultConfig {
        minSdk = 29
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildFeatures { buildConfig = true }
    buildTypes {
        for (env in listOf("development", "production")) {
            val config = layout.projectDirectory.file(System.getProperty("user.home") + "/.config/flashpaper/cloudkit-" + env)
            val token = providers.environmentVariable("CLOUDKIT_" + env.uppercase())
                .orElse(providers.fileContents(config).asText).orNull?.trim().orEmpty()
            require(token.isEmpty() || token.matches(Regex("[a-zA-Z0-9_-]{64}")))
            getByName(if (env == "development") "debug" else "release") {
                buildConfigField("String", "CLOUDKIT_TOKEN", "\"$token\"")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    api(project(":core:model"))
    implementation(project(":core:crypto"))
    implementation(project(":core:metadata"))
    implementation(project(":core:sensors"))
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.androidx.work.runtime.ktx)
    implementation(libs.androidx.credentials)
    implementation(libs.androidx.credentials.play.services)
    implementation(libs.googleid)
    implementation("com.google.android.gms:play-services-auth:21.4.0")
    implementation(libs.okhttp)
    implementation("io.coil-kt.coil3:coil:${libs.versions.coil.get()}")
    testImplementation(libs.okhttp.mockwebserver)
    implementation(platform(libs.firebase.bom))
    implementation(libs.firebase.auth)
    implementation(libs.firebase.firestore)
    implementation(libs.firebase.storage)
    implementation(libs.firebase.messaging)
    implementation(libs.firebase.appcheck.playintegrity)
    implementation(libs.kotlinx.coroutines.play.services)
    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.work.testing)
    testImplementation(libs.kotlinx.coroutines.test)
}
