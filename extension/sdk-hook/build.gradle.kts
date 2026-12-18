/*
 * Copyright 2026 Blocker
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

import com.merxury.blocker.BlockerBuildType
import java.io.File

plugins {
    alias(libs.plugins.blocker.android.application)
}

fun parseValidatedSha256List(propertyName: String, raw: String?): String {
    if (raw.isNullOrBlank()) return ""
    val sha256Regex = Regex("[0-9a-f]{64}")
    val normalized = raw
        .split(',', ';')
        .map { it.trim().lowercase().replace(":", "") }
        .filter { it.isNotEmpty() }
    normalized.forEach { fp ->
        require(sha256Regex.matches(fp)) {
            "Gradle property '$propertyName' contains invalid SHA-256 fingerprint: '$fp'"
        }
    }
    return normalized.distinct().joinToString(",")
}

android {
    namespace = "li.mercury.blocker.sdkhook"

    defaultConfig {
        applicationId = "li.mercury.blocker.sdkhook"
        minSdk = 26
        val gitCommitCount = providers.exec {
            commandLine("git", "rev-list", "--count", "HEAD")
        }.standardOutput.asText.get().trim()
        versionCode = gitCommitCount.toIntOrNull() ?: 1
        versionName = "1.0.$gitCommitCount"

        val playCertSha256 = parseValidatedSha256List(
            "blockerPlayCertSha256",
            providers.gradleProperty("blockerPlayCertSha256").orNull,
        )
        val releaseCertSha256 = parseValidatedSha256List(
            "blockerReleaseCertSha256",
            providers.gradleProperty("blockerReleaseCertSha256").orNull,
        )
        buildConfigField("String", "BLOCKER_PLAY_CERT_SHA256", "\"$playCertSha256\"")
        buildConfigField("String", "BLOCKER_RELEASE_CERT_SHA256", "\"$releaseCertSha256\"")
    }

    buildFeatures {
        buildConfig = true
    }

    buildTypes {
        debug {
            applicationIdSuffix = BlockerBuildType.DEBUG.applicationIdSuffix
            manifestPlaceholders["blockerPackageName"] = "com.merxury.blocker.debug"
        }
        getByName("release") {
            isMinifyEnabled = providers.gradleProperty("minifyWithR8")
                .map(String::toBooleanStrict).getOrElse(true)
            applicationIdSuffix = BlockerBuildType.RELEASE.applicationIdSuffix
            manifestPlaceholders["blockerPackageName"] = "com.merxury.blocker"
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )

            val releaseStoreFile = providers.gradleProperty("releaseStoreFile").orNull?.takeIf { it.isNotBlank() }
            signingConfig = if (releaseStoreFile != null) {
                signingConfigs.create("release") {
                    storeFile = File(releaseStoreFile)
                    storePassword = providers.gradleProperty("releaseStorePassword").get()
                    keyAlias = providers.gradleProperty("releaseKeyAlias").get()
                    keyPassword = providers.gradleProperty("releaseKeyPassword").get()
                }
            } else {
                signingConfigs.named("debug").get()
            }
        }
    }

    packaging {
        resources {
            excludes.add("/META-INF/{AL2.0,LGPL2.1}")
        }
    }

    testOptions.unitTests.isIncludeAndroidResources = true
}

dependencies {
    implementation(projects.core.sdkHookContract)
    compileOnly(libs.libxposed.api)
    implementation(libs.libxposed.service)
    implementation(libs.kotlinx.coroutines.core)

    testImplementation(libs.junit4)
    testImplementation(libs.truth)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.libxposed.api)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)
}

dependencyGuard {
    configuration("releaseRuntimeClasspath")
}

licensee {
    allowUrl("https://github.com/libxposed/service/blob/master/LICENSE") // Apache-2.0
}

// Validate release signing trust anchors only when packaging the Extension release APK so
// unrelated signed :app-compose builds are never blocked at configuration time.
tasks.matching { it.name == "packageRelease" }.configureEach {
    val hasReleaseStore = providers.gradleProperty("releaseStoreFile").map { it.isNotBlank() }.orElse(false)
    val allowSameSignerOnly = providers.gradleProperty("allowSameSignerOnly")
        .map(String::toBooleanStrict).orElse(false)
    val playCert = providers.gradleProperty("blockerPlayCertSha256").map {
        parseValidatedSha256List("blockerPlayCertSha256", it)
    }.orElse("")
    val releaseCert = providers.gradleProperty("blockerReleaseCertSha256").map {
        parseValidatedSha256List("blockerReleaseCertSha256", it)
    }.orElse("")
    inputs.property("sdkHookHasReleaseStore", hasReleaseStore)
    inputs.property("sdkHookAllowSameSignerOnly", allowSameSignerOnly)
    inputs.property("sdkHookPlayCert", playCert)
    inputs.property("sdkHookReleaseCert", releaseCert)
    doFirst {
        if (hasReleaseStore.get() && !allowSameSignerOnly.get()) {
            require(playCert.get().isNotEmpty() || releaseCert.get().isNotEmpty()) {
                "Official signed Extension release builds must pass -PblockerPlayCertSha256 " +
                    "(Google Play App Signing cert) and/or -PblockerReleaseCertSha256, or explicitly " +
                    "opt into -PallowSameSignerOnly=true."
            }
        }
    }
}
