import java.util.Properties

fun secret(name: String): String {
    System.getenv(name)?.let { if (it.isNotBlank()) return it }
    val localProps = Properties()
    val f = rootProject.file("local.properties")
    if (f.exists()) f.inputStream().use { localProps.load(it) }
    return localProps.getProperty(name, "")
}

android {
    // ... giữ nguyên namespace / compileSdk hiện tại của 18ko ...
    defaultConfig {
        minSdk = 21
        buildConfigField("String", "GROQ_API_KEY", "\"${secret("GROQ_API_KEY")}\"")
        buildConfigField("String", "OPENSUBTITLES_API_KEY", "\"${secret("OPENSUBTITLES_API_KEY")}\"")
        buildConfigField("String", "SUBDL_API_KEY", "\"${secret("SUBDL_API_KEY")}\"")
        buildConfigField("String", "WYZIE_API_KEY", "\"${secret("WYZIE_API_KEY")}\"")
        buildConfigField("String", "TMDB_API_KEY", "\"${secret("TMDB_API_KEY")}\"")
    }
    buildFeatures {
        buildConfig = true
    }
}
