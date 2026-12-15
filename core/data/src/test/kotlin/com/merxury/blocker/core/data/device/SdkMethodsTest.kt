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

package com.merxury.blocker.core.data.device

import com.google.common.truth.Truth.assertThat
import com.merxury.blocker.core.data.repository.catalog.SdkCatalog
import com.merxury.blocker.core.model.preference.RuleServerProvider
import com.merxury.blocker.core.model.sdk.SdkCapabilityCondition
import com.merxury.blocker.core.model.sdk.SdkCapabilityKind
import com.merxury.blocker.core.model.sdk.SdkEntryPoint
import com.merxury.blocker.core.model.sdk.SdkInitSpec
import com.merxury.blocker.core.model.sdk.SdkRule
import com.merxury.blocker.core.model.sdk.SdkStartup
import com.merxury.blocker.core.model.sdk.SdkVariant
import kotlinx.coroutines.test.runTest
import org.jf.dexlib2.Opcode
import org.jf.dexlib2.immutable.ImmutableMethod
import org.jf.dexlib2.immutable.ImmutableMethodImplementation
import org.jf.dexlib2.immutable.ImmutableMethodParameter
import org.jf.dexlib2.immutable.instruction.ImmutableInstruction10x
import org.jf.dexlib2.immutable.instruction.ImmutableInstruction35c
import org.jf.dexlib2.immutable.instruction.ImmutableInstruction3rc
import org.jf.dexlib2.immutable.reference.ImmutableMethodReference
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.security.MessageDigest

class SdkMethodsTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val descriptor = "$SDK_OWNER->start()V"
    private val route = SdkInitSpec(SdkStartup.DEFERRED, "method:$descriptor")
    private val index = SdkRuleIndex(
        listOf(
            SdkRule(
                id = "example",
                name = "Example",
                category = "analytics",
                variants = mapOf("main" to SdkVariant(listOf("method:$descriptor"), listOf(route))),
            ),
        ),
    )

    private suspend fun detect(files: List<File>) = SdkCodeMatches(index, scanSdkFacts(files, index)).resolve(installedApp("sample.app").key, SdkManifest())

    @Test
    fun givenCallInBaseAndDefinitionInSplit_whenScanned_thenReportsDirectCall() = runTest {
        val base = temp.sdkApk(caller("Lapp/Main;"))
        val split = temp.sdkApk(sdkDefinition(), entry = "classes2.dex")

        val found = detect(listOf(base, split))

        assertThat(found.single().callers.single().caller).isEqualTo("Lapp/Main;->onCreate()V")
        assertThat(found.single().callers.single().target).isEqualTo(descriptor)
        assertThat(found.single().variants).containsExactly("main")
        assertThat(found.single().initialization.getValue("main").single().route).isEqualTo(SdkStartup.DEFERRED)
    }

    @Test
    fun givenOnlyReferencesOrSimilarDeclarations_whenScanned_thenNoMethodsMatch() = runTest {
        val decoys = listOf(
            caller("Lapp/Main;"),
            sdkDefinition(type = "Lexample/sdk/Placeholder;"),
            sdkDefinition(returnType = "Z"),
            sdkDefinition(parameters = listOf("I")),
            sdkDefinition(access = 1),
            sdkDefinition(access = 10),
        )
        decoys.forEach { decoy ->
            assertThat(detect(listOf(temp.sdkApk(decoy)))).isEmpty()
        }
    }

    @Test
    fun givenSdkInternalCall_whenScanned_thenOnlyDefinitionIsShown() = runTest {
        val found = detect(listOf(temp.sdkApk(sdkDefinition(), caller("Lexample/sdk/Bridge;"))))

        assertThat(found.single().rule.name).isEqualTo("Example")
        assertThat(found.single().callers).isEmpty()
        assertThat(found.single().initialization.getValue("main")).isEmpty()
    }

    @Test
    fun givenOptionalMethod_whenScanning_thenRequiresBothDeclarationAndExternalCaller() = runTest {
        val variant = SdkVariant(listOf("class:example.sdk.Init"), listOf(route))
        val rules = SdkRuleIndex(listOf(index.rules.single().copy(variants = mapOf("main" to variant))))
        val host = caller("Lapp/Main;")
        suspend fun observed(vararg methods: ImmutableMethod) = SdkCodeMatches(rules, scanSdkFacts(listOf(temp.sdkApk(*methods)), rules))
            .resolve(installedApp("sample.app").key, SdkManifest()).single().initialization.getValue("main")

        assertThat(observed(sdkDefinition())).isEmpty()
        assertThat(observed(sdkDefinition(parameters = listOf("I")), host)).isEmpty()
        assertThat(observed(sdkDefinition(), host).single().entryPoint).isEqualTo(SdkEntryPoint.StaticMethod(descriptor))
    }

    @Test
    fun givenManyRangeCalls_whenTruncated_thenKeepsTheRouteAndBoundsCallerDetails() = runTest {
        val callers = Array(129) { caller("Lapp/Caller$it;", range = true) }
        val match = detect(listOf(temp.sdkApk(sdkDefinition(), *callers))).single()

        assertThat(match.callers).hasSize(128)
        assertThat(match.callersTruncated).isTrue()
        assertThat(match.initialization.getValue("main").single().route).isEqualTo(SdkStartup.DEFERRED)
    }

    @Test
    fun givenLongCaller_whenTheCallSiteIsTruncated_thenStillRecordsTheObservedRoute() = runTest {
        val host = caller("Lapp/" + "A".repeat(2050) + ";")
        val match = detect(listOf(temp.sdkApk(sdkDefinition(), host))).single()

        assertThat(match.callers).isEmpty()
        assertThat(match.callersTruncated).isTrue()
        assertThat(match.initialization.getValue("main").single().route).isEqualTo(SdkStartup.DEFERRED)
    }

    @Test
    fun givenDuplicateDefinitionAcrossSplits_whenScanned_thenAmbiguousInputIsRejected() = runTest {
        val duplicate = temp.sdkApk(sdkDefinition())
        val result = runCatching { detect(listOf(duplicate, duplicate)) }

        assertThat(result.exceptionOrNull()).isInstanceOf(IOException::class.java)
    }

    @Test
    fun givenDamagedSplit_whenScanned_thenDoesNotReturnEarlierMatchesAsComplete() = runTest {
        val damaged = temp.newFile().apply { writeText("invalid zip") }

        val result = runCatching { detect(listOf(temp.sdkApk(sdkDefinition()), damaged)) }

        assertThat(result.exceptionOrNull()).isInstanceOf(IOException::class.java)
    }

    @Test
    fun givenTwoExternalCallersAcrossSplits_whenScanned_thenPreservesBothSites() = runTest {
        val base = temp.sdkApk(caller("Lapp/First;"))
        val split = temp.sdkApk(sdkDefinition(), caller("Lapp/Second;"), entry = "classes10.dex")

        val match = detect(listOf(base, split)).single()
        val sites = match.callers

        assertThat(sites.map { it.caller }).containsExactly("Lapp/First;->onCreate()V", "Lapp/Second;->onCreate()V").inOrder()
        assertThat(sites.map { it.apk }).containsExactly(base.name, split.name).inOrder()
        assertThat(sites.map { it.dex }).containsExactly("classes.dex", "classes10.dex").inOrder()
        assertThat(sites.map { it.target }.toSet()).containsExactly(descriptor)
    }

    @Test
    fun givenClassAndMethodConditions_whenDefinitionIsInAnotherSplit_thenJoinsFactsBeforeMatching() = runTest {
        val variant = SdkVariant(listOf("method:$descriptor", "class:example.sdk.Options"))
        val rules = SdkRuleIndex(listOf(index.rules.single().copy(variants = mapOf("v1" to variant))))
        val base = temp.sdkApk(sdkDefinition())
        val split = temp.sdkApk(sdkDefinition(type = "Lexample/sdk/Options;"))

        assertThat(SdkCodeMatches(rules, scanSdkFacts(listOf(base), rules)).resolve(installedApp("sample.app").key, SdkManifest())).isEmpty()
        assertThat(SdkCodeMatches(rules, scanSdkFacts(listOf(base, split), rules)).resolve(installedApp("sample.app").key, SdkManifest())).hasSize(1)
    }

    @Test
    fun givenBothRoutesInCatalog_whenHostRemovesStartupMetadata_thenOnlyTheStaticCallRemains() = runTest {
        val app = installedApp("host.app").key
        val rules = checkNotNull(javaClass.getResourceAsStream("/sdk/v2/rules.json")).use { SdkRuleIndex.decode(it) }
        val base = temp.sdkApk(caller("Lapp/Main;"), sdkDefinition(type = "Lexample/sdk/Auto;"))
        val split = temp.sdkApk(sdkDefinition())
        val matches = SdkCodeMatches(rules, scanSdkFacts(listOf(base, split), rules))
        val target = "initializer:example.sdk.Auto"

        val both = matches.resolve(app, SdkManifest(automatic = setOf(target))).single()
        val removed = matches.resolve(app, SdkManifest()).single()
        val unreadable = matches.resolve(app, SdkManifest(unreadable = setOf(target))).single()

        assertThat(both.initialization.getValue("standard").map { it.route }).containsExactly(SdkStartup.AUTOMATIC, SdkStartup.EXPLICIT)
        assertThat(removed.sdkId).isEqualTo(both.sdkId)
        assertThat(removed.initialization.getValue("standard").single().route).isEqualTo(SdkStartup.EXPLICIT)
        assertThat(removed.metadataReadable).isTrue()
        assertThat(unreadable.metadataReadable).isFalse()
        assertThat(unreadable.initialization).isEqualTo(removed.initialization)
    }

    @Test
    fun givenCompilerOutput_whenAddingThenWithdrawingAnUnknownSdk_thenSameApkGainsAndLosesItsEntryPoints() = runTest {
        val app = installedApp("host.app").key
        val base = temp.sdkApk(sdkDefinition(), caller("Lapp/Main;"))
        val empty = """{"rules":[]}""".encodeToByteArray()
        var body = empty
        var header = manifest(1, empty)
        val requests = mutableListOf<String>()
        fun store() = SdkCatalog(temp.root) { url, consume ->
            requests.add(url)
            val raw = if (url.endsWith("manifest.json")) header else body
            consume(raw.inputStream(), raw.size.toLong())
        }
        val catalog = store()
        suspend fun scan(source: SdkCatalog) = checkNotNull(source.current()).let { snapshot ->
            val facts = scanSdkFacts(listOf(base), snapshot.index)
            val manifest = SdkManifest(components = setOf("component:service:example.sdk.Events"))
            SdkCodeMatches(snapshot.index, facts).resolve(app, manifest, "apk", snapshot.recognitionRevision)
        }

        assertThat(catalog.refresh(RuleServerProvider.GITHUB)).isNull()
        assertThat(scan(catalog)).isEmpty()
        body = checkNotNull(javaClass.getResourceAsStream("/sdk/v2/rules.json")).use { it.readBytes() }
        header = checkNotNull(javaClass.getResourceAsStream("/sdk/v2/manifest.json")).use { it.readBytes() }
        assertThat(catalog.refresh(RuleServerProvider.GITHUB)).isNull()
        val newSdk = scan(catalog).single()
        assertThat(newSdk.sdkId).isEqualTo("example.metrics")
        assertThat(newSdk.components.single().key.id.flatten()).isEqualTo("host.app/example.sdk.Events")
        assertThat(newSdk.recognitionRevision).isNotNull()
        assertThat(newSdk.initialization.getValue("standard").single().entryPoint).isEqualTo(SdkEntryPoint.StaticMethod(descriptor))
        assertThat(newSdk.capabilities).isEmpty()
        assertThat(scan(store()).single().recognitionRevision).isNull()

        header = manifest(3, empty)
        assertThat(catalog.refresh(RuleServerProvider.GITLAB)).isNotNull()
        assertThat(scan(catalog).single().recognitionRevision).isNull()
        assertThat(scan(store()).single().sdkId).isEqualTo("example.metrics")
        body = empty
        assertThat(catalog.refresh(RuleServerProvider.GITLAB)).isNull()
        assertThat(scan(catalog)).isEmpty()
        assertThat(scan(store())).isEmpty()
        assertThat(requests.last()).startsWith("https://gitlab.com/")
    }

    @Test
    fun givenCapabilityClassesAcrossSplits_whenScanned_thenJoinsDexEvidenceWithoutAlteringOtherFields() = runTest {
        val app = installedApp("host.app").key
        val baseRule = checkNotNull(javaClass.getResourceAsStream("/sdk/v2/rules.json"))
            .use { SdkRuleIndex.decode(it) }
            .rules
            .single()
        val rules = SdkRuleIndex(
            listOf(
                baseRule.copy(
                    capabilities = listOf(
                        SdkCapabilityCondition(SdkCapabilityKind.ADS, listOf("class:example.sdk.AdBanner")),
                        SdkCapabilityCondition(
                            SdkCapabilityKind.TRACKING,
                            listOf("class:example.sdk.Tracker", "class:example.sdk.Session"),
                        ),
                    ),
                ),
            ),
        )
        val adBanner = sdkDefinition(type = "Lexample/sdk/AdBanner;", access = 1)
        val tracker = sdkDefinition(type = "Lexample/sdk/Tracker;", access = 1)
        val session = sdkDefinition(type = "Lexample/sdk/Session;", access = 1)

        // Capability classes without SDK identity never match.
        val capsOnly = temp.sdkApk(adBanner, tracker, session)
        assertThat(SdkCodeMatches(rules, scanSdkFacts(listOf(capsOnly), rules)).resolve(app, SdkManifest())).isEmpty()

        // Identity in base APK, capability classes split across base/split/classes2.dex.
        val base = temp.sdkApk(sdkDefinition(), caller("Lapp/Main;"))
        val splitAds = temp.sdkApk(adBanner, entry = "classes2.dex")
        val splitTracker = temp.sdkApk(tracker)
        val splitSession = temp.sdkApk(session, entry = "classes3.dex")

        val manifest = SdkManifest(components = setOf("component:service:example.sdk.Events"))
        suspend fun scan(vararg apks: File) = SdkCodeMatches(rules, scanSdkFacts(apks.asList(), rules)).resolve(app, manifest).single()

        val identityOnly = scan(base)
        assertThat(identityOnly.capabilities).isEmpty()

        val withAds = scan(base, splitAds)
        assertThat(withAds.capabilities).containsExactly(SdkCapabilityKind.ADS)
        assertThat(withAds.initialization).isEqualTo(identityOnly.initialization)
        assertThat(withAds.callers).isEqualTo(identityOnly.callers)
        assertThat(withAds.components).isEqualTo(identityOnly.components)
        assertThat(withAds.metadataReadable).isEqualTo(identityOnly.metadataReadable)

        // Partial tracking condition (Tracker without Session) does not match TRACKING.
        val partialTracking = scan(base, splitAds, splitTracker)
        assertThat(partialTracking.capabilities).containsExactly(SdkCapabilityKind.ADS)

        // Complete tracking condition across splits matches both ADS and TRACKING.
        val both = scan(base, splitAds, splitTracker, splitSession)
        assertThat(both.capabilities).containsExactly(SdkCapabilityKind.ADS, SdkCapabilityKind.TRACKING)

        // Duplicate capability class across splits is rejected as ambiguous.
        val ambiguous = runCatching { scanSdkFacts(listOf(base, splitAds, splitAds), rules) }
        assertThat(ambiguous.exceptionOrNull()).isInstanceOf(IOException::class.java)
    }

    @Test
    fun givenReferenceWithoutCapabilityClassDefinition_whenScanned_thenDoesNotMatchCapability() = runTest {
        val app = installedApp("host.app").key
        val rule = SdkRule(
            id = "example",
            name = "Example",
            category = "analytics",
            variants = mapOf("main" to SdkVariant(listOf("method:$descriptor"))),
            capabilities = listOf(
                SdkCapabilityCondition(SdkCapabilityKind.ADS, listOf("class:example.sdk.AdBanner")),
                SdkCapabilityCondition(SdkCapabilityKind.TRACKING, listOf("class:example.sdk.Init")),
            ),
        )
        val rules = SdkRuleIndex(listOf(rule))
        val refToAdBanner = ImmutableMethod(
            "Lapp/Main;",
            "check",
            listOf(ImmutableMethodParameter("Lexample/sdk/AdBanner;", null, null)),
            "V",
            1,
            null,
            null,
            null,
        )
        val apk = temp.sdkApk(sdkDefinition(), refToAdBanner)

        val match = SdkCodeMatches(rules, scanSdkFacts(listOf(apk), rules)).resolve(app, SdkManifest()).single()

        // Lexample/sdk/AdBanner; was only referenced, not defined; Lexample/sdk/Init; was defined as method owner & capability.
        assertThat(match.capabilities).containsExactly(SdkCapabilityKind.TRACKING)
    }

    @Test
    fun givenPublicInstanceMethods_whenCalledAcrossSplits_thenRequiresMatchingDispatch() = runTest {
        val instance = route.copy(entryPoint = "instance:$descriptor")
        val variant = SdkVariant(listOf("class:example.sdk.Init"), listOf(instance, route))
        val rules = SdkRuleIndex(listOf(index.rules.single().copy(variants = mapOf("main" to variant))))
        val virtual = temp.sdkApk(sdkDefinition(access = 1))
        val abstractClass = temp.sdkApk(sdkDefinition(access = 0x401), classAccess = 0x401)
        val contract = temp.sdkApk(sdkDefinition(access = 0x401), classAccess = 0x601)
        val static = temp.sdkApk(sdkDefinition())
        suspend fun observed(definition: File, opcode: Opcode, range: Boolean = false, callerType: String = "Lapp/Main;", parent: String = "Ljava/lang/Object;"): List<SdkEntryPoint> {
            val host = temp.sdkApk(caller(callerType, range, opcode), superclass = parent)
            val facts = scanSdkFacts(listOf(host, definition), rules)
            val match = SdkCodeMatches(rules, facts).resolve(installedApp("sample.app").key, SdkManifest()).single()
            return match.initialization.getValue("main").map { it.entryPoint }
        }

        val expected = SdkEntryPoint.InstanceMethod(descriptor)
        assertThat(observed(virtual, Opcode.INVOKE_VIRTUAL)).containsExactly(expected)
        assertThat(observed(virtual, Opcode.INVOKE_SUPER, parent = SDK_OWNER)).containsExactly(expected)
        assertThat(observed(virtual, Opcode.INVOKE_SUPER_RANGE, true, parent = SDK_OWNER)).containsExactly(expected)
        assertThat(observed(virtual, Opcode.INVOKE_SUPER)).isEmpty()
        assertThat(observed(static, Opcode.INVOKE_SUPER, parent = SDK_OWNER)).isEmpty()
        assertThat(observed(abstractClass, Opcode.INVOKE_VIRTUAL_RANGE, true)).containsExactly(expected)
        assertThat(observed(contract, Opcode.INVOKE_INTERFACE)).containsExactly(expected)
        assertThat(observed(contract, Opcode.INVOKE_INTERFACE_RANGE, true)).containsExactly(expected)
        assertThat(observed(static, Opcode.INVOKE_STATIC)).containsExactly(SdkEntryPoint.StaticMethod(descriptor))
        assertThat(observed(static, Opcode.INVOKE_VIRTUAL)).isEmpty()
        assertThat(observed(virtual, Opcode.INVOKE_STATIC)).isEmpty()
        assertThat(observed(virtual, Opcode.INVOKE_INTERFACE)).isEmpty()
        assertThat(observed(contract, Opcode.INVOKE_VIRTUAL)).isEmpty()
        assertThat(observed(virtual, Opcode.INVOKE_VIRTUAL, callerType = "Lexample/sdk/internal/Setup;")).isEmpty()
        assertThat(observed(temp.sdkApk(sdkDefinition(access = 4)), Opcode.INVOKE_VIRTUAL)).isEmpty()
    }

    private fun manifest(sequence: Int, body: ByteArray): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256").digest(body).toHexString()
        return """{"format":2,"sequence":$sequence,"size":${body.size},"sha256":"$digest"}""".encodeToByteArray()
    }

    private fun caller(
        type: String,
        range: Boolean = false,
        opcode: Opcode = if (range) Opcode.INVOKE_STATIC_RANGE else Opcode.INVOKE_STATIC,
    ): ImmutableMethod {
        val reference = ImmutableMethodReference(SDK_OWNER, "start", emptyList<String>(), "V")
        val count = if (opcode == Opcode.INVOKE_STATIC || opcode == Opcode.INVOKE_STATIC_RANGE) 0 else 1
        val invoke = if (range) {
            ImmutableInstruction3rc(opcode, 0, count, reference)
        } else {
            ImmutableInstruction35c(opcode, count, 0, 0, 0, 0, 0, reference)
        }
        val code = listOf(invoke, ImmutableInstruction10x(Opcode.RETURN_VOID))
        val body = ImmutableMethodImplementation(1, code, emptyList(), emptyList())
        return ImmutableMethod(type, "onCreate", null, "V", 1, null, null, body)
    }
}
