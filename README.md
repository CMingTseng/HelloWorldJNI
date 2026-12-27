# HelloWorldJNI — JNI CMake Gradle Plugin

把 JNI 原生函式庫的 CMake 建置邏輯做成 Gradle plugin（`org.kmp.jni`）：
自動下載目標平台 JDK 的 JNI header、自動匹配 host × target 的編譯器
（Zig / MinGW / GNU / musl / clang / gcc），支援 Windows / Linux / macOS
原生編譯與跨平台編譯，產物自動複製到輸出目錄，並接好 `run` / `test` /
`jar` 的相依與 `java.library.path`。

> Desktop JVM 與 Android 共用同一份 CMakeLists / C++ 原始碼：
> desktop 由 plugin 的 `buildNativeLib` 建置，Android 由 plugin
> 自動接 AGP `externalNativeBuild`、NDK 逐 ABI 建置。

## 專案結構

```
HelloWorldJNI
├── app/                                # 範例專案（套用 plugin）
│   ├── build.gradle.kts                # 只剩 plugin 套用 + jni { } 設定
│   └── src/main/
│       ├── java/org/kmp/jni/HelloWorld.java   # native print() + loadLibrary
│       └── jni/
│           ├── CMakeLists.txt
│           ├── HelloWorld.cpp / HelloWorld.h
│           └── toolchains/*.cmake      # 可選；沒有時用 plugin 內建的
├── android-app/                        # Android 範例（共用 app/src/main/jni）
├── jni-gradle-plugin/                  # Gradle plugin 本體
│   ├── build.gradle.kts                # java-gradle-plugin + maven-publish
│   └── src/main/
│       ├── kotlin/org/kmp/jni/gradle/  # JniPlugin / JniExtension / tasks
│       └── resources/toolchains/*.cmake
├── jitpack.yml                         # JitPack 分發設定
└── .github/workflows/build.yml         # CI：Linux 全鏈路 + Win/macOS 建置
```

範例 `app` 直接從 JitPack 掛已發布的 plugin（根 `settings.gradle.kts`
的 resolutionStrategy 把 `org.kmp.jni` 對應到 JitPack 座標），
clone 下來跑 `:app:run` 就是 consumer 端的完整驗證。
本機改 plugin 原始碼時，把 settings 換回
`pluginManagement.includeBuild("jni-gradle-plugin")` 並拿掉
app 裡的 plugin version，即可不發布直接驗證。

## 在自己的專案使用（JitPack）

先打一個 tag（例如 `0.0.Q`）推上 GitHub，JitPack 會自動建置並分發。
目前還在測試階段，版號用字母遞增：`0.0.A`、`0.0.B`、`0.0.C`、`0.0.D`、`0.0.E`、`0.0.F`、`0.0.G`、`0.0.H`、`0.0.I`、`0.0.J`、`0.0.K`、`0.0.L`、`0.0.M`、`0.0.N`、`0.0.O`、`0.0.P`、`0.0.Q`……（不用數字版號）；
tag 名稱即 JitPack 版號。全部驗通後再改正式版號。
使用端在 `settings.gradle.kts` 加入 JitPack repo，並把 plugin id 對應到
JitPack 座標：

```kotlin
// settings.gradle.kts
pluginManagement {
    repositories {
        maven { url = uri("https://jitpack.io") }
        gradlePluginPortal()
        mavenCentral()
    }
    resolutionStrategy {
        eachPlugin {
            if (requested.id.id == "org.kmp.jni") {
                useModule("com.github.CMingTseng.HelloWorldJNI:jni-gradle-plugin:${requested.version}")
            }
        }
    }
}
```

