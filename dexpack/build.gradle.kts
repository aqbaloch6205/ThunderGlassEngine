plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "com.thunder.glass.dexpack"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        applicationId = "com.thunder.glass.dexpack"
        minSdk = 36
        targetSdk = 37
        versionCode = 1
        versionName = "0.1.0"
    }

    buildTypes {
        release {
            optimization {
                enable = true
            }
            proguardFiles("proguard-rules.pro")
            signingConfig = signingConfigs.getByName("debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    lint {
        checkReleaseBuilds = false
    }
}

dependencies {
    implementation(project(":engine"))
}
