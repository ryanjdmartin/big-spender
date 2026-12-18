import java.util.Properties
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
}

// Optional Firebase / Google sign-in configuration lives in the git-ignored local.properties
// (see local.properties.example). Missing keys become empty strings and the app runs local-only.
val localProps = Properties().apply {
    val file = rootProject.file("local.properties")
    if (file.exists()) file.inputStream().use { load(it) }
}

fun localString(key: String): String {
    val value = (localProps.getProperty(key) ?: "").trim()
    return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
}

android {
    namespace = "com.publabs.bigspender"
    compileSdk = 36
    buildToolsVersion = "36.1.0"

    defaultConfig {
        applicationId = "com.publabs.bigspender"
        minSdk = 29
        targetSdk = 36
        versionCode = 1
        // GitHub builds add their run number and commit, so Settings shows which build is installed.
        // versionCode stays put so builds from this PC and from GitHub install over each other.
        versionName = "0.1.0" + (System.getenv("BUILD_LABEL")?.takeIf { it.isNotBlank() }?.let { " ($it)" } ?: "")

        // Which GitHub build this is (0 for a build made on the desk PC) and where newer ones are published.
        buildConfigField("int", "BUILD_NUMBER", (System.getenv("BUILD_NUMBER")?.toIntOrNull() ?: 0).toString())
        buildConfigField("String", "UPDATE_REPO", "\"ryanjdmartin/big-spender\"")
        buildConfigField("String", "FIREBASE_PROJECT_ID", localString("firebase.projectId"))
        buildConfigField("String", "FIREBASE_APP_ID", localString("firebase.appId"))
        buildConfigField("String", "FIREBASE_API_KEY", localString("firebase.apiKey"))
        buildConfigField("String", "GOOGLE_WEB_CLIENT_ID", localString("google.webClientId"))
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    testOptions {
        unitTests {
            isIncludeAndroidResources = true
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

// Robolectric needs an instrumented Android runtime jar. Left alone it downloads one into ~/.m2 at
// test time; resolving it through Gradle keeps it in the Gradle cache and makes the tests work offline.
// The jar's version belongs to the Robolectric release and the SDK level the tests use
// (@Config(sdk = [34])): update both together.
val robolectricAndroidAll: Configuration by configurations.creating

val robolectricRuntimeDir = layout.buildDirectory.dir("robolectric-android-all")

val copyRobolectricRuntime by tasks.registering(Copy::class) {
    from(robolectricAndroidAll)
    into(robolectricRuntimeDir)
}

tasks.withType<Test>().configureEach {
    dependsOn(copyRobolectricRuntime)
    systemProperty("robolectric.offline", "true")
    systemProperty("robolectric.dependency.dir", robolectricRuntimeDir.get().asFile.absolutePath)
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.navigation.compose)

    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.tooling.preview)
    implementation(libs.compose.material3)
    implementation(libs.compose.material.icons.extended)
    debugImplementation(libs.compose.ui.tooling)

    implementation(libs.room.runtime)
    implementation(libs.room.ktx)
    ksp(libs.room.compiler)

    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.coroutines.play.services)
    implementation(libs.kotlinx.serialization.json)

    implementation(libs.okhttp)
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.androidx.work.runtime.ktx)

    implementation(platform(libs.firebase.bom))
    implementation(libs.firebase.auth)
    implementation(libs.firebase.firestore)
    implementation(libs.androidx.credentials)
    implementation(libs.androidx.credentials.play.services.auth)
    implementation(libs.googleid)

    implementation(libs.coil.compose)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.room.testing)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)
    robolectricAndroidAll(libs.robolectric.android.all) { isTransitive = false }
}
