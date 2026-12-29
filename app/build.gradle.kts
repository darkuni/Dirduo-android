import java.security.KeyStore

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}
android {
    namespace = "com.monroeworld.dirduo"
    compileSdk = 35
    defaultConfig {
        applicationId = "com.monroeworld.dirduo"
        minSdk = 26
        targetSdk = 35
        versionCode = 3
        versionName = "0.1.0-beta.3"
        // Where updates come from. Only the update test points these, and the version, somewhere else.
        val test = providers.gradleProperty("updateTest").orNull
        if (test != null) { versionCode = 1; versionName = "0.0.1-test" }
        buildConfigField("String", "UPDATE_FEED", if (test != null) "\"$test/feed.json\"" else "\"https://api.github.com/repos/darkuni/dirduo-android/releases?per_page=30\"")
        buildConfigField("String", "UPDATE_FILES", if (test != null) "\"$test/\"" else "\"https://github.com/darkuni/dirduo-android/releases/download/\"")
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    signingConfigs {
        // The real key only exists on the maintainer's side; without it, builds get this machine's own debug key.
        System.getenv("DIRDUO_KEYSTORE")?.takeIf { it.isNotEmpty() }?.let { path ->
            create("release") {
                val secret = System.getenv("DIRDUO_KEYSTORE_PASSWORD").orEmpty()
                storeFile = file(path)
                storeType = "PKCS12"
                storePassword = secret
                keyPassword = secret
                // Windows and Java name the key differently inside the file, and there's only one in there.
                keyAlias = KeyStore.getInstance("PKCS12").run {
                    file(path).inputStream().use { load(it, secret.toCharArray()) }
                    aliases().toList().first(::isKeyEntry)
                }
            }
        }
    }
    buildTypes {
        release { signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug") }
    }
    // What people install is what gets driven on the emulators.
    testBuildType = "release"
    sourceSets["main"].assets.srcDir("$rootDir/legal")
    packaging {
        resources.excludes += setOf("META-INF/versions/9/OSGI-INF/MANIFEST.MF", "META-INF/DEPENDENCIES", "META-INF/LICENSE*", "META-INF/NOTICE*", "META-INF/*.SF", "META-INF/*.DSA", "META-INF/*.RSA")
    }
    buildFeatures { compose = true; buildConfig = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}
dependencies {
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.material3)
    implementation(libs.compose.icons)
    implementation(libs.activity.compose)
    implementation(libs.coroutines)
    implementation(libs.lifecycle.viewmodel.compose)
    implementation(libs.jcifs)
    implementation(libs.jsch)
    implementation(libs.commons.net)
    implementation(libs.okhttp)
    implementation(libs.commons.compress)
    implementation(libs.xz)
    implementation(libs.junrar)
    implementation(libs.slf4j.nop)
    implementation(libs.media3.exoplayer)
    implementation(libs.media3.ui)
    implementation(libs.exifinterface)
    testImplementation(libs.junit)
    androidTestImplementation(platform(libs.compose.bom))
    androidTestImplementation(libs.compose.ui.test)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.junit)
    debugImplementation(libs.compose.ui.test.manifest)
}
