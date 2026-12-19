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

package com.merxury.blocker.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import coil3.annotation.ExperimentalCoilApi
import coil3.asImage
import coil3.compose.AsyncImagePreviewHandler
import com.merxury.blocker.core.model.ComponentType
import com.merxury.blocker.core.model.component.AppKey
import com.merxury.blocker.core.model.component.ComponentDeclaration
import com.merxury.blocker.core.model.component.ComponentId
import com.merxury.blocker.core.model.component.ComponentKey
import com.merxury.blocker.core.model.component.ComponentStatus
import com.merxury.blocker.core.model.component.ControlState
import com.merxury.blocker.core.model.component.IfwBlock
import com.merxury.blocker.core.model.component.PmSetting
import com.merxury.blocker.core.model.component.UserId
import com.merxury.blocker.core.model.data.ComponentDetail
import com.merxury.blocker.core.model.data.GeneralRule
import com.merxury.blocker.core.model.data.legacyGeneralRuleId
import com.merxury.blocker.core.model.history.Operation
import com.merxury.blocker.core.model.history.OperationEntry
import com.merxury.blocker.core.model.history.OperationSource
import com.merxury.blocker.core.model.system.AppEnabledSetting
import com.merxury.blocker.core.model.system.DeviceUser
import com.merxury.blocker.core.model.system.InstalledApp
import com.merxury.blocker.core.model.system.UserKind
import com.merxury.blocker.core.model.wake.Confidence
import com.merxury.blocker.core.model.wake.HoldCause
import com.merxury.blocker.core.model.wake.Justification
import com.merxury.blocker.core.model.wake.ReviveTrigger
import com.merxury.blocker.core.model.wake.WakeFindingDay
import com.merxury.blocker.core.model.wake.WakeVerdict
import com.merxury.blocker.core.model.wake.WakeVerdictDay
import com.merxury.blocker.core.ui.coil.ApkIcon
import java.time.LocalDate
import java.time.ZoneId
import kotlin.time.Instant

internal object FastlaneStoreFixtures {

    const val FEATURED_PACKAGE = "com.example.quickshop"

    private const val MAIL_PKG = "com.example.cloudmail"
    private const val VIDEO_PKG = "com.example.pulsevideo"
    private const val MUSIC_PKG = "com.example.wavemusic"
    private const val MAPS_PKG = "com.example.metromaps"
    private const val NEWS_PKG = "com.example.dailynews"
    private const val WEATHER_PKG = "com.example.skyweather"
    private const val GALLERY_PKG = "com.example.pixelgallery"

    private val workUser = UserId(10)

    fun deviceUsers(): List<DeviceUser> = listOf(
        DeviceUser(id = UserId.SYSTEM, name = "Personal", kind = UserKind.OWNER, parent = null, running = true),
        DeviceUser(id = workUser, name = "Work", kind = UserKind.WORK_PROFILE, parent = UserId.SYSTEM, running = true),
    )

    fun apps(chinese: Boolean): List<InstalledApp> {
        val baseInstall = Instant.parse("2025-09-12T08:00:00Z")
        val baseUpdate = Instant.parse("2026-11-28T10:30:00Z")

        fun app(
            pkg: String,
            enLabel: String,
            zhLabel: String,
            versionName: String,
            versionCode: Long,
            user: UserId = UserId.SYSTEM,
        ) = InstalledApp(
            key = AppKey(pkg, user),
            uid = 10100 + versionCode.toInt() % 50,
            label = if (chinese) zhLabel else enLabel,
            versionName = versionName,
            versionCode = versionCode,
            isSystem = false,
            enabled = true,
            enabledSetting = AppEnabledSetting.ENABLED,
            apkPath = "/data/app/$pkg/base.apk",
            dataDir = "/data/user/${user.value}/$pkg",
            firstInstallTime = baseInstall,
            lastUpdateTime = baseUpdate,
            minSdk = 26,
            targetSdk = 35,
        )

        return listOf(
            app(FEATURED_PACKAGE, "QuickShop", "轻购商城", "8.3.1", 80301),
            app(MAIL_PKG, "CloudMail", "云邮", "4.12.0", 41200),
            app(VIDEO_PKG, "Pulse Video", "极光视频", "6.5.2", 60502),
            app(MUSIC_PKG, "Wave Music", "声浪音乐", "3.9.4", 30904),
            app(MAPS_PKG, "Metro Maps", "随行地图", "11.2.0", 110200),
            app(NEWS_PKG, "Daily News", "每日资讯", "5.4.0", 50400),
            app(WEATHER_PKG, "Sky Weather", "晴空天气", "2.8.1", 20801),
            app(GALLERY_PKG, "Pixel Gallery", "相册图库", "4.0.3", 40003),
            app(MAIL_PKG, "CloudMail", "云邮", "4.12.0", 41200, user = workUser),
        )
    }

