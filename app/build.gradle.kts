plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "dev.codebox"
    compileSdk = 35

    defaultConfig {
        applicationId = "dev.codebox"
        minSdk = 26
        targetSdk = 35
        versionCode = 6
        versionName = "1.5"
    }

    // One fixed signing key for EVERY build (local and GitHub Actions). Before, each CI run generated a new random
    // debug key, so every new APK had a different signature and Android refused to update the installed app.
    // The key is committed on purpose (app/codebox.jks); if this repository is public and you care who can sign
    // updates, replace it with your own key and load the passwords from secrets instead.
    signingConfigs {
        create("codebox") {
            storeFile = file("codebox.jks")
            storePassword = "codebox-fixed-key"
            keyAlias = "codebox"
            keyPassword = "codebox-fixed-key"
        }
    }

    buildTypes {
        debug { signingConfig = signingConfigs.getByName("codebox") }
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("codebox")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { compose = true }

    packaging {
        // Extract native libs to disk so libbusybox.so can be executed from nativeLibraryDir.
        jniLibs { useLegacyPackaging = true }
        resources {
            excludes += setOf(
                "/META-INF/{AL2.0,LGPL2.1}",
                "META-INF/*.SF", "META-INF/*.DSA", "META-INF/*.RSA",
                "META-INF/DEPENDENCIES", "META-INF/LICENSE*", "META-INF/NOTICE*",
                "META-INF/INDEX.LIST", "META-INF/ECLIPSE_*", "about.html", "plugin.properties"
            )
        }
    }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2024.10.01"))
    implementation("androidx.compose.animation:animation")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    // Pure-Java Git (no native git binary needed on Android). 5.13.x is Java 8 bytecode = safest on Android.
    implementation("org.eclipse.jgit:org.eclipse.jgit:5.13.3.202401111512-r")
}
