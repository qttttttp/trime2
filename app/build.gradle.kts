/*
 * SPDX-FileCopyrightText: 2015 - 2025 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
@file:Suppress("UnstableApiUsage")

import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.net.URL
import java.security.MessageDigest
import java.util.Properties

plugins {
    id("com.osfans.trime.app-convention")
    id("com.osfans.trime.native-app-convention")
    id("com.osfans.trime.data-checksums")
    id("com.osfans.trime.native-cache-hash")
    id("com.osfans.trime.opencc-data")
    alias(libs.plugins.aboutlibraries)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.kotlin.parcelize)
    alias(libs.plugins.ksp)
}

// ===== 本地 ASR 运行时 AAR：构建期自动下载（推补丁即生效，不依赖 CI workflow） =====
// 注意:顶层 java 会被 DSL 解析成 java{} 扩展,故用 import 短名;runCatching 规避 try 候选歧义。
run {
    val ver = "2.0.3"
    val aar = rootProject.file("app/libs/sherpa-onnx-$ver.aar")
    val minSize = 40L * 1024 * 1024
    if (!aar.isFile || aar.length() < minSize) {
        val url = "https://github.com/k2-fsa/sherpa-onnx/releases/download/v$ver/sherpa-onnx-$ver.aar"
        println("[sherpa-onnx] downloading $url")
        runCatching {
            aar.parentFile.mkdirs()
            val conn = URL(url).openConnection()
            conn.connectTimeout = 30000
            conn.readTimeout = 300000
            aar.writeBytes(conn.getInputStream().readBytes())
        }.onFailure {
            println("[sherpa-onnx] download failed: ${it.message}")
        }
    }
    if (!aar.isFile || aar.length() < minSize) {
        throw GradleException("[sherpa-onnx] AAR 未就绪：检查网络，或手动放置 app/libs/sherpa-onnx-$ver.aar")
    }
    val hex = MessageDigest.getInstance("SHA-256")
        .digest(aar.readBytes()).joinToString("") { "%02x".format(it.toInt() and 0xff) }
    if (hex != "4c766e2e74c9d33d595338c21fe3b305c73ba45d47e96a235675c33142a2ec50") {
        throw GradleException("[sherpa-onnx] AAR sha256 不匹配: $hex")
    }
    println("[sherpa-onnx] AAR ready ${aar.length()} bytes")
}
android {
    namespace = "com.osfans.trime"
    compileSdk = 35
    buildToolsVersion = "35.0.0"
// 1. 定义签名配置
    signingConfigs {
        // 使用 findProperty 避免属性缺失时直接崩溃
        val keyPath = project.findProperty("signKeyFile") as? String

        if (!keyPath.isNullOrBlank()) {
            create("myCustomConfig") {
                storeFile = file(keyPath) // 关键：必须用 file() 包裹路径
                storePassword = project.findProperty("signKeyStorePwd") as? String
                keyAlias = project.findProperty("signKeyAlias") as? String
                keyPassword = project.findProperty("signKeyPwd") as? String
            }
        }
    }
    defaultConfig {
        applicationId = "com.nirenr.trime"
        minSdk = 21
        targetSdk = 35
        versionCode = 100
        versionName = "1.0.0"

        multiDexEnabled = true
        buildConfigField("String", "BUILDER", "\"${project.builder}\"")
        buildConfigField("long", "BUILD_TIMESTAMP", project.buildTimestamp)
        buildConfigField("String", "BUILD_COMMIT_HASH", "\"${project.buildCommitHash}\"")
        buildConfigField("String", "BUILD_GIT_REPO", "\"${project.buildGitRepo}\"")
        buildConfigField("String", "BUILD_VERSION_NAME", "\"${project.buildVersionName}\"")

        // --- 新增：注入 APP_KEY ---
        // 从文件中获取，如果文件或 Key 不存在，提供一个默认空字符串，防止编译报错
        var appKey = project.findProperty("API_KEY") as String
        buildConfigField("String", "API_KEY", appKey)
        var appId = project.findProperty("API_ID") as String
        buildConfigField("String", "API_ID", appId)
        // -------------------------
    }

    base {
        // https://www.norio.be/blog/archivesBaseName-removed-from-gradle9.html
        archivesName = "${defaultConfig.applicationId}-${defaultConfig.versionName}"
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            // 2. 引用它
            signingConfig = signingConfigs.getByName("myCustomConfig")
            resValue("string", "trime_app_name", "@string/app_name_release")
        }
        debug {
            // 2. 引用它
            signingConfig = signingConfigs.getByName("myCustomConfig")
            resValue("string", "trime_app_name", "@string/app_name_debug")
        }
        all {
            // remove META-INF/version-control-info.textproto
            @Suppress("UnstableApiUsage")
            vcsInfo.include = false
        }
    }

    buildFeatures {
        buildConfig = true
        viewBinding = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

    kotlin {
        compilerOptions {
            // https://youtrack.jetbrains.com/issue/KT-55947
            jvmTarget.set(JvmTarget.JVM_11)
            // https://youtrack.jetbrains.com/issue/KT-73255/Change-defaulting-rule-for-annotations
            freeCompilerArgs.add("-Xannotation-default-target=param-property")
        }
    }

    // hack workaround lint gradle 8.0.2
    lint {
        checkReleaseBuilds = false
    }

    testOptions {
        unitTests.all {
            it.useJUnitPlatform()
        }
    }

    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }

    packaging {
        jniLibs {
            // sherpa-onnx AAR 全量带 4 个 ABI 和多余的 C/C++ 包装 so。
            // 单 ABI 出包时只保留 jni + runtime 两个即可，省约 2~3MB。
            // 若把 AAR 换成官方"仅 jniLibs"方案则无需此排除。
            excludes += listOf(
                "**/libsherpa-onnx-c-api.so",
                "**/libsherpa-onnx-cxx-api.so",
                "**/libonnxruntime4j_jni.so",
            )
        }
        resources {
            excludes +=
                setOf(
                    "/META-INF/*.version",
                    "/META-INF/*.kotlin_module", // cannot be excluded actually
                    "/META-INF/androidx/**",
                    "/DebugProbesKt.bin",
                    "/kotlin-tooling-metadata.json",
                )
        }
    }
}