    fun rules(chinese: Boolean): List<GeneralRule> = listOf(
        GeneralRule(
            id = legacyGeneralRuleId(1),
            legacyRuleId = 1,
            name = if (chinese) "Firebase 统计分析" else "Firebase Analytics",
            iconUrl = "store://sdk/firebase",
            company = "Google",
            searchKeyword = listOf("com.google.android.gms.measurement.", "com.google.firebase.analytics."),
            description = if (chinese) {
                "收集应用使用数据与用户行为事件，可用于禁用非必要统计。"
            } else {
                "Collects app usage metrics and analytics events. Safe to block if you do not need telemetry."
            },
            safeToBlock = true,
            sideEffect = "",
            contributors = listOf("blocker-catalog"),
        ),
        GeneralRule(
            id = legacyGeneralRuleId(2),
            legacyRuleId = 2,
            name = if (chinese) "Google AdMob 广告" else "Google AdMob",
            iconUrl = "store://sdk/admob",
            company = "Google",
            searchKeyword = listOf("com.google.android.gms.ads."),
            description = if (chinese) {
                "移动应用广告投放组件，禁用后可减少开屏与横幅广告加载。"
            } else {
                "Mobile advertising SDK used to serve banner, interstitial, and rewarded ads."
            },
            safeToBlock = true,
            sideEffect = "",
            contributors = listOf("blocker-catalog"),
        ),
        GeneralRule(
            id = legacyGeneralRuleId(3),
            legacyRuleId = 3,
            name = if (chinese) "AppsFlyer 归因分析" else "AppsFlyer Attribution",
            iconUrl = "store://sdk/appsflyer",
            company = "AppsFlyer",
            searchKeyword = listOf("com.appsflyer."),
            description = if (chinese) {
                "移动广告归因与安装追踪组件。"
            } else {
                "Mobile attribution and marketing analytics SDK."
            },
            safeToBlock = true,
            sideEffect = "",
            contributors = listOf("blocker-catalog"),
        ),
        GeneralRule(
            id = legacyGeneralRuleId(4),
            legacyRuleId = 4,
            name = if (chinese) "Adjust 追踪" else "Adjust Tracker",
            iconUrl = "store://sdk/adjust",
            company = "Adjust",
            searchKeyword = listOf("com.adjust.sdk."),
            description = if (chinese) {
                "广告投放效果与用户留存追踪服务。"
            } else {
                "Ad attribution and user retention tracking SDK."
            },
            safeToBlock = true,
            sideEffect = "",
            contributors = listOf("blocker-catalog"),
        ),
        GeneralRule(
            id = legacyGeneralRuleId(5),
            legacyRuleId = 5,
            name = if (chinese) "Bugsnag 崩溃上报" else "Bugsnag Crash Reporting",
            iconUrl = "store://sdk/bugsnag",
            company = "SmartBear",
            searchKeyword = listOf("com.bugsnag.android."),
            description = if (chinese) {
                "后台自动上传崩溃与异常诊断报告。"
            } else {
                "Background crash and error telemetry reporting."
            },
            safeToBlock = true,
            sideEffect = "",
            contributors = listOf("blocker-catalog"),
        ),
        GeneralRule(
            id = legacyGeneralRuleId(6),
            legacyRuleId = 6,
            name = if (chinese) "穿山甲广告 SDK" else "Pangle Ads SDK",
            iconUrl = "store://sdk/pangle",
            company = "ByteDance",
            searchKeyword = listOf("com.bytedance.sdk.openadsdk."),
            description = if (chinese) {
                "开屏、信息流与激励视频广告组件。"
            } else {
                "Splash, feed, and rewarded video advertising SDK."
            },
            safeToBlock = true,
            sideEffect = "",
            contributors = listOf("blocker-catalog"),
        ),
    )

