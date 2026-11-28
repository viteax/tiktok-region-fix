plugins {
    id("com.android.application")
}

val keystorePath: String? = System.getenv("SIGNING_KEYSTORE")

android {
    namespace = "io.github.viteax.ttregion"
    compileSdk = 35

    defaultConfig {
        applicationId = "io.github.viteax.ttregion"
        minSdk = 27
        targetSdk = 35
        versionCode = (System.getenv("VERSION_CODE") ?: "1").toInt()
        versionName = System.getenv("VERSION_NAME") ?: "0.1.0"
    }

    signingConfigs {
        if (keystorePath != null) {
            create("release") {
                storeFile = file(keystorePath)
                storeType = "pkcs12"
                storePassword = System.getenv("SIGNING_PASSWORD")
                keyAlias = System.getenv("SIGNING_ALIAS")
                keyPassword = System.getenv("SIGNING_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            // Keep the hook class intact: Xposed loads it by name from assets/xposed_init.
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    // Provided by the framework at runtime – must not be bundled into the APK.
    compileOnly("de.robv.android.xposed:api:82")
}
