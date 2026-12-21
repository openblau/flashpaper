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
    val cloudKitTokenRegex = Regex("[a-zA-Z0-9_-]{64}")
    fun resolveCloudKitToken(env: String): String {
        val config = layout.projectDirectory.file(System.getProperty("user.home") + "/.config/flashpaper/cloudkit-" + env)
        val token = providers.environmentVariable("CLOUDKIT_" + env.uppercase())
            .orElse(providers.fileContents(config).asText).orNull?.trim().orEmpty()
        require(token.isEmpty() || token.matches(cloudKitTokenRegex)) {
            "CLOUDKIT_${env.uppercase()} must match [a-zA-Z0-9_-]{64}."
        }
        return token
    }
    val devCloudKitToken = resolveCloudKitToken("development")
    val prodCloudKitToken = resolveCloudKitToken("production")
    buildTypes {
        getByName("debug") {
            buildConfigField("String", "CLOUDKIT_TOKEN", "\"$devCloudKitToken\"")
            buildConfigField("String", "CLOUDKIT_PRODUCTION_TOKEN", "\"$prodCloudKitToken\"")
        }
        getByName("release") {
            buildConfigField("String", "CLOUDKIT_TOKEN", "\"$prodCloudKitToken\"")
            buildConfigField("String", "CLOUDKIT_PRODUCTION_TOKEN", "\"$prodCloudKitToken\"")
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

val allowEmptyReleaseCloudKitToken = providers.gradleProperty("FLASHPAPER_ALLOW_EMPTY_CLOUDKIT_TOKEN")
    .map { it.equals("true", ignoreCase = true) }
    .orElse(false)

val verifyReleaseCloudKitToken = tasks.register("verifyReleaseCloudKitToken") {
    val tokenProvider = providers.environmentVariable("CLOUDKIT_PRODUCTION")
        .orElse(
            providers.fileContents(
                layout.projectDirectory.file(System.getProperty("user.home") + "/.config/flashpaper/cloudkit-production"),
            ).asText,
        )
        .map { it.trim() }
        .orElse("")
    val allowEmpty = allowEmptyReleaseCloudKitToken
    doLast {
        val token = tokenProvider.get()
        if (!allowEmpty.get() && !token.matches(Regex("[a-zA-Z0-9_-]{64}"))) {
            throw GradleException(
                "Release builds require a non-empty 64-character CLOUDKIT_PRODUCTION token " +
                    "(set CLOUDKIT_PRODUCTION or ~/.config/flashpaper/cloudkit-production; " +
                    "pass -PFLASHPAPER_ALLOW_EMPTY_CLOUDKIT_TOKEN=true only for unsigned CI verification).",
            )
        }
    }
}

tasks.matching { it.name == "generateReleaseBuildConfig" }.configureEach {
    dependsOn(verifyReleaseCloudKitToken)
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
