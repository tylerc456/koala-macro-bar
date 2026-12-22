plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.koalamacrobar"
    compileSdk = 35

    val ciBuildNumber = providers.environmentVariable("CI_BUILD_NUMBER").orNull
        ?.trim()
        ?.toIntOrNull()
        ?.takeIf { it > 0 }
        ?: 0

    val ciCommitSha = providers.environmentVariable("CI_COMMIT_SHA").orNull
        ?.trim()
        ?.take(7)
        ?.takeIf { it.matches(Regex("^[0-9a-fA-F]{7}$")) }
        ?: ""

    defaultConfig {
        applicationId = "com.koalamacrobar"
        minSdk = 34
        targetSdk = 35
        versionCode = if (ciBuildNumber > 0) ciBuildNumber else 1
        versionName = "1.0.0"

        buildConfigField("int", "BUILD_NUMBER", ciBuildNumber.toString())
        buildConfigField("String", "COMMIT_SHA", "\"$ciCommitSha\"")
        buildConfigField("String", "GITHUB_REPO", "\"tylerc456/koala-macro-bar\"")

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        getByName("debug") {
            val keystorePath = providers.environmentVariable("DEBUG_KEYSTORE_PATH").orNull
                ?: providers.gradleProperty("DEBUG_KEYSTORE_PATH").orNull
            val storePass = providers.environmentVariable("DEBUG_STORE_PASSWORD").orNull
                ?: providers.gradleProperty("DEBUG_STORE_PASSWORD").orNull
            val alias = providers.environmentVariable("DEBUG_KEY_ALIAS").orNull
                ?: providers.gradleProperty("DEBUG_KEY_ALIAS").orNull
            val keyPass = providers.environmentVariable("DEBUG_KEY_PASSWORD").orNull
                ?: providers.gradleProperty("DEBUG_KEY_PASSWORD").orNull

            val signingValues = listOf(keystorePath, storePass, alias, keyPass)
            val providedCount = signingValues.count { !it.isNullOrBlank() }

            if (providedCount == 4) {
                val ksFile = file(keystorePath!!)
                require(ksFile.exists()) {
                    "DEBUG_KEYSTORE_PATH does not exist: ${ksFile.absolutePath}"
                }
                storeFile = ksFile
                storePassword = storePass
                keyAlias = alias
                keyPassword = keyPass
            } else if (providedCount > 0) {
                throw GradleException(
                    "Incomplete persistent debug signing configuration: set all four of " +
                        "DEBUG_KEYSTORE_PATH, DEBUG_STORE_PASSWORD, DEBUG_KEY_ALIAS, and DEBUG_KEY_PASSWORD."
                )
            }
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("debug")
        }
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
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
        buildConfig = true
        viewBinding = false
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("com.google.android.gms:play-services-auth:21.2.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.8.1")
}
