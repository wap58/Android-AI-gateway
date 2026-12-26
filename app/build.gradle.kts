import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

/**
 * release 签名：从 keystore.properties 读，仅在文件存在时装配。
 *
 * 本地开发只出 debug 包（见 buildTypes.debug），不需要 keystore.properties；
 * 云端发版时才由 CI 现生成该文件。文件缺失时不在配置阶段报错，
 * 但 release 构建会因无签名配置而失败——正是期望行为。
 */
val keystoreProps = Properties().apply {
    val file = rootProject.file("keystore.properties")
    if (file.exists()) file.inputStream().use { load(it) }
}

val hasReleaseKeystore = rootProject.file("keystore.properties").exists()

fun keystoreValue(key: String): String =
    keystoreProps.getProperty(key)
        ?: error("缺少签名配置 $key：请检查根目录 keystore.properties")

android {
    namespace = "dev.aigw.app"
    compileSdk = 36
    buildToolsVersion = "35.0.0"

    defaultConfig {
        applicationId = "dev.tyd.app"
        minSdk = 26
        targetSdk = 36
        // 版本策略（用户指定）：版本名冻结在 0.0.6 作为正式 release 基线，
        // 之后只递增 versionCode 走 CI 测试包，攒够一波改动再统一发新 release。
        // 0.0.7：修复守护拉起失效、Sui 增强命令覆盖、状态不刷新等一批问题后发布
        // 版本号策略（用户指定）：versionName 末位带 versionCode，
        // 形如 0.0.9.26 —— 这样“只升 code 不升主版本”时，
        // 更新检测（只比 versionName）依然能识别出「有新版本」。
        // 0.1.0：界面文案去英文、应用内更新、请求体上限可配置、自动签到
        // 0.2.0：首个正式稳定版（至此之前的 0.1.1.x 全部撤下）
        // versionName 末位仍带 versionCode，保证「只升 code」也能被更新检测识别。
        // 1.1.0：悬浮底栏、请求改写、AutoClaw 刷新域名修复、记录页胶囊修复、网关行为设置
        // 1.1.1：修自动签到日锁 scope 错配（每分钟重复签到）+ 弱网失败退避；活跃地图点亮
        // 1.1.2：自动签到不低于 06:00（凌晨上游未重置，「今日已签到」会指昨天，被误记成今天完成）
        // 1.1.3：修 WorkBuddy 签到被活跃格裁决误判成失败（1.1.2 引入）+ 解析签到奖励积分
        // 1.1.4：小浣熊签到改 WebView 领取（上游加阿里云验证码）+ 恢复首登任务 3000 分
        // ★★ 版本规则（2026-12-14 用户定）：
        //   **第三段满 10 进位**：1.1.9 → 1.1.10 **不存在**，直接 1.2.0；
        //   1.2.9 → 1.3.0，以此类推。这样 versionName 永远三段且第三段 < 10，
        //   避免出现 1.1.12 这种「看起来像低版本」的编号。
        //   versionCode 单调递增，与 versionName 解耦（CI 测试版另行叠加构建号）。
        // 1.1.5：豆包签到（任务中心独立分组）；WebView 执行器抽成通用 PageRunner；
        //        修多账号串号；修悬浮窗退到桌面残留
        // 1.1.6：豆包并入每日自动签到（含「今天签完了吗」的判定）
        // 1.2.0：小浣熊验证码稳定性（保留设备 Cookie + 三轮点击重试）；
        //        小浣熊移动端首登 3000；Qoder 免费版标为不适用
        versionCode = 307
        versionName = "1.2.8"

        // ★ 构建通道标记（2026-12-18 用户要求）：不改版本号命名规则，
        //   由构建方注入一个资源字符串，App 自己读它来显示「CI 测试版 / 正式版」。
        //   CI workflow 打包时传 -PtydBuildChannel=ci；正式发布与本地构建默认 formal。
        val buildChannel = (project.findProperty("tydBuildChannel") as String?)?.trim().orEmpty()
            .ifEmpty { "formal" }
        resValue("string", "build_channel", buildChannel)
        // ★ CI 构建号（2026-12-19）：更新比较要把它拼回本地版本（1.2.2-ci.33），
        //   否则本地「1.2.2-ci」与远端「1.2.2-ci.33」比永远判成有新版本。
        //   CI workflow 传 -PtydCiNumber=$(cat .ci-build-number)；本地/正式版为 0。
        val ciNumber = (project.findProperty("tydCiNumber") as String?)?.trim().orEmpty().ifEmpty { "0" }
        resValue("string", "build_ci_number", ciNumber)
    }

    buildFeatures {
        compose = true
    }

    signingConfigs {
        // 只有存在 keystore.properties 时才创建 release 签名；
        // 本地只出 debug 包时不依赖该文件。
        if (hasReleaseKeystore) {
            create("release") {
                storeFile = file(keystoreValue("storeFile"))
                storePassword = keystoreValue("storePassword")
                keyAlias = keystoreValue("keyAlias")
                keyPassword = keystoreValue("keyPassword")
            }
        }
    }

    buildTypes {
        // 两个变体都开 R8。注意 AGP 对 debuggable 构建会禁用「优化与混淆」
        // （构建时会提示 “All code optimizations and obfuscation are disabled for
        // debuggable builds”），但**代码裁剪照常生效**——这才是体积的大头：
        // material-icons-extended 的 10660 个未使用图标类会被裁掉。
        // 裁剪后 debug 3.5MB / release 1.4MB（未开前 debug 是 16.8MB）。
        //
        // debug = 本地开发包：applicationId 加 .debug 后缀、应用名加 Debug，
        // 用 debug 签名，可与 release 包同机共存、互不覆盖。
        debug {
            isMinifyEnabled = true
            isShrinkResources = true
            applicationIdSuffix = ".debug"
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
        // release = 仅由 GitHub Actions 云端构建并发版；本地不产出 release 包。
        release {
            // 本地沙箱是 aarch64 + qemu 模拟 x86-64，R8 在这种环境下要跑十几分钟，
            // 经常把构建拖到超时。本地构建时用 -PnoR8 跳过（APK 会大一些，仅测试用）。
            // CI 云端是原生 x86-64，不传这个参数，仍然开启混淆。
            val skipR8 = project.hasProperty("noR8")
            isMinifyEnabled = !skipR8
            isShrinkResources = !skipR8
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            if (hasReleaseKeystore) signingConfig = signingConfigs.getByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        resources.excludes += setOf(
            "/META-INF/{AL2.0,LGPL2.1}",
            "META-INF/DEPENDENCIES",
            "META-INF/LICENSE*",
            "META-INF/NOTICE*",
            // JSch（mwiede 0.2.21）是多版本 jar，META-INF/versions/N/OSGI-INF/MANIFEST.MF
            // 与主 manifest 重名，不排除会报 mergeReleaseJavaResource 冲突
            "META-INF/versions/*/OSGI-INF/MANIFEST.MF",
            "META-INF/versions/*/module-info.class",
            "META-INF/versions/*/com/jcraft/**",
            "META-INF/OSGI-INF/MANIFEST.MF",
        )
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(project(":core"))

    // :core 用 implementation 引 gson，不传递；app 里要直接构造 JsonObject（如动作 payload）
    implementation("com.google.code.gson:gson:2.11.0")

    // 液态玻璃悬浮底栏的背景采样/模糊（上游同款）
    implementation("dev.chrisbanes.haze:haze:1.6.10")

    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.security:security-crypto:1.1.0-alpha06")

    // Shizuku：无 Root 也能以 adb shell 身份调系统服务（改 Doze 白名单、standby bucket 等）

    debugImplementation("androidx.compose.ui:ui-tooling")

    // app 单测（崩溃日志导出文本是纯 JVM 测试；CrashReporter 走 Robolectric）
    testImplementation("junit:junit:4.13.2")
}
