plugins {
    id("fuck.android.application")
    id("fuck.compose")
    id("fuck.xposed.modern")
}

android {
    namespace = "org.lyaaz.fuckaios"
    defaultConfig {
        minSdk = 34
    }
    androidResources {
        localeFilters.add("zh-rCN")
    }
}

dependencies {
    implementation(project(":ui"))
    implementation(libs.material)
}

androidComponents {
    onVariants(selector().withBuildType("debug")) { variant ->
        val debugVersionCode = (System.currentTimeMillis() / 1000L).toInt()
        variant.outputs.forEach { output ->
            output.versionCode.set(debugVersionCode)
        }
    }
}
