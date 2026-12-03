pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        // 本机（国内网络）构建时设 FEEDPLAYER_MIRROR=1，优先走华为镜像；
        // GitHub Actions 上没有这个变量，还是原来的 google()/mavenCentral()
        if (System.getenv("FEEDPLAYER_MIRROR") == "1") {
            maven { url = uri("https://repo.huaweicloud.com/repository/maven/") }
        }
        google()
        mavenCentral()
    }
}

rootProject.name = "FeedPlayer"
include(":app")