```kotlin
// build.gradle.kts
plugins {
    application
    id("org.kmp.jni") version "0.0.Q"
}

jni {
    // 以下都是預設值，可省略；需要時再覆寫
    cmakeFolder.set(layout.projectDirectory.dir("src/main/jni"))
    buildType.set("Release")
    outputFolder.set(layout.projectDirectory.dir("native"))
    // targetOs 預設自動偵測 host；跨編譯時指定：
    // targetOs.set("linux")        // "windows" | "linux" | "macos"
    // targetArch.set("aarch64")    // macos 可選 x86_64 / aarch64 (arm64)，其餘 x86_64
    // targets.set(listOf("windows", "linux", "macos:aarch64"))  // 多平台同時產出，見下方
    // appleSdkPath.set(file("/path/to/MacOSX.sdk"))  // 可選，見下方 macOS cross 說明
    jdkVersion.set("17")  // 目標 JDK header 版本："17" 主版抓最新 GA、
                          // "17.0.11" 完整版、"17.0.11+9" 精確釘版皆可
                          // 走 Adoptium API 抓該版最新 GA Temurin，只抽 jni.h / jni_md.h
                          // 也可用 -Pjni.jdkVersion=21（jni{} 明寫優先）
    // jdkUrls 可覆寫各 OS 的 JDK 下載 URL（預設依 jdkVersion 走 Adoptium latest GA，
    // 並以 assets API 提供的 SHA-256 checksum 驗證下載檔案；自訂 jdkUrls 時
    // 直接下載、不做 checksum 驗證）
    // jdkUrls.put("linux", "https://...")
    forceZig.set(true)              // 有 Zig 時優先用 Zig，而非 MinGW/GNU/musl
}
```

替代寫法（buildscript classpath）：

```kotlin
// build.gradle.kts
buildscript {
    repositories { maven { url = uri("https://jitpack.io") } }
    dependencies {
        classpath("com.github.CMingTseng.HelloWorldJNI:jni-gradle-plugin:0.0.Q")
    }
}
apply(plugin = "org.kmp.jni")
```

## Plugin 做什麼

| Task | 說明 |
| --- | --- |
| `downloadTargetOsJdkArchive` | 下載目標 OS 的 JDK（Temurin），只抽 `include/` 到 `build/JDK<version>/define/<targetOs>/include`，驗證 `jni.h` 存在 |
| `buildNativeLib` | 找 CMake、檢查編譯器、依 host × target 選 generator/compiler，傳 `GRADLE_MANAGED_JNI_INCLUDE_DIR` / `GRADLE_MANAGED_JNI_MD_INCLUDE_DIR` 給 CMake，configure + build，`lib*.dll` 改名去 `lib`，產物扁平複製到 `outputFolder` |

`run`、`test`、`jar` task（存在時）會自動 `dependsOn buildNativeLib`，
`run` / `test` 的 `java.library.path` 會指向 `outputFolder`。

CMakeLists 需要接受這兩個變數（範例的 `app/src/main/jni/CMakeLists.txt`
就是這樣寫的）：

```cmake
target_include_directories(YourLib PRIVATE "${GRADLE_MANAGED_JNI_INCLUDE_DIR}")
target_include_directories(YourLib PRIVATE "${GRADLE_MANAGED_JNI_MD_INCLUDE_DIR}")
```

toolchain `.cmake` 檔已打包在 plugin jar 內，執行期自動抽到
`build/jni-toolchains/` 使用，消費者不必複製 `toolchains/` 資料夾；
若自己的 JNI 目錄已有 `toolchains/`，會優先用自己的。

## 支援的 host × target 矩陣

| host \ target | windows | linux | macos |
| --- | --- | --- | --- |
| **windows** | Zig+Ninja（toolchain 檔）或 MinGW | Zig+Ninja（toolchain 檔） | Zig+Ninja（toolchain 檔，x86_64/aarch64） |
| **macos** | Zig+Ninja 或 MinGW-w64 cross | Zig+Ninja 或 GNU/musl cross | clang（原生） |
| **linux** | Zig+Ninja 或 MinGW-w64 cross | 系統 gcc/clang（有 Zig 且 `forceZig` 時用 Zig） | Zig+Ninja（toolchain 檔，x86_64/aarch64） |

需求：

