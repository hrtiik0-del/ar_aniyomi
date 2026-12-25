import io.github.secozzi.gradle.api.ContentWarning

plugins {
    alias(proj.plugins.extension)
}

extension {
    name = "Vodu"
    versionCode = 4
    contentWarning = ContentWarning.SAFE
}
