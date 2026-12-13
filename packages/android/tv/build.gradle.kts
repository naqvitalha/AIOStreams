plugins {
    id("aiostreams.android.application")
}

apply(plugin = "org.jetbrains.kotlin.plugin.serialization")

android {
    namespace = "io.github.viren070.aiostreams.tv"

    defaultConfig {
        applicationId = "io.github.viren070.aiostreams.custom2"
        versionName = providers.gradleProperty("aiostreams.version")
            .orElse(providers.fileContents(rootProject.layout.projectDirectory.file("version.txt")).asText.map(String::trim))
            .get()
        versionCode = providers.gradleProperty("aiostreams.versionCode").map(String::toInt).getOrElse(1)
        resValue("string", "app_name", providers.gradleProperty("aiostreams.appName").getOrElse("AIOStreams Custom 2"))
    }

    val targetAbis = providers.gradleProperty("aiostreams.abi")
        .map { prop -> prop.split(",").map(String::trim).filter(String::isNotEmpty) }
        .getOrElse(shippedAbis)

    splits {
        abi {
            isEnable = true
            reset()
            include(*targetAbis.toTypedArray())
            isUniversalApk = false
        }
    }

    signingConfigs {
        create("release") {
            providers.environmentVariable("ANDROID_KEYSTORE").orNull?.let { keystore ->
                storeFile = file(keystore)
                storePassword = providers.environmentVariable("ANDROID_KEYSTORE_PASSWORD").get()
                keyAlias = providers.environmentVariable("ANDROID_KEY_ALIAS").get()
                keyPassword = providers.environmentVariable("ANDROID_KEY_PASSWORD").get()
            }
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            resValue("string", "app_name", "AIOStreams Custom 2 Debug")
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.getByName("release").takeIf { it.storeFile != null }
        }
    }

    buildFeatures {
        buildConfig = true
        resValues = true
        viewBinding = true
    }
}

dependencies {
    implementation(project(":logs"))
    implementation(project(":playback"))
    implementation(project(":exoplayer"))
    implementation(project(":mpv"))
    implementation(project(":natives"))
    implementation(libs.androidx.activity)
    implementation(libs.androidx.core)
    implementation(libs.androidx.media3.session)
    implementation(libs.androidx.recyclerview)
    implementation(libs.androidx.tvprovider)
    implementation(libs.coil)
    implementation(libs.coil.network.okhttp)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.okhttp)

    testImplementation(libs.junit)
}