- JDK 17（執行 Gradle 與範例；目標 header 版本由 `jni.jdkVersion` 決定）
- CMake（plugin 會依序找 Android SDK 的 CMake、`CMAKE_HOME`、`PATH`、常見安裝路徑）
- 跨編譯或 Windows 原生走 Zig 路線時：[Zig](https://ziglang.org/download/)
  （放 `PATH` 或設 `ZIG_HOME`）+ Ninja
- MinGW 路線：MinGW-w64（設 `MinGW_HOME` 或放 `PATH`）

## macOS cross 編譯（Windows/Linux → .dylib）

在 Windows 或 Linux 上編給 Mac 用的 `.dylib`，不需要 Mac、也不需要
Xcode：

```kotlin
jni {
    targetOs.set("macos")
    targetArch.set("aarch64")   // Apple Silicon；Intel Mac 用 "x86_64"
}
```

或不改 build script，用 Gradle property 覆寫（`jni { }` 明寫的值優先）：

```bash
./gradlew :app:buildNativeLib -Pjni.targetOs=macos -Pjni.targetArch=aarch64
```

走 Zig + Ninja + bundled `toolchain-macos.cmake`
（`CMAKE_SYSTEM_NAME=Darwin`，產物為 `.dylib`）。注意 cross 時不能跑
`:app:run`（host JVM 載入不了 `.dylib`），只能 `buildNativeLib`，
產物複製到 Mac 上再由 JVM 載入。CI 的 `linux-cross-macos`
（aarch64 + x86_64）與 `windows-cross-macos`（aarch64）job 會驗證
產物是正確架構的 Mach-O dylib。

### Apple SDK 路徑（`appleSdkPath`，可選）

預設不設定時，Zig 用自帶的 libSystem stub 編譯，純 JNI C++ 沒問題，
但**不能用 Apple framework**（Cocoa、Metal 等的 header 不在 stub 裡）。
需要真 SDK 時自己提供路徑——SDK 無法自動下載，Xcode.xip 要 Apple ID
登入 Apple 開發者網站才能取得：

```kotlin
jni {
    targetOs.set("macos")
    targetArch.set("aarch64")
    // 以下形狀都可以：MacOSX*.sdk 目錄本身、含 MacOSX*.sdk 的目錄、
    // Xcode.app 或 Xcode.app/Contents/Developer、
    // xtool 的 darwin.artifactbundle
    appleSdkPath.set(file("/path/to/MacOSX.sdk"))
}
```

也可以用 `-Pjni.appleSdkPath=/path/to/sdk`。解析出的 sysroot 會以
`CMAKE_OSX_SYSROOT` 傳給 CMake。**不要直接指 `.xip` 檔**：plugin
不會解它，會報錯要求先抽好——在 Linux/WSL 用
[xtool](https://github.com/xtool-org/xtool) 的 `xtool sdk install`
餵 Xcode.xip 產生 Darwin SDK，或在 Mac 上從 Xcode.app 複製
`MacOSX.sdk` 出來，再指抽好的目錄。

## 多平台同時產出（`targets`）

一次 `buildNativeLib` 同時產出多個平台：

```kotlin
jni {
    // 每個元素 "os" 或 "os:arch"；沒寫 arch 的用 targetArch
    // macOS 新機是 aarch64、舊 Intel 機是 x86_64，兩個都可以列
    targets.set(listOf("windows", "linux", "macos:aarch64", "macos:x86_64"))
}
```

或用 Gradle property（CI 就是這樣跑的）：

```bash
./gradlew :app:buildNativeLib -Pjni.targets=windows,linux,macos:aarch64
```

產物分目錄放，避免同名覆寫：`native/windows-x86_64/HelloWorld.dll`、
`native/linux-x86_64/libHelloWorld.so`、
`native/macos-aarch64/libHelloWorld.dylib`。沒設 `targets` 時行為不變：
單一 `targetOs`/`targetArch`，產物平放 `outputFolder`。多平台模式下
`run`/`test` 的 `java.library.path` 會指向 host 平台對應的子目錄。

**macOS 跳過規則**：多平台模式下若沒設 `appleSdkPath`，macOS 項目會
被跳過——印出警告說明沒設 SDK、其餘平台繼續產出、build 不失敗。
要把 macOS 納入多平台產出就設 `appleSdkPath`（見上）；只編 macOS
則用單一 `targetOs=macos`，那條路不需 SDK、走 Zig stub，行為不變。

相容性：以 Gradle 8.13 為基準撰寫，避開 `org.gradle.internal.*`、
`project.exec/copy` 與第三方下載依賴，task 使用注入的
`ExecOperations` / `FileSystemOperations` / `ArchiveOperations` 與
`@Input` / `@OutputDirectory` 註解，目標是同時相容 Gradle 9.x。

## Android 使用

Android 模組同時套用 AGP 與本 plugin，**`org.kmp.jni` 必須放在
Android plugin 之前**（AGP 的 afterEvaluate 讀完
externalNativeBuild 後會鎖 DSL，plugin 的修正要在鎖之前跑），
plugin 偵測到
`com.android.application` / `com.android.library` 後會自動設定
`android.externalNativeBuild.cmake.path` 指向 `jni.cmakeFolder` 下的
`CMakeLists.txt`，並設定 cmake version（`jni.androidCmakeVersion`，
預設 `3.22.1`，須已裝在 Android SDK）。使用者在 `android { }` 裡
自己寫的值不會被覆蓋。Android 專案不會跑 desktop 的
`downloadTargetOsJdkArchive` / `buildNativeLib`。

```kotlin
// android-app/build.gradle.kts
plugins {
    // org.kmp.jni 必須在 Android plugin 之前
    id("org.kmp.jni") version "0.0.Q"
    alias(libs.plugins.android.application)
}

android {
    namespace = "org.kmp.jni.android"
    compileSdk = 35
    ndkVersion = "27.0.12077973"
    defaultConfig {
        minSdk = 24
        targetSdk = 35
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64") }
    }
}

jni {
    // 與 desktop 範例共用同一份 native 原始碼
    cmakeFolder.set(layout.projectDirectory.dir("../app/src/main/jni"))
}
```

CMakeLists 在 Android 下走 `ANDROID` 分支：`jni.h` 來自 NDK sysroot，
並 link `log` / `android`。Java 端 `System.loadLibrary("HelloWorld")`
與 native 方法簽名和 desktop 相同，同一份 `HelloWorld.cpp` 直接可用。

## 執行範例／實際輸出

最少設定（`jni { }` 全部用預設值也可以）下直接跑範例，
plugin 會先下載目標 JDK header、建置 native lib，再執行：

```bash
./gradlew :app:run
```

常用覆寫（不改 build script；`jni { }` 明寫的值優先）：

```bash
# 換目標 JDK header 版本（17 / 21 / 25 / 27 皆可）
./gradlew :app:run -Pjni.jdkVersion=21

`jni.jdkVersion` 三種寫法（未來出新主版也不用改 plugin）：

plugin 內建一份版本清單 snapshot（2026-12-27 掃描 Adoptium
available_releases）：可用主版 8、11、16、17、18、19、20、21、22、23、
24、25、26、27，其中 LTS 為 8、11、17、21、25（最新 LTS 25）。
snapshot 是下限不是門檻：填清單外的主版號照常嘗試抓（新版可能已出），
抓不到才報錯；錯誤訊息先用內建清單列可用版本與 LTS（離線也看得到），
線上查得到 Adoptium 最新清單時用線上資料覆蓋，並給 rollback 建議——
退回離所填版本最近的 LTS（例如填 99 建議退 25、填 22 建議退 21）。

LTS 與非 LTS 的語意：主版號寫法抓的是該主版最新（或最終）stable GA。
LTS 版（8、11、17、21、25）會持續有安全更新，最新 GA 會往前走；
非 LTS 快速迭代版與已停止維護的版本，抓它最後一個 stable 版就好
（例如 16→16.0.2+7、20→20.0.2+9、24→24.0.2+12），停在最終版
不再更新。正式使用建議直接用 LTS（目前最新 25），出問題 rollback
退相鄰 LTS。plugin 預設 `jdkVersion` 為 `"17"`（LTS），要跟最新
LTS 改成 `"25"` 即可。

| 寫法 | 範例 | 行為 | 適用 |
| --- | --- | --- | --- |
| 主版號 | `"17"` | 抓該主版最新 GA，patch 版會隨 Adoptium 更新浮動 | 一般開發、想跟最新修正 |
| 完整版 | `"17.0.11"` | 查 feature_releases 解析出 build 號後釘該版 | 想釘 patch 版但不想記 build 號 |
| 含 build | `"17.0.11+9"` | 精確釘版，完全可重現 | CI 釘版、重現問題；代價是安全修正要自己升版 |

取捨：CI 用主版號可自動吃到 header 修正、但某天上游出新 patch 會讓
建置輸入悄悄改變；釘完整版可重現、但要定期自己升。header 本身
（`jni.h`）跨 patch 版幾乎不變，兩種都合理，團隊一致即可。

JDK header 下載走預設 Adoptium 路徑時，plugin 會先查 Adoptium assets API
取得該版最新 GA 的直接下載連結與 SHA-256 checksum，下載後（或重用既有
archive 時）驗證 checksum，不符會刪檔並報錯，重跑即重新下載；assets API
查不到或解析失敗時會印警告並退回 binary/latest 端點下載（不驗 checksum），
不會讓下載整個失敗。`jdkVersion` 填了不存在的版本（例如 `99`）會直接
報錯並提示可用版本（17 / 21 / 25 為 LTS）與改法。自訂 `jdkUrls` 時
維持直接下載、不驗 checksum。

# 多平台同時產出（無 appleSdkPath 時 macOS 跳過並印警告，其餘照產）
./gradlew :app:buildNativeLib -Pjni.targets=windows,linux,macos:aarch64
```

第一次在 Linux 上跑 `./gradlew :app:run` 的輸出大致如下
（路徑、檔案大小、CMake/工具路徑與百分比數字為示意，實際依環境而定；
下載進度每跨 10% 印一行，第二次起會重用已下載的 archive）：

```text
> Task :app:downloadTargetOsJdkArchive
[downloadTargetOsJdkArchive] Downloading JDK 17 for linux from https://api.adoptium.net/v3/binary/latest/17/ga/linux/x64/jdk/hotspot/normal/eclipse
[downloadTargetOsJdkArchive] Downloading JDK 17 for linux: 10% (9.6 MB / 95.5 MB)
[downloadTargetOsJdkArchive] Downloading JDK 17 for linux: 20% (19.1 MB / 95.5 MB)
[downloadTargetOsJdkArchive] Downloading JDK 17 for linux: 30% (28.7 MB / 95.5 MB)
[downloadTargetOsJdkArchive] Downloading JDK 17 for linux: 40% (38.2 MB / 95.5 MB)
[downloadTargetOsJdkArchive] Downloading JDK 17 for linux: 50% (47.8 MB / 95.5 MB)
[downloadTargetOsJdkArchive] Downloading JDK 17 for linux: 60% (57.3 MB / 95.5 MB)
[downloadTargetOsJdkArchive] Downloading JDK 17 for linux: 70% (66.9 MB / 95.5 MB)
[downloadTargetOsJdkArchive] Downloading JDK 17 for linux: 80% (76.4 MB / 95.5 MB)
[downloadTargetOsJdkArchive] Downloading JDK 17 for linux: 90% (86.0 MB / 95.5 MB)
[downloadTargetOsJdkArchive] Downloading JDK 17 for linux: 100% (95.5 MB / 95.5 MB)
[downloadTargetOsJdkArchive] Downloaded to /path/to/HelloWorldJNI/app/build/JDK17/download/linux.tar.gz (100123456 bytes)
[downloadTargetOsJdkArchive] Extracting 'include' folder to /path/to/HelloWorldJNI/app/build/JDK17/define/linux/include
[downloadTargetOsJdkArchive] Verified jni.h at /path/to/HelloWorldJNI/app/build/JDK17/define/linux/include/jni.h

> Task :app:buildNativeLib
[buildNativeLib] Host=linux target=linux arch=x86_64 cmake=/usr/bin/cmake
[buildNativeLib] Tools: zig=not found (works=false), ninja=not found (works=false), forceZig=true
[buildNativeLib] Default system compiler (gcc/clang) (generator: Unix Makefiles)
[buildNativeLib] Configure: /usr/bin/cmake -S /path/to/HelloWorldJNI/app/src/main/jni -B /path/to/HelloWorldJNI/app/build/.cxx/linux-x86_64 -DCMAKE_BUILD_TYPE=Release -DGRADLE_MANAGED_JNI_INCLUDE_DIR=/path/to/HelloWorldJNI/app/build/JDK17/define/linux/include -DGRADLE_MANAGED_JNI_MD_INCLUDE_DIR=/path/to/HelloWorldJNI/app/build/JDK17/define/linux/include/linux -G Unix Makefiles
[buildNativeLib] Building in /path/to/HelloWorldJNI/app/build/.cxx/linux-x86_64
[buildNativeLib] Copied libHelloWorld.so -> /path/to/HelloWorldJNI/app/native/libHelloWorld.so

> Task :app:run
Hello from C++ World!
```

Android 範例：

```bash
./gradlew :android-app:assembleDebug
# APK 內含 lib/arm64-v8a、lib/armeabi-v7a、lib/x86_64 的 libHelloWorld.so
```

## 發布（維護者）

1. 推上 GitHub 後打 tag，例如 `git tag 0.0.Q && git push origin 0.0.Q`。
2. JitPack 依 `jitpack.yml` 用 JDK 17 跑
   `./gradlew -p jni-gradle-plugin publishToMavenLocal`，
   之後消費者即可用上面的座標引用該 tag。
3. GitHub Actions 會在 push 時於 Linux / Windows / macOS 跑
   `:app:run` 全鏈路驗證（plugin 從 JitPack 解析）與 plugin 的
   `publishToMavenLocal`；Android job 跑
   `:android-app:assembleDebug` 並驗證 APK 內含各 ABI 的
   `libHelloWorld.so`。
