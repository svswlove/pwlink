// 职责：pwgraph Android 应用模块构建脚本，配置 SDK 版本、离线加密/UI/扫码依赖与签名策略。
// 设计初心：确保编译期与测试期 100% 脱离仓库内构建产物，且源码不存放任何密钥凭据。
// 数据源与口径：compileSdk=36 / minSdk=26 / targetSdk=35，核心层可独立运行 JVM 单元测试。
// 上下游调用关系：被根 build.gradle.kts 管理，产出 APK 及 JVM 互通测试类路径。

import java.io.File

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
}

// 发布签名：仅当四个环境变量齐备且密钥文件存在时启用正式固定签名，否则回退 debug 签名。
// 仓库内严禁存放任何 .jks / .keystore；CI 由 Secrets 解码到临时目录后经 PWGRAPH_KEYSTORE_PATH 传入。
val releaseKeystoreFile: File? = System.getenv("PWGRAPH_KEYSTORE_PATH")
    ?.trim()
    ?.takeIf { it.isNotEmpty() }
    ?.let { File(it) }
    ?.takeIf { it.isFile }

// 路径给了但文件不在（本机拼错最常见）必须响亮失败，否则会静默退回 debug 签名、产出看似正常的包
val rawKeystorePath: String? = System.getenv("PWGRAPH_KEYSTORE_PATH")?.trim()?.takeIf { it.isNotEmpty() }
if (rawKeystorePath != null && releaseKeystoreFile == null) {
    throw GradleException("PWGRAPH_KEYSTORE_PATH 指向的文件不存在：$rawKeystorePath")
}
val releaseStorePassword: String? = System.getenv("PWGRAPH_KEYSTORE_PASSWORD")
val releaseKeyAlias: String? = System.getenv("PWGRAPH_KEY_ALIAS")
val releaseKeyPassword: String? = System.getenv("PWGRAPH_KEY_PASSWORD")
val hasReleaseSigning = releaseKeystoreFile != null

// 只要给了密钥路径，就必须把库口令与别名一并给全；否则静默回退 debug 会产出无法覆盖升级的包
if (hasReleaseSigning && (releaseStorePassword.isNullOrBlank() || releaseKeyAlias.isNullOrBlank())) {
    throw GradleException(
        "PWGRAPH_KEYSTORE_PATH 已设置，但 PWGRAPH_KEYSTORE_PASSWORD / PWGRAPH_KEY_ALIAS 缺失；" +
            "请四个环境变量一并提供（PWGRAPH_KEYSTORE_PATH / PWGRAPH_KEYSTORE_PASSWORD / PWGRAPH_KEY_ALIAS / PWGRAPH_KEY_PASSWORD）",
    )
}
// 未单独给密钥口令时，默认与库口令相同（keytool 默认行为）
val effectiveKeyPassword: String? = releaseKeyPassword?.takeIf { it.isNotBlank() } ?: releaseStorePassword

// 版本号可由 CI 按 git 标签注入；未注入时保持与本地开发一致的默认值。
val envVersionCode: Int? = System.getenv("PWGRAPH_VERSION_CODE")?.trim()?.toIntOrNull()
val envVersionName: String? = System.getenv("PWGRAPH_VERSION_NAME")?.trim()?.takeIf { it.isNotEmpty() }

android {
    namespace = "com.pwgraph.android"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.pwgraph.android"
        minSdk = 26
        targetSdk = 35
        versionCode = envVersionCode ?: 1
        versionName = envVersionName ?: "1.0.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = releaseKeystoreFile
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = effectiveKeyPassword
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            // 未配置正式签名时回退 debug 签名，保证仓库内零凭据也能打出可安装包
            signingConfig = if (hasReleaseSigning) {
                signingConfigs.getByName("release")
            } else {
                signingConfigs.getByName("debug")
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
        debug {
            applicationIdSuffix = ".debug"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
            excludes += "/META-INF/versions/9/OSGI-INF/MANIFEST.MF"
        }
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.fragment:fragment-ktx:1.8.5")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")

    implementation(platform("androidx.compose:compose-bom:2024.11.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")

    implementation("androidx.biometric:biometric:1.1.0")
    implementation("androidx.documentfile:documentfile:1.0.1")

    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
    implementation("org.bouncycastle:bcprov-jdk18on:1.79")
    implementation("com.google.zxing:core:3.5.3")

    // 离线相机扫码解析 otpauth:// 二维码（可选使用，不申请任何网络权限）
    implementation("androidx.camera:camera-core:1.4.0")
    implementation("androidx.camera:camera-camera2:1.4.0")
    implementation("androidx.camera:camera-lifecycle:1.4.0")
    implementation("androidx.camera:camera-view:1.4.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.xerial:sqlite-jdbc:3.47.1.0")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")

    debugImplementation("androidx.compose.ui:ui-tooling")
}

tasks.register("writeInteropClasspath") {
    dependsOn("testDebugUnitTest")
    doLast {
        val outFile = layout.buildDirectory.file("interop_classpath.txt").get().asFile
        outFile.parentFile.mkdirs()
        val testTask = tasks.getByName("testDebugUnitTest") as org.gradle.api.tasks.testing.Test
        val cpFiles = testTask.classpath.files.filter { it.exists() }
        outFile.writeText(cpFiles.joinToString(File.pathSeparator) { it.absolutePath }, Charsets.UTF_8)
    }
}