    fun components(): List<ComponentStatus> {
        fun status(
            pkg: String,
            cls: String,
            type: ComponentType,
            ifwBlocked: Boolean = false,
            pmDisabled: Boolean = false,
            exported: Boolean = false,
        ) = ComponentStatus(
            declaration = ComponentDeclaration(
                id = ComponentId(pkg, cls),
                type = type,
                exported = exported,
                enabledInManifest = true,
            ),
            state = ControlState(
                pm = if (pmDisabled) PmSetting.DISABLED else PmSetting.DEFAULT,
                ifw = if (ifwBlocked) IfwBlock.BLOCKED else IfwBlock.NOT_BLOCKED,
            ),
        )

        return listOf(
            // QuickShop (featured app for App Detail: SDK + Service + Activity + App info fit cleanly on 400dp width)
            status(FEATURED_PACKAGE, "com.google.android.gms.measurement.AppMeasurementJobService", ComponentType.SERVICE, ifwBlocked = true),
            status(FEATURED_PACKAGE, "com.google.android.gms.measurement.AppMeasurementService", ComponentType.SERVICE, ifwBlocked = true),
            status(FEATURED_PACKAGE, "com.google.android.gms.ads.AdService", ComponentType.SERVICE, ifwBlocked = true),
            status(FEATURED_PACKAGE, "com.google.android.gms.ads.AdActivity", ComponentType.ACTIVITY, ifwBlocked = true, exported = false),
            status(FEATURED_PACKAGE, "com.bytedance.sdk.openadsdk.multipro.aidl.BinderPoolService", ComponentType.SERVICE, ifwBlocked = true),
            status(FEATURED_PACKAGE, "com.example.quickshop.push.KeepAliveService", ComponentType.SERVICE, ifwBlocked = true),
            status(FEATURED_PACKAGE, "com.example.quickshop.cart.CartSyncService", ComponentType.SERVICE),
            status(FEATURED_PACKAGE, "com.example.quickshop.checkout.OrderNotifyService", ComponentType.SERVICE),
            status(FEATURED_PACKAGE, "com.example.quickshop.MainActivity", ComponentType.ACTIVITY, exported = true),
            // CloudMail
            status(MAIL_PKG, "com.google.android.gms.measurement.AppMeasurementService", ComponentType.SERVICE, ifwBlocked = true),
            status(MAIL_PKG, "com.appsflyer.SingleInstallBroadcastReceiver", ComponentType.RECEIVER, pmDisabled = true, exported = true),
            status(MAIL_PKG, "com.bugsnag.android.BugsnagService", ComponentType.SERVICE, ifwBlocked = true),
            status(MAIL_PKG, "com.example.cloudmail.sync.MailFetchService", ComponentType.SERVICE),
            // Pulse Video
            status(VIDEO_PKG, "com.google.android.gms.ads.AdService", ComponentType.SERVICE, ifwBlocked = true),
            status(VIDEO_PKG, "com.google.android.gms.measurement.AppMeasurementService", ComponentType.SERVICE, ifwBlocked = true),
            status(VIDEO_PKG, "com.bytedance.sdk.openadsdk.activity.TTRewardVideoActivity", ComponentType.ACTIVITY, ifwBlocked = true),
            status(VIDEO_PKG, "com.appsflyer.AFInstallReferrerReceiver", ComponentType.RECEIVER, pmDisabled = true),
            status(VIDEO_PKG, "com.example.pulsevideo.player.PlaybackService", ComponentType.SERVICE),
            // Wave Music
            status(MUSIC_PKG, "com.google.android.gms.measurement.AppMeasurementService", ComponentType.SERVICE, ifwBlocked = true),
            status(MUSIC_PKG, "com.adjust.sdk.AdjustReferrerReceiver", ComponentType.RECEIVER, pmDisabled = true),
            status(MUSIC_PKG, "com.example.wavemusic.AudioService", ComponentType.SERVICE),
            // Metro Maps
            status(MAPS_PKG, "com.google.android.gms.measurement.AppMeasurementService", ComponentType.SERVICE, ifwBlocked = true),
            status(MAPS_PKG, "com.bugsnag.android.BugsnagService", ComponentType.SERVICE),
            status(MAPS_PKG, "com.example.metromaps.NavService", ComponentType.SERVICE),
            // Daily News
            status(NEWS_PKG, "com.google.android.gms.ads.AdService", ComponentType.SERVICE, ifwBlocked = true),
            status(NEWS_PKG, "com.appsflyer.SingleInstallBroadcastReceiver", ComponentType.RECEIVER, pmDisabled = true),
            status(NEWS_PKG, "com.adjust.sdk.AdjustReferrerReceiver", ComponentType.RECEIVER, pmDisabled = true),
            status(NEWS_PKG, "com.bytedance.sdk.openadsdk.activity.TTFullScreenVideoActivity", ComponentType.ACTIVITY, ifwBlocked = true),
            // Sky Weather
            status(WEATHER_PKG, "com.google.android.gms.ads.AdService", ComponentType.SERVICE, ifwBlocked = true),
            status(WEATHER_PKG, "com.example.skyweather.WidgetUpdateService", ComponentType.SERVICE),
            // Pixel Gallery
            status(GALLERY_PKG, "com.bugsnag.android.BugsnagService", ComponentType.SERVICE, ifwBlocked = true),
            status(GALLERY_PKG, "com.example.pixelgallery.MediaIndexService", ComponentType.SERVICE),
        )
    }

