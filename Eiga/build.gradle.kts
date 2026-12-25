import java.util.Properties

plugins {
    id("com.android.library")
    kotlin("android")
    id("com.lagradost.cloudstream3.gradle")
}

cloudstream {
    language = "en"
    description = "Pinku Eiga (pinkueiga.net) + phu de OpenSubtitles / SubDL"
    authors = listOf("silentmist3590")
    version = 10
    status = 1
    tvTypes = listOf("Movie", "TvSeries")
}

// Doc key tu bien moi truong (CI/GitHub Actions Secrets) truoc, roi den
// local.properties o thu muc goc repo (file nay KHONG duoc commit).
// Khong bao gio hard-code key that vao file .kt se bi push len git nua.
fun secret(name: String): String {
    System.getenv(name)?.let { if (it.isNotBlank()) return it }
    val localProps = Properties()
    val f = rootProject.file("local.properties")
    if (f.exists()) f.inputStream().use { localProps.load(it) }
    return localProps.getProperty(name, "")
}

android {
    namespace = "com.lagradost.eiga"
    compileSdk = 35
    defaultConfig {
        minSdk = 21
        buildConfigField("String", "GROQ_API_KEY", "\"${secret("GROQ_API_KEY")}\"")
        buildConfigField("String", "OPENSUBTITLES_API_KEY", "\"${secret("OPENSUBTITLES_API_KEY")}\"")
        buildConfigField("String", "SUBDL_API_KEY", "\"${secret("SUBDL_API_KEY")}\"")
    }
    buildFeatures {
        buildConfig = true
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
}

tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_11)
    }
}

dependencies {
    compileOnly("com.github.recloudstream:cloudstream:-SNAPSHOT")
    implementation("org.jsoup:jsoup:1.17.2")
    implementation("com.fasterxml.jackson.module:jackson-module-kotlin:2.13.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")
}
