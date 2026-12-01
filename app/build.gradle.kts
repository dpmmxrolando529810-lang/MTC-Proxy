import java.io.FileInputStream
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val githubRepo = System.getenv("GITHUB_REPOSITORY") ?: "dpmmxrolando529810-lang/MTC-Proxy"
val appVersionCode = (System.getenv("APP_VERSION_CODE")?.toIntOrNull()) ?: 1
val appVersionName = System.getenv("APP_VERSION_NAME") ?: "1.0.0"

android {
    namespace = "com.mtcproxy.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.mtcproxy.app"
        minSdk = 21
        targetSdk = 35
        versionCode = appVersionCode
        versionName = appVersionName

        buildConfigField("String", "GITHUB_REPO", "\"$githubRepo\"")

        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64", "x86")
        }

        externalNativeBuild {
            ndkBuild {
                arguments(
                    "APP_CFLAGS+=-DPKGNAME=com/mtcproxy/app -O3 -ffile-prefix-map=${rootDir}=.",
                    "APP_LDFLAGS+=-Wl,--build-id=none -Wl,-z,max-page-size=16384"
                )
            }
        }
    }

    flavorDimensions += "deviceType"
    productFlavors {
        create("phone") {
            dimension = "deviceType"
            applicationId = "com.mtcproxy.phone"
            resValue("string", "app_name", "MTC Proxy")
            buildConfigField("String", "DEVICE_FLAVOR", "\"phone\"")
            buildConfigField("String", "APK_PREFIX", "\"MTC-Proxy-Phone\"")
        }
        create("tablet") {
            dimension = "deviceType"
            applicationId = "com.mtcproxy.tablet"
            resValue("string", "app_name", "MTC Proxy Tablet")
            buildConfigField("String", "DEVICE_FLAVOR", "\"tablet\"")
            buildConfigField("String", "APK_PREFIX", "\"MTC-Proxy-Tablet\"")
        }
        create("tv") {
            dimension = "deviceType"
            applicationId = "com.mtcproxy.tv"
            resValue("string", "app_name", "MTC Proxy TV")
            buildConfigField("String", "DEVICE_FLAVOR", "\"tv\"")
            buildConfigField("String", "APK_PREFIX", "\"MTC-Proxy-TV\"")
        }
    }

    signingConfigs {
        create("release") {
            val propsFile = rootProject.file("store.properties")
            if (propsFile.exists()) {
                val props = Properties().apply { load(FileInputStream(propsFile)) }
                storeFile = rootProject.file(props.getProperty("storeFile"))
                storePassword = props.getProperty("storePassword")
                keyAlias = props.getProperty("keyAlias")
                keyPassword = props.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            isShrinkResources = false
            val propsFile = rootProject.file("store.properties")
            signingConfig = if (propsFile.exists()) {
                signingConfigs.getByName("release")
            } else {
                signingConfigs.getByName("debug")
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        debug {
            isMinifyEnabled = false
        }
    }

    externalNativeBuild {
        ndkBuild {
            path = file("src/main/jni/Android.mk")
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
    }
    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }
    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.constraintlayout:constraintlayout:2.2.0")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
}