    fun componentDetails(chinese: Boolean): Map<String, ComponentDetail> = listOf(
        ComponentDetail(
            name = "com.google.android.gms.measurement.AppMeasurementJobService",
            sdkName = if (chinese) "Firebase 统计分析" else "Firebase Analytics",
            description = if (chinese) "在后台定时上传统计分析事件" else "Uploads analytics events in the background",
            recommendToBlock = true,
        ),
        ComponentDetail(
            name = "com.google.android.gms.measurement.AppMeasurementService",
            sdkName = if (chinese) "Firebase 统计分析" else "Firebase Analytics",
            description = if (chinese) "收集应用使用情况和埋点数据" else "Collects app usage and telemetry metrics",
            recommendToBlock = true,
        ),
        ComponentDetail(
            name = "com.google.android.gms.ads.AdService",
            sdkName = if (chinese) "Google AdMob 广告" else "Google AdMob",
            description = if (chinese) "预加载广告资源并上报曝光数据" else "Preloads ad creative and reports impressions",
            recommendToBlock = true,
        ),
        ComponentDetail(
            name = "com.bytedance.sdk.openadsdk.multipro.aidl.BinderPoolService",
            sdkName = if (chinese) "穿山甲广告 SDK" else "Pangle Ads SDK",
            description = if (chinese) "跨进程广告调度与保活服务" else "Cross-process ad binder pool service",
            recommendToBlock = true,
        ),
        ComponentDetail(
            name = "com.example.quickshop.push.KeepAliveService",
            sdkName = "",
            description = if (chinese) "后台常驻保活服务，关闭后不影响正常购物" else "Background keep-alive service; safe to block",
            recommendToBlock = true,
        ),
        ComponentDetail(
            name = "com.example.quickshop.cart.CartSyncService",
            sdkName = "",
            description = if (chinese) "同步购物车数据，不建议禁用" else "Syncs shopping cart state across devices",
            recommendToBlock = false,
        ),
        ComponentDetail(
            name = "com.example.quickshop.checkout.OrderNotifyService",
            sdkName = "",
            description = if (chinese) "推送订单发货与物流状态通知" else "Delivers order shipping and status alerts",
            recommendToBlock = false,
        ),
    ).associateBy { it.name }

