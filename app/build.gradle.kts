import java.util.Base64

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.example.voiceclock"
    compileSdk = 35

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }

    defaultConfig {
        applicationId = "com.example.voiceclock"
        minSdk = 26
        targetSdk = 35
        versionCode = 7
        versionName = "2.0.0"
    }

    buildFeatures {
        buildConfig = true
    }
}

// 宝钗主题的二进制资源（人物横幅图、古筝提示音）以 base64 文本存放在
// src/main/assets-b64，构建时解码为 res 资源，避免仓库里放二进制文件。
val baochaiResDir = layout.buildDirectory.dir("generated/baochaiRes")
val decodeBaochaiAssets by tasks.registering {
    val srcDir = layout.projectDirectory.dir("src/main/assets-b64")
    inputs.dir(srcDir)
    outputs.dir(baochaiResDir)
    doLast {
        val decoder = Base64.getMimeDecoder()
        fun decode(name: String, target: String) {
            val out = baochaiResDir.get().file(target).asFile
            out.parentFile.mkdirs()
            out.writeBytes(decoder.decode(srcDir.file(name).asFile.readText()))
        }
        decode("baochai_banner.jpg.b64", "drawable-nodpi/baochai_banner.jpg")
        decode("chime_baochai.wav.b64", "raw/chime_baochai.wav")
    }
}
android.sourceSets.getByName("main").res.srcDir(baochaiResDir)
tasks.named("preBuild").configure { dependsOn(decodeBaochaiAssets) }

dependencies {
    testImplementation("junit:junit:4.13.2")
    // org.json 在单元测试（JVM）中无实现，测试环境需要真实实现
    testImplementation("org.json:json:20240303")
}
