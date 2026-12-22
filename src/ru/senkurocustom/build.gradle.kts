import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

keiyoushi {
    name = "Senkuro Custom"
    versionCode = 0
    contentWarning = ContentWarning.MIXED

    source {
        lang = "ru"
        baseUrl = "https://senkuro.com"
    }

    deeplink {
        path("/manga/..*")
    }
}