    fun wakeDetection(today: LocalDate): Pair<List<WakeFindingDay>, List<WakeVerdictDay>> {
        val day = today.toEpochDay()
        val nowNanos = 1_750_000_000_000_000_000L
        val screenOff75Min = 75L * 60L * 1_000_000_000L

        val findings = listOf(
            WakeFindingDay(
                id = "f-shop-restart",
                day = day,
                target = FEATURED_PACKAGE,
                pathKey = "service:$FEATURED_PACKAGE/.push.KeepAliveService",
                trigger = ReviveTrigger.STICKY_RESTART.name,
                hold = null,
                actor = FEATURED_PACKAGE,
                detail = "$FEATURED_PACKAGE.push.KeepAliveService",
                actorInBackground = true,
                afterKill = "USER_REQUESTED",
                justification = Justification.NONE.name,
                confidence = Confidence.DIRECT.name,
                chainRoot = null,
                chainDepth = 0,
                count = 4,
                durationNanos = 0,
                screenOffNanos = 0,
                lastSeenNanos = nowNanos,
                downstreamStarts = 0,
            ),
            WakeFindingDay(
                id = "f-video-screenoff",
                day = day,
                target = VIDEO_PKG,
                pathKey = "hold:$VIDEO_PKG:fgs",
                trigger = null,
                hold = HoldCause.FOREGROUND_SERVICE.name,
                actor = VIDEO_PKG,
                detail = "$VIDEO_PKG.push.PreloadService",
                actorInBackground = true,
                afterKill = null,
                justification = Justification.NONE.name,
                confidence = Confidence.DIRECT.name,
                chainRoot = null,
                chainDepth = 0,
                count = 3,
                durationNanos = screenOff75Min,
                screenOffNanos = screenOff75Min,
                lastSeenNanos = nowNanos - 600_000_000_000L,
                downstreamStarts = 0,
            ),
            WakeFindingDay(
                id = "f-mail-peer",
                day = day,
                target = MAIL_PKG,
                pathKey = "peer:$FEATURED_PACKAGE->$MAIL_PKG",
                trigger = ReviveTrigger.PEER_SERVICE.name,
                hold = null,
                actor = FEATURED_PACKAGE,
                detail = "$MAIL_PKG.sync.PushBridgeService",
                actorInBackground = true,
                afterKill = null,
                justification = Justification.NONE.name,
                confidence = Confidence.DIRECT.name,
                chainRoot = null,
                chainDepth = 1,
                count = 3,
                durationNanos = 0,
                screenOffNanos = 0,
                lastSeenNanos = nowNanos - 1_200_000_000_000L,
                downstreamStarts = 0,
            ),
        )

        val verdicts = listOf(
            WakeVerdictDay(
                day = day,
                target = FEATURED_PACKAGE,
                verdict = WakeVerdict.KEEP_ALIVE.name,
                revives = 5,
                noneRevives = 4,
                afterKillRevives = 4,
                afterKillNoneRevives = 4,
                peerBackgroundNoneRevives = 0,
                screenOffHoldNoneNanos = 0,
                wakesOthers = 3,
                downstreamStarts = 3,
            ),
            WakeVerdictDay(
                day = day,
                target = VIDEO_PKG,
                verdict = WakeVerdict.KEEP_ALIVE.name,
                revives = 3,
                noneRevives = 3,
                afterKillRevives = 0,
                afterKillNoneRevives = 0,
                peerBackgroundNoneRevives = 0,
                screenOffHoldNoneNanos = screenOff75Min,
                wakesOthers = 0,
                downstreamStarts = 0,
            ),
            WakeVerdictDay(
                day = day,
                target = MAIL_PKG,
                verdict = WakeVerdict.SUSPICIOUS.name,
                revives = 3,
                noneRevives = 3,
                afterKillRevives = 0,
                afterKillNoneRevives = 0,
                peerBackgroundNoneRevives = 3,
                screenOffHoldNoneNanos = 0,
                wakesOthers = 0,
                downstreamStarts = 0,
            ),
        )

        return findings to verdicts
    }

    // Matches DefaultZoneIdTimeZoneMonitor so timestamps stay identical across DST transitions.
    val displayZone: ZoneId = ZoneId.of("Europe/Warsaw")

