import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.nexa.soundbox"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.nexa.soundbox"
        minSdk = 24
        targetSdk = 34
        versionCode = 2
        versionName = "1.0.2"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        resourceConfigurations += listOf("en", "hi")

        vectorDrawables {
            useSupportLibrary = true
        }
    }

    signingConfigs {
        val storePath = System.getenv("NEXA_KEYSTORE_PATH")
            ?: (project.findProperty("NEXA_KEYSTORE_PATH") as? String)
        val storeFileObj = storePath?.takeIf { it.isNotBlank() }?.let { file(it) }
        if (storeFileObj != null && storeFileObj.exists()) {
            create("release") {
                storeFile = storeFileObj
                storePassword = System.getenv("NEXA_KEYSTORE_PASSWORD")
                    ?: (project.findProperty("NEXA_KEYSTORE_PASSWORD") as? String).orEmpty()
                keyAlias = System.getenv("NEXA_KEY_ALIAS")
                    ?: (project.findProperty("NEXA_KEY_ALIAS") as? String).orEmpty()
                keyPassword = System.getenv("NEXA_KEY_PASSWORD")
                    ?: (project.findProperty("NEXA_KEY_PASSWORD") as? String).orEmpty()
            }
        }
    }

    buildTypes {
        debug {
            versionNameSuffix = "-debug"
            isMinifyEnabled = false
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            val defaultProguard = getDefaultProguardFile("proguard-android-optimize.txt")
            val customProguard = file("proguard-rules.pro")
            if (customProguard.exists()) {
                proguardFiles(defaultProguard, customProguard)
            } else {
                proguardFiles(defaultProguard)
            }
            signingConfig = signingConfigs.findByName("release")
                ?: signingConfigs.getByName("debug")
        }
    }

    buildFeatures {
        buildConfig = true
        compose = true
    }

    composeOptions {
        kotlinCompilerExtensionVersion = "1.5.14"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    lint {
        abortOnError = false
        checkReleaseBuilds = true
        warningsAsErrors = false
    }

    packaging {
        resources {
            excludes += setOf(
                "/META-INF/{AL2.0,LGPL2.1}",
                "/META-INF/LICENSE*",
                "/META-INF/NOTICE*"
            )
        }
    }
}

tasks.withType<KotlinCompile>().configureEach {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("androidx.coordinatorlayout:coordinatorlayout:1.2.0")

    // Jetpack Compose + Material3 + Icons
    val composeBom = platform("androidx.compose:compose-bom:2024.09.00")
    implementation(composeBom)
    implementation("androidx.activity:activity-compose:1.9.2")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")

    // Real UPI QR Generator
    implementation("com.google.zxing:core:3.5.3")

    testImplementation("junit:junit:4.13.2")
}
