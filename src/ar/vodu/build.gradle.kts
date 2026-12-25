import io.github.secozzi.gradle.api.ContentWarning

plugins {
    alias(proj.plugins.extension)
}

extension {
    name = "Vodu"
    versionCode = 2
    contentWarning = ContentWarning.SAFE
}

dependencies {
    compileOnly("org.jsoup:jsoup:1.18.3")
}
