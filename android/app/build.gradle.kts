plugins {
    id("com.android.application")
}

// The version comes from the VERSION file in the repository root, the build number from the CI run number.
val acastVersion = rootDir.resolve("../VERSION").readText().trim()
val acastBuild = (findProperty("acastBuild") as String?)?.toInt() ?: 1

// The page script is built by `npm run build` (repo root) into build/android-assets.
val pageAssets = rootDir.resolve("../build/android-assets")

android {
    namespace = "ua.pp.chds.acast"
    compileSdk = 36

    defaultConfig {
        applicationId = "ua.pp.chds.acast"
        minSdk = 26
        targetSdk = 36
        versionCode = acastBuild
        versionName = acastVersion
        // The page to open on another screen; the same site serves it (docs/tv.html).
        buildConfigField("String", "TV_PAGE", "\"${(findProperty("acastTvPage") as String?) ?: "https://jncchds.github.io/ACast/tv.html"}\"")
        buildConfigField("String", "START_URL", "\"${(findProperty("acastStartUrl") as String?) ?: "https://jncchds.github.io/ACast/"}\"")
    }

    signingConfigs {
        // Release signing from the environment (CI decodes the keystore secret); otherwise the debug key is used.
        val keystore = System.getenv("ACAST_KEYSTORE_FILE")
        if (keystore != null && file(keystore).exists()) {
            create("release") {
                storeFile = file(keystore)
                storePassword = System.getenv("ACAST_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("ACAST_KEY_ALIAS")
                keyPassword = System.getenv("ACAST_KEYSTORE_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    sourceSets["main"].assets.srcDir(pageAssets)

    buildFeatures {
        buildConfig = true
    }
}

val checkPageScript = tasks.register("checkPageScript") {
    val script = pageAssets.resolve("acast-page.js")
    doLast {
        check(script.exists()) { "Missing ${script.path}. Run `npm ci && npm run build` in the repository root first." }
    }
}
tasks.named("preBuild") { dependsOn(checkPageScript) }

dependencies {
    implementation("androidx.core:core-ktx:1.17.0")
    implementation("androidx.appcompat:appcompat:1.7.1")
    implementation("androidx.activity:activity-ktx:1.11.0")
    implementation("com.google.android.material:material:1.13.0")
    implementation("androidx.webkit:webkit:1.14.0")
    implementation("androidx.mediarouter:mediarouter:1.8.1")
    implementation("com.google.android.gms:play-services-cast-framework:22.1.0")
    implementation("com.google.android.gms:play-services-code-scanner:16.1.0")
}
