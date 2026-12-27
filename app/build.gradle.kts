plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.mrunited.musepisu"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.mrunited.musepisu"
        minSdk = 24
        targetSdk = 34
        versionCode = 15
        versionName = "1.4.9"
    }

    flavorDimensions += "app"
    productFlavors {
        create("utama") {
            dimension = "app"
            applicationId = "com.mrunited.musepisu"
            resValue("string", "app_name", "Musepisu")
            buildConfigField("boolean", "IS_SECOND", "false")
            buildConfigField("boolean", "IS_TUNNEL_ONLY", "false")
            buildConfigField("boolean", "HAS_COMMAND_BOARD", "false")
            buildConfigField("boolean", "HAS_LOCK_SWITCH", "false")
        }
        create("empatlima") {
            dimension = "app"
            applicationId = "com.mrunited.musepisu45"
            resValue("string", "app_name", "Musepisu45")
            buildConfigField("boolean", "IS_SECOND", "false")
            buildConfigField("boolean", "IS_TUNNEL_ONLY", "true")
            buildConfigField("boolean", "HAS_COMMAND_BOARD", "false")
            buildConfigField("boolean", "HAS_LOCK_SWITCH", "false")
        }
        create("kedua") {
            dimension = "app"
            applicationId = "com.mrunited.musepisu2"
            resValue("string", "app_name", "Musepisu 2")
            buildConfigField("boolean", "IS_SECOND", "true")
            buildConfigField("boolean", "IS_TUNNEL_ONLY", "false")
            buildConfigField("boolean", "HAS_COMMAND_BOARD", "false")
            buildConfigField("boolean", "HAS_LOCK_SWITCH", "false")
        }
        create("limlima") {
            dimension = "app"
            applicationId = "com.mrunited.musepisu55"
            resValue("string", "app_name", "Musepisu55")
            buildConfigField("boolean", "IS_SECOND", "false")
            buildConfigField("boolean", "IS_TUNNEL_ONLY", "false")
            buildConfigField("boolean", "HAS_COMMAND_BOARD", "true")
            buildConfigField("boolean", "HAS_LOCK_SWITCH", "true")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = signingConfigs.getByName("debug")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        isCoreLibraryDesugaringEnabled = true
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    composeOptions {
        kotlinCompilerExtensionVersion = "1.5.14"
    }
}

dependencies {
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.4")
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.webkit:webkit:1.11.0")
    implementation("com.github.mwiede:jsch:2.28.9")
    implementation("androidx.activity:activity-compose:1.9.0")
    implementation(platform("androidx.compose:compose-bom:2024.06.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
}