    fun history(today: LocalDate): Pair<List<Operation>, Map<Long, List<OperationEntry>>> {
        val before = ControlState(PmSetting.DEFAULT, IfwBlock.NOT_BLOCKED)
        val blockedIfw = ControlState(PmSetting.DEFAULT, IfwBlock.BLOCKED)
        val blockedPm = ControlState(PmSetting.DISABLED, IfwBlock.NOT_BLOCKED)

        fun instantOf(date: LocalDate, hour: Int, minute: Int): Instant = Instant.fromEpochSeconds(date.atTime(hour, minute).atZone(displayZone).toEpochSecond())

        val op1 = Operation(
            id = 1,
            timestamp = instantOf(today, 10, 24),
            source = OperationSource.APP_DETAIL,
            ref = FEATURED_PACKAGE,
            entryCount = 3,
            blockedCount = 3,
        )
        val op2 = Operation(
            id = 2,
            timestamp = instantOf(today, 9, 15),
            source = OperationSource.GENERAL_RULE,
            entryCount = 5,
            blockedCount = 5,
        )
        val op3 = Operation(
            id = 3,
            timestamp = instantOf(today.minusDays(1), 21, 40),
            source = OperationSource.SEARCH,
            ref = VIDEO_PKG,
            entryCount = 2,
            blockedCount = 2,
        )
        val op4 = Operation(
            id = 4,
            timestamp = instantOf(today.minusDays(1), 18, 5),
            source = OperationSource.IMPORT_BLOCKER_RULE,
            ref = NEWS_PKG,
            entryCount = 6,
            blockedCount = 6,
        )

        val entries = mapOf(
            op1.id to listOf(
                OperationEntry(
                    operationId = op1.id,
                    key = ComponentKey(ComponentId(FEATURED_PACKAGE, "com.google.android.gms.ads.AdService"), UserId.SYSTEM),
                    type = ComponentType.SERVICE,
                    before = before,
                    after = blockedIfw,
                ),
                OperationEntry(
                    operationId = op1.id,
                    key = ComponentKey(ComponentId(FEATURED_PACKAGE, "com.google.android.gms.measurement.AppMeasurementService"), UserId.SYSTEM),
                    type = ComponentType.SERVICE,
                    before = before,
                    after = blockedIfw,
                ),
                OperationEntry(
                    operationId = op1.id,
                    key = ComponentKey(ComponentId(FEATURED_PACKAGE, "com.example.quickshop.push.KeepAliveService"), UserId.SYSTEM),
                    type = ComponentType.SERVICE,
                    before = before,
                    after = blockedIfw,
                ),
            ),
            op2.id to listOf(
                OperationEntry(
                    operationId = op2.id,
                    key = ComponentKey(ComponentId(MAIL_PKG, "com.google.android.gms.measurement.AppMeasurementService"), UserId.SYSTEM),
                    type = ComponentType.SERVICE,
                    before = before,
                    after = blockedIfw,
                ),
                OperationEntry(
                    operationId = op2.id,
                    key = ComponentKey(ComponentId(VIDEO_PKG, "com.appsflyer.AFInstallReferrerReceiver"), UserId.SYSTEM),
                    type = ComponentType.RECEIVER,
                    before = before,
                    after = blockedPm,
                ),
            ),
            op3.id to listOf(
                OperationEntry(
                    operationId = op3.id,
                    key = ComponentKey(ComponentId(VIDEO_PKG, "com.bytedance.sdk.openadsdk.activity.TTRewardVideoActivity"), UserId.SYSTEM),
                    type = ComponentType.ACTIVITY,
                    before = before,
                    after = blockedIfw,
                ),
            ),
            op4.id to listOf(
                OperationEntry(
                    operationId = op4.id,
                    key = ComponentKey(ComponentId(NEWS_PKG, "com.adjust.sdk.AdjustReferrerReceiver"), UserId.SYSTEM),
                    type = ComponentType.RECEIVER,
                    before = before,
                    after = blockedPm,
                ),
            ),
        )

        return listOf(op1, op2, op3, op4) to entries
    }