kotlin {
    sourceSets.configureEach {
        kotlin.srcDir(layout.buildDirectory.dir("generated/ksp/$name/kotlin"))
    }
}

aboutLibraries {
    collect {
        configPath.set(file("licenses").takeIf { it.exists() })
        fetchRemoteLicense.set(false)
        fetchRemoteFunding.set(false)
        includePlatform.set(false)
    }
    export {
        excludeFields.set(
            setOf("generated", "developers", "organization", "scm", "funding", "content"),
        )
    }
}

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

android.applicationVariants.all {
    val variantName = name.replaceFirstChar { it.uppercase() }
    tasks.findByName("generateDataChecksums")?.also {
        tasks.getByName("merge${variantName}Assets").dependsOn(it)
    }
}

dependencies {
    // Markwon 核心库（必须引入）
    implementation("io.noties.markwon:core:4.6.2")
    // 如果你后续需要渲染像常用的：删除线、表格、任务列表等扩展语法（可选）
    // implementation "io.noties.markwon:ext-strikethrough:4.6.2"
    // implementation "io.noties.markwon:ext-tables:4.6.2"
    implementation(files("libs/com.vivo.speechsdk.asr_tts_5.2.4.00_external.aar"))
    // 上游 a1cda363 新增 SvgBackgroundDrawable,依赖 AndroidSVG 渲染 SVG 主题背景,
    // 但上游 build.gradle.kts 漏加依赖,导致 compileReleaseJavaWithJavac 报
    // "package com.caverock.androidsvg does not exist"。这里补上 Android 版 AAR
    // (注意坐标是 com.caverock:androidsvg-aar,不是 com.caverock.androidsvg:androidsvg)。
    implementation("com.caverock:androidsvg-aar:1.4")
    // 本地 ASR（sherpa-onnx）：把 sherpa-onnx-<ver>.aar 放进 app/libs/，
    // 下面的 fileTree(libs) 会自动纳入。不放此 AAR 时，代码用反射判空降级，
    // 其余语音引擎（vivo/系统/AI）照常工作，不会编译或运行失败。
    ksp(project(":codegen"))
    implementation(fileTree(mapOf("dir" to "libs", "include" to listOf("*.jar", "*.aar"))))
    implementation(libs.kotlinx.coroutines)
    //implementation(libs.kotlinx.serialization.json)
    implementation(libs.androidx.activity)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.autofill)
    implementation(libs.androidx.constraintlayout)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.navigation.fragment)
    implementation(libs.androidx.navigation.ui)
    implementation(libs.androidx.paging.runtime.ktx)
    implementation(libs.androidx.preference)
    implementation(libs.androidx.recyclerview)
    //ksp(libs.androidx.room.compiler)
    //implementation(libs.androidx.room.runtime)
    //implementation(libs.androidx.room.ktx)
    //implementation(libs.androidx.room.paging)
    implementation(libs.androidx.viewpager2)
    implementation(libs.androidx.work.runtime.ktx)
    implementation(libs.flexbox)
    //implementation(libs.bravh)
    //implementation(libs.kaml)
    //implementation(libs.timber)
    //implementation(libs.xxpermissions)
    //ksp(libs.kotlin.inject.compiler)
    //implementation(libs.kotlin.inject.runtime)
    //implementation(libs.splitties.bitflags)
    //implementation(libs.splitties.systemservices)
    //implementation(libs.splitties.views.dsl)
    //implementation(libs.splitties.views.dsl.constraintlayout)
    //implementation(libs.splitties.views.dsl.coordinatorlayout)
    //implementation(libs.splitties.views.dsl.recyclerview)
    //implementation(libs.splitties.views.recyclerview)
    implementation(libs.aboutlibraries.core)
    //implementation(libs.iconics.core)
    //implementation(libs.community.material.typeface) {
    //    artifact { type = "aar" }
    //}
    implementation("com.squareup.okhttp3:okhttp:4.9.1")
    implementation("com.google.code.gson:gson:2.8.6")
    // ML Kit 数字墨水（手写识别）。
    // 本体 AAR 已放进 app/libs/（上面的 fileTree 会自动包含），
    // 这里补它 POM 里的传递依赖，否则编译期会缺 tasks/transport 等符号。
    implementation("com.google.mlkit:digital-ink-common:16.0.0")
    implementation("com.google.mlkit:common:18.11.0")
    implementation("com.google.android.gms:play-services-base:18.5.0")
    implementation("com.google.android.gms:play-services-basement:18.4.0")
    implementation("com.google.android.gms:play-services-tasks:18.2.0")
    implementation("com.google.firebase:firebase-components:16.1.0")
    implementation("com.google.firebase:firebase-encoders:16.1.0")
    implementation("com.google.firebase:firebase-encoders-json:17.1.0")
    implementation("com.google.android.datatransport:transport-api:2.2.1")
    implementation("com.google.android.datatransport:transport-backend-cct:2.3.3")
    implementation("com.google.android.datatransport:transport-runtime:2.2.6")
    // Testing
    //testImplementation(libs.junit)
    //testImplementation(libs.kotest.runner.junit5)
    //testImplementation(libs.kotest.assertions.core)
    //androidTestImplementation(libs.junit)
}

configurations {
    all {
        // remove Baseline Profile Installer or whatever it is...
        exclude(group = "androidx.profileinstaller", module = "profileinstaller")
    }
}
