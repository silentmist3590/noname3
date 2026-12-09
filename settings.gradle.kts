include(":SuperembedProvider")
include(":Movieuniverse")
include(":MoviesPro")
include(":Vidnest")
include(":Cinezo")
include(":Vidfyi")
include(":MovieHDH")
include(":Vidup")
include(":Vidcore")
include(":Vidspark")
include(":Tvhay")
include(":Vidlux")
include(":Vidnet")
include(":Vidzen")
include(":TubiTV")
include(":Koddo")
include(":Emv")
include(":Rophim")
include(":Eiga")
include(":18ko")
include(":VidNext")

pluginManagement {
    repositories {
        // ⭐ Thêm Aliyun mirror để vượt lỗi 504
        maven("https://maven.aliyun.com/repository/public")
        maven("https://maven.aliyun.com/repository/google")
        maven("https://maven.aliyun.com/repository/gradle-plugin")
        
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    // build.gradle.kts ở gốc khai báo repositories trong allprojects{} (có jitpack),
    // nên phải cho phép repository ở cấp project. FAIL_ON_PROJECT_REPOS sẽ làm build lỗi.
    repositoriesMode.set(RepositoriesMode.PREFER_PROJECT)
    repositories {
        // ⭐ Thêm Aliyun mirror để vượt lỗi 504
        maven("https://maven.aliyun.com/repository/public")
        maven("https://maven.aliyun.com/repository/google")
        
        google()
        mavenCentral()
        maven("https://jitpack.io")
    }
}
rootProject.name = "CloudstreamPlugins"