    @OptIn(ExperimentalCoilApi::class)
    fun imagePreviewHandler(): AsyncImagePreviewHandler = AsyncImagePreviewHandler { request ->
        when (val data = request.data) {
            is ApkIcon -> drawAppIcon(data.packageName).asImage()
            is String -> drawSdkIcon(data).asImage()
            else -> drawAppIcon(FEATURED_PACKAGE).asImage()
        }
    }

    private data class IconStyle(val bg: Int, val fg: Int, val glyph: String)

    private val appStyles = mapOf(
        FEATURED_PACKAGE to IconStyle(0xFF00796B.toInt(), 0xFFFFFFFF.toInt(), "Q"),
        MAIL_PKG to IconStyle(0xFF1E88E5.toInt(), 0xFFFFFFFF.toInt(), "M"),
        VIDEO_PKG to IconStyle(0xFFE53935.toInt(), 0xFFFFFFFF.toInt(), "▶"),
        MUSIC_PKG to IconStyle(0xFF8E24AA.toInt(), 0xFFFFFFFF.toInt(), "♪"),
        MAPS_PKG to IconStyle(0xFF2E7D32.toInt(), 0xFFFFFFFF.toInt(), "N"),
        NEWS_PKG to IconStyle(0xFFF4511E.toInt(), 0xFFFFFFFF.toInt(), "D"),
        WEATHER_PKG to IconStyle(0xFF039BE5.toInt(), 0xFFFFFFFF.toInt(), "☀"),
        GALLERY_PKG to IconStyle(0xFF3949AB.toInt(), 0xFFFFFFFF.toInt(), "P"),
    )

    private val sdkStyles = mapOf(
        "store://sdk/firebase" to IconStyle(0xFFFFA000.toInt(), 0xFFFFFFFF.toInt(), "F"),
        "store://sdk/admob" to IconStyle(0xFFEA4335.toInt(), 0xFFFFFFFF.toInt(), "A"),
        "store://sdk/appsflyer" to IconStyle(0xFF00ACC1.toInt(), 0xFFFFFFFF.toInt(), "AF"),
        "store://sdk/adjust" to IconStyle(0xFF1565C0.toInt(), 0xFFFFFFFF.toInt(), "AJ"),
        "store://sdk/bugsnag" to IconStyle(0xFF4949E4.toInt(), 0xFFFFFFFF.toInt(), "B"),
        "store://sdk/pangle" to IconStyle(0xFF006D3B.toInt(), 0xFFFFFFFF.toInt(), "P"),
    )

    private fun drawAppIcon(packageName: String): Bitmap {
        val style = appStyles[packageName] ?: IconStyle(0xFF006D3B.toInt(), 0xFFFFFFFF.toInt(), "B")
        return renderBadge(style, circular = false)
    }

    private fun drawSdkIcon(iconUrl: String): Bitmap {
        val style = sdkStyles[iconUrl] ?: IconStyle(0xFF4F6353.toInt(), 0xFFFFFFFF.toInt(), "S")
        return renderBadge(style, circular = true)
    }

    private fun renderBadge(style: IconStyle, circular: Boolean): Bitmap {
        val size = 144
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = style.bg }
        val rect = RectF(6f, 6f, size - 6f, size - 6f)
        if (circular) {
            canvas.drawOval(rect, bgPaint)
        } else {
            canvas.drawRoundRect(rect, 34f, 34f, bgPaint)
        }

        // Subtle highlight arc for depth.
        val highlight = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(32, 255, 255, 255)
        }
        val clip = Path().apply {
            if (circular) addOval(rect, Path.Direction.CW) else addRoundRect(rect, 34f, 34f, Path.Direction.CW)
        }
        canvas.save()
        canvas.clipPath(clip)
        canvas.drawCircle(size * 0.25f, size * 0.15f, size * 0.55f, highlight)
        canvas.restore()

        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = style.fg
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            textSize = if (style.glyph.length > 1) 46f else 62f
        }
        val baseline = (size / 2f) - ((textPaint.descent() + textPaint.ascent()) / 2f)
        canvas.drawText(style.glyph, size / 2f, baseline, textPaint)
        return bitmap
    }
}
