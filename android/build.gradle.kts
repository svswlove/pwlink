// 职责：pwgraph Android 根工程构建配置，声明插件版本并将构建输出目录重定向至仓库外。
// 设计初心：避免在工作区目录内生成 build/tmp 等缓存文件触发工作区结构守门告警。
// 数据源与口径：依赖 Google Maven 与 Maven Central。
// 上下游调用关系：由 Gradle Wrapper 读取，向下管理 :app 子模块。

plugins {
    id("com.android.application") version "8.7.3" apply false
    id("org.jetbrains.kotlin.android") version "2.0.21" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.0.21" apply false
    id("org.jetbrains.kotlin.plugin.serialization") version "2.0.21" apply false
}

val externalBuildBase = (System.getenv("LOCALAPPDATA") ?: System.getProperty("java.io.tmpdir")) +
    "/pwgraph-android-build"
layout.buildDirectory.set(file("$externalBuildBase/root"))

subprojects {
    layout.buildDirectory.set(file("$externalBuildBase/${project.name}"))
}
