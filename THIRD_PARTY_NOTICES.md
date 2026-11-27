# 第三方组件与许可声明（THIRD PARTY NOTICES）

本仓库（pwgraph / 密码本）以 Apache License 2.0 发布。下列第三方组件随本仓库的源码或发行包一并分发，
各自仍适用其原有许可条款；本项目的 Apache 2.0 许可不改变这些条款。

最后核对：2026-11-27（Windows 发行包版本取自构建环境实测：PyInstaller 6.22.3 / cryptography 50.0.2；
Android 版本取自 `android/app/build.gradle.kts` 与 `android/build.gradle.kts`）。

## 一、随发行包或源码直接分发

| 组件 | 版本 | 用途 | 许可 |
|---|---|---|---|
| cryptography（Python） | 50.0.2 | 桌面端 AES-GCM 加密、scrypt / PBKDF2 密钥派生 | Apache License 2.0 或 BSD 3-Clause（双许可，取其一） |
| OpenSSL（经 cryptography 静态链接） | 随 cryptography 50.0.2 内置 | 桌面端密码学后端 | Apache License 2.0 |
| cffi 运行时扩展（`_cffi_backend.pyd` 与 `libffi-8.dll`） | cffi 2.1.1 / libffi 8（随 CPython 3.12 分发） | 桌面端 Python 与 C 库之间的调用桥 | MIT |
| SQLite（`sqlite3.dll` 与 `_sqlite3.pyd`，随 CPython 3.12 分发） | 3.50.4 | 桌面端密码库的存储引擎（PyInstaller 一并打入 exe） | Public Domain |
| CPython 解释器运行时（随 PyInstaller 打入 exe） | 3.12.12 | 桌面端单文件 exe 的运行环境 | PSF License 2.0 |
| vis-network | 9.1.9（`static/vis-network.min.js` 原样内置，文件头保留原版权与双许可声明） | 桌面端关系图谱渲染 | MIT 或 Apache License 2.0（双许可，取其一） |
| AndroidX / Jetpack Compose | core-ktx 1.15.0、appcompat 1.7.0、fragment-ktx 1.8.5、activity-compose 1.9.3、lifecycle 2.8.7（runtime-ktx / runtime-compose / viewmodel-compose）、Compose BOM 2024.11.00、biometric 1.1.0、documentfile 1.0.1（完整清单以 `android/app/build.gradle.kts` 为准） | Android 端界面与生命周期 | Apache License 2.0 |
| AndroidX Camera | 1.4.0（core / camera2 / lifecycle / view） | Android 端离线相机扫码（不申请网络权限） | Apache License 2.0 |
| Kotlin 标准库 / kotlinx-serialization | Kotlin 2.0.21、kotlinx-serialization-json 1.7.3 | Android 端语言运行时与 JSON 序列化 | Apache License 2.0 |
| kotlinx-coroutines（core / android） | 由 Compose 与 Lifecycle 传递引入（未显式声明版本），随 APK 分发 | Android 端异步与状态流 | Apache License 2.0 |
| BouncyCastle（bcprov-jdk18on） | 1.79 | Android 端加密原语 | Bouncy Castle Licence（MIT 风格） |
| ZXing（com.google.zxing:core） | 3.5.3 | Android 端二维码解析 | Apache License 2.0 |

## 二、仅构建期使用，不进入发行包

| 组件 | 版本 | 用途 | 许可 |
|---|---|---|---|
| PyInstaller | 6.22.3 | 打包桌面端单文件 exe | GPL 2.0 及 Bootloader Exception（允许分发打包产物） |
| altgraph | 0.17.5 | PyInstaller 依赖图分析 | MIT |
| pefile | 2024.8.26 | PyInstaller 读取 Windows PE 头 | MIT |
| pywin32-ctypes | 0.2.3 | PyInstaller 调用 Windows API | BSD 3-Clause |
| Gradle / Gradle Wrapper | 8.11.1 | Android 构建 | Apache License 2.0 |
| Android Gradle Plugin | 8.7.3 | Android 构建 | Apache License 2.0 |

## 三、仅测试期使用，不进入发行包

| 组件 | 版本 | 用途 | 许可 |
|---|---|---|---|
| JUnit | 4.13.2 | Android JVM 单元测试 | Eclipse Public License 1.0 |
| pytest | 9.2.0 | 桌面端自动化测试（`tests/test_pwgraph.py`） | MIT |
| org.xerial:sqlite-jdbc | 3.47.1.0 | JVM 侧跨端互通测试的 SQLite 引擎 | Apache License 2.0 |
| kotlinx-coroutines-test | 1.9.0（当前测试源集未直接调用） | 测试协程调度 | Apache License 2.0 |
| SQLite | 随 sqlite-jdbc / 系统库 | 密码库存储引擎 | Public Domain |

## 四、二进制发行包的许可文本随附方式

- Windows 包 `密码本-*-win64.zip`：压缩包内直接包含 `LICENSE`、`NOTICE`、`THIRD_PARTY_NOTICES.md`。
- Android 包 `pwgraph-android-*.apk`：GitHub Releases 页面与 APK 同页提供 `LICENSE`、`NOTICE`、`THIRD_PARTY_NOTICES.md` 三份文件（由 CI 自动上传），源码仓库同样随附。
- APK 内不再重复打包依赖库自带的 `META-INF` 许可副本（见 `android/app/build.gradle.kts` 的 `packaging.resources.excludes`，用于避免重复资源冲突），依赖许可以上表与 Releases 随附文件为准。

## 五、许可全文获取位置

- Apache License 2.0：<https://www.apache.org/licenses/LICENSE-2.0>
- MIT：<https://opensource.org/license/mit>
- BSD 3-Clause：<https://opensource.org/license/bsd-3-clause>
- Eclipse Public License 1.0：<https://www.eclipse.org/legal/epl-v10.html>
- Bouncy Castle Licence：<https://www.bouncycastle.org/licence.html>
- PSF License 2.0：<https://docs.python.org/3/license.html>
- PyInstaller Bootloader Exception：见 PyInstaller 发行包内 `COPYING.txt`

如需上述组件的完整许可原文，可依上列地址获取；本项目不再重复收录全文，避免与上游版本失同步。
