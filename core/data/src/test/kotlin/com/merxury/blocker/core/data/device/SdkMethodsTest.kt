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
import com.merxury.blocker.core.data.sdkhook.evaluateSdkHookEligibility
import com.merxury.blocker.core.model.sdk.SdkEntryPoint
import com.merxury.blocker.core.model.sdk.SdkHookEligibility
import com.merxury.blocker.core.model.sdk.SdkInitSpec
import com.merxury.blocker.core.model.sdk.SdkInitialization
import com.merxury.blocker.core.model.sdk.SdkMatchClause
import com.merxury.blocker.core.model.sdk.SdkRule
import com.merxury.blocker.core.model.sdk.SdkStartup
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.test.runTest
import org.jf.dexlib2.AccessFlags
import org.jf.dexlib2.Opcode
import org.jf.dexlib2.immutable.ImmutableClassDef
import org.jf.dexlib2.immutable.ImmutableMethod
import org.jf.dexlib2.immutable.ImmutableMethodImplementation
import org.jf.dexlib2.immutable.instruction.ImmutableInstruction10x
import org.jf.dexlib2.immutable.instruction.ImmutableInstruction35c
import org.jf.dexlib2.immutable.instruction.ImmutableInstruction3rc
import org.jf.dexlib2.immutable.reference.ImmutableMethodReference
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.zip.ZipFile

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
                match = listOf(SdkMatchClause(listOf("method:$descriptor"), listOf(route))),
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
        assertThat(found.single().initialization.single().route).isEqualTo(SdkStartup.DEFERRED)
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
        assertThat(found.single().initialization).isEmpty()
    }

    @Test
    fun givenOptionalMethod_whenScanning_thenRequiresBothDeclarationAndExternalCaller() = runTest {
        val clause = SdkMatchClause(listOf("class:example.sdk.Init"), listOf(route))
        val rules = SdkRuleIndex(listOf(index.rules.single().copy(match = listOf(clause))))
        val host = caller("Lapp/Main;")
        suspend fun observed(vararg methods: ImmutableMethod) = SdkCodeMatches(rules, scanSdkFacts(listOf(temp.sdkApk(*methods)), rules))
            .resolve(installedApp("sample.app").key, SdkManifest()).single().initialization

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
        assertThat(match.initialization.single().route).isEqualTo(SdkStartup.DEFERRED)
    }

    @Test
    fun givenLongCaller_whenTheCallSiteIsTruncated_thenStillRecordsTheObservedRoute() = runTest {
        val host = caller("Lapp/" + "A".repeat(2050) + ";")
        val match = detect(listOf(temp.sdkApk(sdkDefinition(), host))).single()

        assertThat(match.callers).isEmpty()
        assertThat(match.callersTruncated).isTrue()
        assertThat(match.initialization.single().route).isEqualTo(SdkStartup.DEFERRED)
    }

    @Test
    fun givenDuplicateDefinitionAcrossSplits_whenScanned_thenSkipsAmbiguousClassAndKeepsOtherSdks() = runTest {
        val otherRule = SdkRule(
            id = "example.other",
            name = "Other",
            match = listOf(SdkMatchClause(listOf("class:example.other.AdSdk"))),
        )
        val combinedIndex = SdkRuleIndex(listOf(index.rules.single(), otherRule))
        val first = temp.sdkApk(sdkDefinition(), sdkDefinition(type = "Lexample/other/AdSdk;"))
        val second = temp.sdkApk(sdkDefinition())
        val third = temp.sdkApk(sdkDefinition())

        val facts = scanSdkFacts(listOf(first, second, third), combinedIndex)
        val matches = SdkCodeMatches(combinedIndex, facts).resolve(installedApp("sample.app").key, SdkManifest())

        assertThat(matches.map { it.sdkId }).containsExactly("example.other")
        assertThat(facts.present).doesNotContain("class:example.sdk.Init")
        assertThat(facts.methods).isEmpty()
    }

    @Test
    fun givenDuplicateClassContainingCallToAnotherSdk_whenScanned_thenDropsCallersFromBothDefinitions() = runTest {
        val dupRule = SdkRule(
            id = "example.dup",
            name = "Dup",
            match = listOf(SdkMatchClause(listOf("class:example.dup.Bridge"))),
        )
        val combinedIndex = SdkRuleIndex(listOf(index.rules.single(), dupRule))
        // Case 1: only the duplicate (second) definition calls the target SDK.
        val firstNoCall = temp.sdkApk(sdkDefinition(), sdkDefinition(type = "Lexample/dup/Bridge;"))
        val secondWithCall = temp.sdkApk(caller("Lexample/dup/Bridge;"))
        val secondCallMatches = SdkCodeMatches(combinedIndex, scanSdkFacts(listOf(firstNoCall, secondWithCall), combinedIndex))
            .resolve(installedApp("sample.app").key, SdkManifest())
        assertThat(secondCallMatches.map { it.sdkId }).containsExactly("example")
        assertThat(secondCallMatches.single().callers).isEmpty()
        assertThat(secondCallMatches.single().initialization).isEmpty()

        // Case 2: only the first definition calls the target SDK, then a duplicate appears later.
        val firstWithCall = temp.sdkApk(sdkDefinition(), caller("Lexample/dup/Bridge;"))
        val secondNoCall = temp.sdkApk(sdkDefinition(type = "Lexample/dup/Bridge;"))
        val firstCallMatches = SdkCodeMatches(combinedIndex, scanSdkFacts(listOf(firstWithCall, secondNoCall), combinedIndex))
            .resolve(installedApp("sample.app").key, SdkManifest())
        assertThat(firstCallMatches.map { it.sdkId }).containsExactly("example")
        assertThat(firstCallMatches.single().callers).isEmpty()
        assertThat(firstCallMatches.single().initialization).isEmpty()
    }

    @Test
    fun givenManyDuplicateCallersCrossingTruncationOverflow_whenScanned_thenDoesNotFabricateStartupEvidence() = runTest {
        val dupCallers = Array(260) { i -> caller("Lapp/DupCaller$i;") }
        val first = temp.sdkApk(sdkDefinition(), *dupCallers)
        val second = temp.sdkApk(*dupCallers)

        val match = detect(listOf(first, second)).single()

        assertThat(match.callers).isEmpty()
        assertThat(match.callersTruncated).isFalse()
        assertThat(match.initialization).isEmpty()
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
        val clause = SdkMatchClause(listOf("method:$descriptor", "class:example.sdk.Options"))
        val rules = SdkRuleIndex(listOf(index.rules.single().copy(match = listOf(clause))))
        val base = temp.sdkApk(sdkDefinition())
        val split = temp.sdkApk(sdkDefinition(type = "Lexample/sdk/Options;"))

        assertThat(SdkCodeMatches(rules, scanSdkFacts(listOf(base), rules)).resolve(installedApp("sample.app").key, SdkManifest())).isEmpty()
        assertThat(SdkCodeMatches(rules, scanSdkFacts(listOf(base, split), rules)).resolve(installedApp("sample.app").key, SdkManifest())).hasSize(1)
    }

    @Test
    fun givenBothRoutesInCatalog_whenHostRemovesStartupMetadata_thenOnlyTheStaticCallRemains() = runTest {
        val app = installedApp("host.app").key
        val target = "initializer:example.sdk.Auto"
        val rules = SdkRuleIndex(
            listOf(
                SdkRule(
                    id = "rule-10",
                    ruleId = 10,
                    match = listOf(
                        SdkMatchClause(
                            allOf = listOf("class:example.sdk.Init"),
                            initialization = listOf(
                                SdkInitSpec(SdkStartup.AUTOMATIC, target),
                                SdkInitSpec(SdkStartup.EXPLICIT, "method:$descriptor"),
                            ),
                        ),
                    ),
                    components = listOf("component:service:example.sdk.Events"),
                ),
            ),
        )
        val base = temp.sdkApk(caller("Lapp/Main;"), sdkDefinition(type = "Lexample/sdk/Auto;"))
        val split = temp.sdkApk(sdkDefinition())
        val matches = SdkCodeMatches(rules, scanSdkFacts(listOf(base, split), rules))

        val both = matches.resolve(app, SdkManifest(automatic = setOf(target))).single()
        val removed = matches.resolve(app, SdkManifest()).single()
        val unreadable = matches.resolve(app, SdkManifest(unreadable = setOf(target))).single()

        assertThat(both.initialization.map { it.route }).containsExactly(SdkStartup.AUTOMATIC, SdkStartup.EXPLICIT)
        assertThat(removed.sdkId).isEqualTo(both.sdkId)
        assertThat(removed.initialization.single().route).isEqualTo(SdkStartup.EXPLICIT)
        assertThat(removed.metadataReadable).isTrue()
        assertThat(removed.startupMetadataReadable).isTrue()
        // Unreadable startup metadata must not hide component controls; only startup readability drops.
        assertThat(unreadable.metadataReadable).isTrue()
        assertThat(unreadable.startupMetadataReadable).isFalse()
        assertThat(unreadable.initialization).isEqualTo(removed.initialization)
    }

    @Test
    fun givenPublicInstanceMethods_whenCalledAcrossSplits_thenRequiresMatchingDispatch() = runTest {
        val instance = route.copy(entryPoint = "instance:$descriptor")
        val clause = SdkMatchClause(listOf("class:example.sdk.Init"), listOf(instance, route))
        val rules = SdkRuleIndex(listOf(index.rules.single().copy(match = listOf(clause))))
        val virtual = temp.sdkApk(sdkDefinition(access = 1))
        val abstractClass = temp.sdkApk(sdkDefinition(access = 0x401), classAccess = 0x401)
        val contract = temp.sdkApk(sdkDefinition(access = 0x401), classAccess = 0x601)
        val static = temp.sdkApk(sdkDefinition())
        suspend fun observed(
            definition: File,
            opcode: Opcode,
            range: Boolean = false,
            callerType: String = "Lapp/Main;",
            parent: String = "Ljava/lang/Object;",
        ): List<SdkEntryPoint> {
            val host = temp.sdkApk(caller(callerType, range, opcode), superclass = parent)
            val facts = scanSdkFacts(listOf(host, definition), rules)
            val match = SdkCodeMatches(rules, facts).resolve(installedApp("sample.app").key, SdkManifest()).single()
            return match.initialization.map { it.entryPoint }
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

    @Test
    fun givenMethodModifiers_whenScanned_thenConcreteMatchesPhase4HookContract() = runTest {
        val instance = route.copy(entryPoint = "instance:$descriptor")
        val clause = SdkMatchClause(listOf("class:example.sdk.Init"), listOf(instance, route))
        val rules = SdkRuleIndex(listOf(index.rules.single().copy(match = listOf(clause))))

        suspend fun concreteFlag(definition: File, opcode: Opcode): Boolean {
            val host = temp.sdkApk(caller("Lapp/Main;", false, opcode))
            val facts = scanSdkFacts(listOf(host, definition), rules)
            val match = SdkCodeMatches(rules, facts).resolve(installedApp("sample.app").key, SdkManifest()).single()
            return match.initialization.single().concrete
        }

        // Static concrete public method -> concrete = true
        assertThat(concreteFlag(temp.sdkApk(sdkDefinition(access = 0x0009)), Opcode.INVOKE_STATIC)).isTrue()
        // Open (non-final) concrete virtual method on non-final class -> concrete = true
        assertThat(concreteFlag(temp.sdkApk(sdkDefinition(access = 0x0001)), Opcode.INVOKE_VIRTUAL)).isTrue()
        // Final instance method on non-final class -> concrete = true
        assertThat(concreteFlag(temp.sdkApk(sdkDefinition(access = 0x0011)), Opcode.INVOKE_VIRTUAL)).isTrue()
        // Instance method on final class -> concrete = true
        assertThat(concreteFlag(temp.sdkApk(sdkDefinition(access = 0x0001), classAccess = 0x0011), Opcode.INVOKE_VIRTUAL)).isTrue()
        // Abstract method on abstract class -> concrete = false
        assertThat(concreteFlag(temp.sdkApk(sdkDefinition(access = 0x0401), classAccess = 0x0401), Opcode.INVOKE_VIRTUAL)).isFalse()
        // Interface method -> concrete = false
        assertThat(concreteFlag(temp.sdkApk(sdkDefinition(access = 0x0401), classAccess = 0x0601), Opcode.INVOKE_INTERFACE)).isFalse()
    }

    @Test
    fun givenProviderAncestry_whenScanned_thenRequiresContentProviderSuperclass() = runTest {
        val providerFact = "component:provider:example.sdk.AdsProvider"
        val rules = SdkRuleIndex(
            listOf(
                SdkRule(
                    id = "rule-99",
                    ruleId = 99,
                    match = listOf(
                        SdkMatchClause(
                            allOf = listOf("class:example.sdk.AdsProvider"),
                            initialization = listOf(SdkInitSpec(SdkStartup.AUTOMATIC, providerFact)),
                        ),
                    ),
                ),
            ),
        )
        val onCreate = ImmutableMethod("Lexample/sdk/AdsProvider;", "onCreate", null, "Z", 1, null, null, null)
        val realProviderApk = temp.sdkApk(onCreate, superclass = "Landroid/content/ContentProvider;")
        val fakeProviderApk = temp.sdkApk(onCreate, superclass = "Lexample/other/BaseThing;")

        val realMatch = SdkCodeMatches(rules, scanSdkFacts(listOf(realProviderApk), rules))
            .resolve(installedApp("sample.app").key, SdkManifest(automatic = setOf(providerFact)))
            .single()
        val fakeMatch = SdkCodeMatches(rules, scanSdkFacts(listOf(fakeProviderApk), rules))
            .resolve(installedApp("sample.app").key, SdkManifest(automatic = setOf(providerFact)))
            .single()

        assertThat(realMatch.initialization.single().concrete).isTrue()
        assertThat(fakeMatch.initialization.single().concrete).isFalse()
    }

    @Test
    fun givenSdkInitMethodWithoutExternalCaller_whenScanned_thenPopulatesDefinedInitialization() = runTest {
        val definition = temp.sdkApk(sdkDefinition(access = 0x0009))
        val facts = scanSdkFacts(listOf(definition), index)
        val match = SdkCodeMatches(index, facts).resolve(installedApp("sample.app").key, SdkManifest()).single()

        assertThat(match.initialization).isEmpty()
        assertThat(match.definedInitialization).containsExactly(
            SdkInitialization(
                route = SdkStartup.DEFERRED,
                entryPoint = SdkEntryPoint.StaticMethod(descriptor),
                concrete = true,
            ),
        )
    }

    @Test
    fun givenNonIndexedDuplicateCallerOnlySecondCalls_whenScanned_thenDropsRetrospectiveDuplicate() = runTest {
        val firstNoCall = temp.sdkClassApk(
            emptyClass("Lapp/UnindexedHelper;"),
        )
        val secondWithCall = temp.sdkApk(
            sdkDefinition(),
            caller("Lapp/UnindexedHelper;"),
            entry = "classes2.dex",
        )

        val match = detect(listOf(firstNoCall, secondWithCall)).single()

        assertThat(match.callers).isEmpty()
        assertThat(match.callersTruncated).isFalse()
        assertThat(match.initialization).isEmpty()
    }

    @Test
    fun givenNonIndexedDuplicateCallerOnlyFirstCalls_whenScanned_thenDropsForwardDuplicateInSinglePass() = runTest {
        val firstWithCall = temp.sdkApk(sdkDefinition(), caller("Lapp/UnindexedHelper;"))
        val secondNoCall = temp.sdkClassApk(emptyClass("Lapp/UnindexedHelper;"), entry = "classes2.dex")
        var dexOpens = 0

        val facts = scanSdkFactsWithOptions(
            apks = listOf(firstWithCall, secondNoCall),
            index = index,
            options = SdkScanOptions(onDexOpen = { _, _, _ -> dexOpens++ }),
        )
        val match = SdkCodeMatches(index, facts).resolve(installedApp("sample.app").key, SdkManifest()).single()

        assertThat(dexOpens).isEqualTo(2)
        assertThat(match.callers).isEmpty()
        assertThat(match.callersTruncated).isFalse()
        assertThat(match.initialization).isEmpty()
    }

    @Test
    fun givenDuplicateLongCallerWithNoDisplayedSites_whenScanned_thenStripsTruncatedEvidence() = runTest {
        val longType = "Lapp/" + "L".repeat(2050) + ";"
        val firstWithCall = temp.sdkApk(sdkDefinition(), caller(longType))
        val secondNoCall = temp.sdkClassApk(emptyClass(longType), entry = "classes2.dex")
        val forwardMatch = detect(listOf(firstWithCall, secondNoCall)).single()

        assertThat(forwardMatch.callers).isEmpty()
        assertThat(forwardMatch.callersTruncated).isFalse()
        assertThat(forwardMatch.initialization).isEmpty()

        val retroFirstNoCall = temp.sdkClassApk(emptyClass(longType))
        val retroSecondWithCall = temp.sdkApk(sdkDefinition(), caller(longType), entry = "classes2.dex")
        val retroMatch = detect(listOf(retroFirstNoCall, retroSecondWithCall)).single()

        assertThat(retroMatch.callers).isEmpty()
        assertThat(retroMatch.callersTruncated).isFalse()
        assertThat(retroMatch.initialization).isEmpty()
    }

    @Test
    fun givenMixedUniqueAndDuplicateCallersAfterTruncationOverflow_whenScanned_thenRetainsUniqueEvidence() = runTest {
        // DexPool sorts class_defs lexicographically, so name prefixes control visit order:
        // A_* fills displayed callers (128), B_UniqueWitness enters truncatedSources.witnesses,
        // and C_* fills remaining witnesses and triggers truncation overflow.
        val dupDisplayed = Array(128) { i -> caller("Lapp/A_DupDisplayed${i.toString().padStart(3, '0')};") }
        val uniqueTruncated = caller("Lapp/B_UniqueWitness;")
        val dupTruncated = Array(150) { i -> caller("Lapp/C_DupTruncated${i.toString().padStart(3, '0')};") }
        val first = temp.sdkApk(sdkDefinition(), *dupDisplayed, uniqueTruncated, *dupTruncated)
        val second = temp.sdkApk(*dupDisplayed, *dupTruncated, entry = "classes2.dex")

        val match = detect(listOf(first, second)).single()

        assertThat(match.callers).isEmpty()
        assertThat(match.callersTruncated).isTrue()
        assertThat(match.initialization.single().route).isEqualTo(SdkStartup.DEFERRED)
    }

    @Test
    fun givenTruncatedWitnessesExceedingByteBudget_whenAllRetainedWitnessesAreDuplicate_thenDoesNotFabricateEvidence() = runTest {
        val dupLongA = "Lapp/" + "A".repeat(2060) + ";"
        val dupLongB = "Lapp/" + "B".repeat(2060) + ";"
        val first = temp.sdkApk(sdkDefinition(), caller(dupLongA), caller(dupLongB))
        val second = temp.sdkClassApk(emptyClass(dupLongA), emptyClass(dupLongB), entry = "classes2.dex")

        val facts = scanSdkFactsWithOptions(
            apks = listOf(first, second),
            index = index,
            options = SdkScanOptions(maxTruncatedSourceBytes = 5_000L),
        )
        val match = SdkCodeMatches(index, facts).resolve(installedApp("sample.app").key, SdkManifest()).single()

        assertThat(match.callers).isEmpty()
        assertThat(match.callersTruncated).isFalse()
        assertThat(match.initialization).isEmpty()
    }

    @Test
    fun givenMultiHopContentProviderAncestry_whenScannedInBothSplitOrders_thenMarksProviderConcrete() = runTest {
        val (rules, providerFact) = providerRules()
        val provider = temp.sdkClassApk(providerClass("Lexample/sdk/AdsProvider;", "Lexample/sdk/BaseProvider;"))
        val base1 = temp.sdkClassApk(emptyClass("Lexample/sdk/BaseProvider;", "Lexample/sdk/RootProvider;", AccessFlags.ABSTRACT.value))
        val base2 = temp.sdkClassApk(emptyClass("Lexample/sdk/RootProvider;", "Landroid/content/ContentProvider;", AccessFlags.PUBLIC.value))

        var forwardOpens = 0
        val forwardFacts = scanSdkFactsWithOptions(
            apks = listOf(provider, base1, base2),
            index = rules,
            options = SdkScanOptions(onDexOpen = { _, _, _ -> forwardOpens++ }),
        )
        val forwardMatch = SdkCodeMatches(rules, forwardFacts)
            .resolve(installedApp("sample.app").key, SdkManifest(automatic = setOf(providerFact)))
            .single()
        assertThat(forwardOpens).isEqualTo(3)
        assertThat(forwardMatch.initialization.single().concrete).isTrue()

        val reverseFacts = scanSdkFacts(listOf(base2, base1, provider), rules)
        val reverseMatch = SdkCodeMatches(rules, reverseFacts)
            .resolve(installedApp("sample.app").key, SdkManifest(automatic = setOf(providerFact)))
            .single()
        assertThat(reverseMatch.initialization.single().concrete).isTrue()
    }

    @Test
    fun givenDuplicateIntermediateProviderAncestor_whenScannedInAnySplitOrder_thenInvalidatesConcreteFlagOnly() = runTest {
        val (rules, providerFact) = providerRules()
        val provider = temp.sdkClassApk(providerClass("Lexample/sdk/AdsProvider;", "Lexample/sdk/BaseProvider;"))
        val validBase = temp.sdkClassApk(emptyClass("Lexample/sdk/BaseProvider;", "Landroid/content/ContentProvider;"))
        val fakeBase = temp.sdkClassApk(emptyClass("Lexample/sdk/BaseProvider;", "Ljava/lang/Object;"))

        val orders = listOf(
            listOf(validBase, fakeBase, provider),
            listOf(provider, validBase, fakeBase),
            listOf(validBase, provider, fakeBase),
        )
        for (apks in orders) {
            val match = SdkCodeMatches(rules, scanSdkFacts(apks, rules))
                .resolve(installedApp("sample.app").key, SdkManifest(automatic = setOf(providerFact)))
                .single()
            assertThat(match.sdkId).isEqualTo("rule-99")
            assertThat(match.initialization.single().entryPoint).isEqualTo(SdkEntryPoint.Provider("example.sdk.AdsProvider"))
            assertThat(match.initialization.single().concrete).isFalse()
        }
    }

    @Test
    fun givenInvalidProviderAncestryChains_whenScanned_thenRejectsConcreteAndPreservesIdentity() = runTest {
        val (rules, providerFact) = providerRules()
        suspend fun resolveConcrete(apks: List<File>): Boolean {
            val match = SdkCodeMatches(rules, scanSdkFacts(apks, rules))
                .resolve(installedApp("sample.app").key, SdkManifest(automatic = setOf(providerFact)))
                .single()
            assertThat(match.sdkId).isEqualTo("rule-99")
            assertThat(match.initialization.single().entryPoint).isEqualTo(SdkEntryPoint.Provider("example.sdk.AdsProvider"))
            return match.initialization.single().concrete
        }

        // Cyclic ancestry: Provider -> CycleA -> CycleB -> CycleA
        val cyclicApk = temp.sdkClassApk(
            providerClass("Lexample/sdk/AdsProvider;", "Lexample/sdk/CycleA;"),
            emptyClass("Lexample/sdk/CycleA;", "Lexample/sdk/CycleB;"),
            emptyClass("Lexample/sdk/CycleB;", "Lexample/sdk/CycleA;"),
        )
        assertThat(resolveConcrete(listOf(cyclicApk))).isFalse()

        // Missing intermediate ancestor
        val missingApk = temp.sdkClassApk(
            providerClass("Lexample/sdk/AdsProvider;", "Lexample/sdk/MissingBase;"),
        )
        assertThat(resolveConcrete(listOf(missingApk))).isFalse()

        // Interface ancestor
        val interfaceFlags = AccessFlags.PUBLIC.value or AccessFlags.INTERFACE.value or AccessFlags.ABSTRACT.value
        val interfaceApk = temp.sdkClassApk(
            providerClass("Lexample/sdk/AdsProvider;", "Lexample/sdk/BaseInterface;"),
            emptyClass("Lexample/sdk/BaseInterface;", "Landroid/content/ContentProvider;", interfaceFlags),
        )
        assertThat(resolveConcrete(listOf(interfaceApk))).isFalse()

        // Exact depth boundary: 31 intermediate classes (32 hops) is accepted; 32 intermediates (33 hops) is rejected.
        fun chainApk(intermediates: Int): File {
            val classes = mutableListOf<ImmutableClassDef>()
            classes.add(providerClass("Lexample/sdk/AdsProvider;", "Lexample/sdk/Hop1;"))
            for (i in 1..intermediates) {
                val parent = if (i == intermediates) "Landroid/content/ContentProvider;" else "Lexample/sdk/Hop${i + 1};"
                classes.add(emptyClass("Lexample/sdk/Hop$i;", parent))
            }
            return temp.sdkClassApk(*classes.toTypedArray())
        }
        assertThat(resolveConcrete(listOf(chainApk(31)))).isTrue()
        assertThat(resolveConcrete(listOf(chainApk(32)))).isFalse()
    }

    @Test
    fun givenTinyBloomFilterForcingCollisionsAndSaturation_whenScanned_thenResultsRemainExact() = runTest {
        val (providerRuleSet, providerFact) = providerRules()
        val combinedIndex = SdkRuleIndex(listOf(index.rules.single(), providerRuleSet.rules.single()))
        val noise = Array(40) { i -> emptyClass("Lapp/Noise$i;") }
        val first = temp.sdkClassApk(
            *noise,
            emptyClass("Lapp/DupCaller;"),
            emptyClass("Lexample/sdk/BaseProvider;", "Landroid/content/ContentProvider;"),
        )
        val second = temp.sdkClassApk(
            ImmutableClassDef(SDK_OWNER, AccessFlags.PUBLIC.value, "Ljava/lang/Object;", null, null, null, null, listOf(sdkDefinition())),
            ImmutableClassDef("Lapp/UniqueCaller;", AccessFlags.PUBLIC.value, "Ljava/lang/Object;", null, null, null, null, listOf(caller("Lapp/UniqueCaller;"))),
            ImmutableClassDef("Lapp/DupCaller;", AccessFlags.PUBLIC.value, "Ljava/lang/Object;", null, null, null, null, listOf(caller("Lapp/DupCaller;"))),
            providerClass("Lexample/sdk/AdsProvider;", "Lexample/sdk/BaseProvider;"),
            entry = "classes2.dex",
        )

        val facts = scanSdkFactsWithOptions(
            apks = listOf(first, second),
            index = combinedIndex,
            options = SdkScanOptions(bloomFilterBits = 64),
        )
        val matches = SdkCodeMatches(combinedIndex, facts)
            .resolve(installedApp("sample.app").key, SdkManifest(automatic = setOf(providerFact)))

        val methodMatch = matches.single { it.sdkId == "example" }
        assertThat(methodMatch.callers.map { it.caller }).containsExactly("Lapp/UniqueCaller;->onCreate()V")
        assertThat(methodMatch.initialization.single().route).isEqualTo(SdkStartup.DEFERRED)

        val providerMatch = matches.single { it.sdkId == "rule-99" }
        assertThat(providerMatch.initialization.single().concrete).isTrue()
    }

    @Test
    fun givenOver200kSyntheticClasses_whenScanned_thenCompletesWithoutClassLimitError() = runTest {
        val classesPerDex = 52_000
        val dexMap = linkedMapOf<String, List<ImmutableClassDef>>()
        for (dexIndex in 1..4) {
            val entryName = if (dexIndex == 1) "classes.dex" else "classes$dexIndex.dex"
            val list = ArrayList<ImmutableClassDef>(classesPerDex + 2)
            for (i in 0 until classesPerDex) {
                list.add(emptyClass("Lp$dexIndex/C$i;"))
            }
            if (dexIndex == 1) {
                list.add(
                    ImmutableClassDef(
                        SDK_OWNER,
                        AccessFlags.PUBLIC.value,
                        "Ljava/lang/Object;",
                        null,
                        null,
                        null,
                        null,
                        listOf(sdkDefinition()),
                    ),
                )
            }
            if (dexIndex == 4) {
                list.add(
                    ImmutableClassDef(
                        "Lapp/HighCountCaller;",
                        AccessFlags.PUBLIC.value,
                        "Ljava/lang/Object;",
                        null,
                        null,
                        null,
                        null,
                        listOf(caller("Lapp/HighCountCaller;")),
                    ),
                )
            }
            dexMap[entryName] = list
        }
        val hugeApk = temp.multiDexApk(dexMap)

        val facts = scanSdkFactsWithOptions(
            apks = listOf(hugeApk),
            index = index,
            options = SdkScanOptions(bloomFilterBits = 1 shl 16),
        )
        val match = SdkCodeMatches(index, facts).resolve(installedApp("sample.app").key, SdkManifest()).single()

        assertThat(match.callers.map { it.caller }).containsExactly("Lapp/HighCountCaller;->onCreate()V")
        assertThat(match.initialization.single().route).isEqualTo(SdkStartup.DEFERRED)
    }

    @Test
    fun givenUniqueCallersAndDirectProviders_whenScanned_thenOpensEachDexOnlyOnce() = runTest {
        val (providerRuleSet, providerFact) = providerRules()
        val combinedIndex = SdkRuleIndex(listOf(index.rules.single(), providerRuleSet.rules.single()))
        val base = temp.sdkClassApk(
            ImmutableClassDef("Lapp/Main;", AccessFlags.PUBLIC.value, "Ljava/lang/Object;", null, null, null, null, listOf(caller("Lapp/Main;"))),
            providerClass("Lexample/sdk/AdsProvider;", "Landroid/content/ContentProvider;"),
        )
        val split = temp.sdkApk(sdkDefinition(), entry = "classes2.dex")
        val nonSdkSplit = temp.sdkClassApk(emptyClass("Lapp/Unrelated;"), entry = "classes3.dex")

        val fullOpens = mutableListOf<Pair<Int, String>>()
        val fullFacts = scanSdkFactsWithOptions(
            apks = listOf(base, split, nonSdkSplit),
            index = combinedIndex,
            includeCallers = true,
            options = SdkScanOptions(onDexOpen = { pass, _, entry -> fullOpens.add(pass to entry) }),
        )
        assertThat(fullOpens).containsExactly(0 to "classes.dex", 0 to "classes2.dex", 0 to "classes3.dex").inOrder()
        val fullMatches = SdkCodeMatches(combinedIndex, fullFacts)
            .resolve(installedApp("sample.app").key, SdkManifest(automatic = setOf(providerFact)))
        assertThat(fullMatches.single { it.sdkId == "example" }.callers.map { it.caller })
            .containsExactly("Lapp/Main;->onCreate()V")
        assertThat(fullMatches.single { it.sdkId == "rule-99" }.initialization.single().concrete).isTrue()

        val lightOpens = mutableListOf<Pair<Int, String>>()
        val lightFacts = scanSdkFactsWithOptions(
            apks = listOf(base, split, nonSdkSplit),
            index = combinedIndex,
            includeCallers = false,
            options = SdkScanOptions(onDexOpen = { pass, _, entry -> lightOpens.add(pass to entry) }),
        )
        assertThat(lightOpens).containsExactly(0 to "classes.dex", 0 to "classes2.dex", 0 to "classes3.dex").inOrder()
        assertThat(lightFacts.callers).isEmpty()
        assertThat(lightFacts.hookableSignals).doesNotContain(providerFact)
    }

    @Test
    fun givenDamagedApkDuringVerificationPass_whenScanned_thenFailsClosedWithIoException() = runTest {
        val first = temp.sdkClassApk(emptyClass("Lapp/DupCaller;"))
        val second = temp.sdkApk(sdkDefinition(), caller("Lapp/DupCaller;"), entry = "classes2.dex")

        val result = runCatching {
            scanSdkFactsWithOptions(
                apks = listOf(first, second),
                index = index,
                options = SdkScanOptions(
                    onDexOpen = { pass, apk, _ ->
                        if (pass == 0 && apk == second) {
                            second.writeText("corrupted before verification pass")
                        }
                    },
                ),
            )
        }

        assertThat(result.exceptionOrNull()).isInstanceOf(IOException::class.java)
    }

    @Test
    fun givenCancelledCoroutineDuringVerificationPass_whenScanned_thenPropagatesCancellation() = runTest {
        val first = temp.sdkClassApk(emptyClass("Lapp/DupCaller;"))
        val second = temp.sdkApk(sdkDefinition(), caller("Lapp/DupCaller;"), entry = "classes2.dex")

        val result = runCatching {
            coroutineScope {
                scanSdkFactsWithOptions(
                    apks = listOf(first, second),
                    index = index,
                    options = SdkScanOptions(
                        onDexOpen = { pass, _, _ ->
                            if (pass == 1) {
                                cancel("cancelled during verification")
                            }
                        },
                    ),
                )
            }
        }

        assertThat(result.exceptionOrNull()).isInstanceOf(CancellationException::class.java)
    }

    @Test
    fun givenTightVerificationBudgetOnReverseMultiHopProvider_whenScanned_thenFailsClosedOnAncestryWithoutErasingIdentity() = runTest {
        val (rules, providerFact) = providerRules()
        val base2 = temp.sdkClassApk(emptyClass("Lexample/sdk/RootProvider;", "Landroid/content/ContentProvider;"))
        val base1 = temp.sdkClassApk(emptyClass("Lexample/sdk/BaseProvider;", "Lexample/sdk/RootProvider;"))
        val provider = temp.sdkClassApk(providerClass("Lexample/sdk/AdsProvider;", "Lexample/sdk/BaseProvider;"))
        val apks = listOf(base2, base1, provider)
        val onePassDexBytes = apks.sumOf { apk ->
            ZipFile(apk).use { zip -> zip.entries().asSequence().sumOf { it.size } }
        }

        // Budget allows Pass 2 round 1 to resolve BaseProvider, but stops before round 2 can resolve RootProvider.
        var pass1Count = 0
        var maxVerificationRound = 0
        val facts = scanSdkFactsWithOptions(
            apks = apks,
            index = rules,
            options = SdkScanOptions(
                maxVerificationBytes = onePassDexBytes,
                onDexOpen = { pass, _, _ ->
                    if (pass == 0) pass1Count++ else maxVerificationRound = maxOf(maxVerificationRound, pass)
                },
            ),
        )
        val match = SdkCodeMatches(rules, facts)
            .resolve(installedApp("sample.app").key, SdkManifest(automatic = setOf(providerFact)))
            .single()

        assertThat(pass1Count).isEqualTo(3)
        assertThat(maxVerificationRound).isEqualTo(1)
        assertThat(match.sdkId).isEqualTo("rule-99")
        assertThat(match.initialization.single().entryPoint).isEqualTo(SdkEntryPoint.Provider("example.sdk.AdsProvider"))
        assertThat(match.initialization.single().concrete).isFalse()
        assertThat(match.startupMetadataReadable).isFalse()
        assertThat(evaluateSdkHookEligibility(match)).isEqualTo(SdkHookEligibility.MetadataIncomplete)
    }

    @Test
    fun givenTwoTargetsCompetingForWitnessBudget_whenScannedInBothOrders_thenNeverFalselyMarksHookSupported() = runTest {
        val concreteDesc = "$SDK_OWNER->start()V"
        val nativeDesc = "$SDK_OWNER->nativeStart()V"
        val rules = SdkRuleIndex(
            listOf(
                SdkRule(
                    id = "dual",
                    name = "Dual",
                    match = listOf(
                        SdkMatchClause(
                            allOf = listOf("class:example.sdk.Init"),
                            initialization = listOf(
                                SdkInitSpec(SdkStartup.DEFERRED, "method:$concreteDesc"),
                                SdkInitSpec(SdkStartup.DEFERRED, "method:$nativeDesc"),
                            ),
                        ),
                    ),
                ),
            ),
        )
        val sdkClass = ImmutableClassDef(
            SDK_OWNER,
            AccessFlags.PUBLIC.value,
            "Ljava/lang/Object;",
            null,
            null,
            null,
            null,
            listOf(
                sdkDefinition(),
                ImmutableMethod(
                    SDK_OWNER,
                    "nativeStart",
                    null,
                    "V",
                    AccessFlags.PUBLIC.value or AccessFlags.STATIC.value or AccessFlags.NATIVE.value,
                    null,
                    null,
                    null,
                ),
            ),
        )
        val concreteCallers = Array(128) { i ->
            val name = "Lapp/C${i.toString().padStart(3, '0')}_" + "X".repeat(4050) + ";"
            ImmutableClassDef(name, AccessFlags.PUBLIC.value, "Ljava/lang/Object;", null, null, null, null, listOf(caller(name)))
        }
        val nativeCallerName = "Lapp/Native_" + "Y".repeat(2050) + ";"
        val nativeCaller = ImmutableClassDef(
            nativeCallerName,
            AccessFlags.PUBLIC.value,
            "Ljava/lang/Object;",
            null,
            null,
            null,
            null,
            listOf(caller(nativeCallerName, targetMethod = "nativeStart")),
        )
        val sdkApk = temp.sdkClassApk(sdkClass)
        val concreteApk = temp.sdkClassApk(*concreteCallers, entry = "classes2.dex")
        val nativeApk = temp.sdkClassApk(nativeCaller, entry = "classes3.dex")

        // Under default production limits, per-target witness cap prevents target 1 from starving target 2.
        for (order in listOf(listOf(sdkApk, concreteApk, nativeApk), listOf(sdkApk, nativeApk, concreteApk))) {
            val match = SdkCodeMatches(rules, scanSdkFacts(order, rules))
                .resolve(installedApp("sample.app").key, SdkManifest())
                .single()
            assertThat(match.initialization).hasSize(2)
            assertThat(evaluateSdkHookEligibility(match)).isEqualTo(SdkHookEligibility.Unsupported)
        }

        // Even when global witness budget is completely exhausted before target 2, eligibility fails closed to MetadataIncomplete.
        val tightFacts = scanSdkFactsWithOptions(
            apks = listOf(sdkApk, concreteApk, nativeApk),
            index = rules,
            options = SdkScanOptions(maxTruncatedSourceBytes = 10_000L),
        )
        val tightMatch = SdkCodeMatches(rules, tightFacts)
            .resolve(installedApp("sample.app").key, SdkManifest())
            .single()
        assertThat(tightMatch.startupMetadataReadable).isFalse()
        assertThat(evaluateSdkHookEligibility(tightMatch)).isEqualTo(SdkHookEligibility.MetadataIncomplete)
    }

    @Test
    fun given256DuplicateCallersBeforeUniqueCaller_whenScanned_thenPreservesUniqueCallerAndRoute() = runTest {
        val dupNames = Array(256) { i -> "Lapp/Dup${i.toString().padStart(3, '0')};" }
        val noCalls = dupNames.map { emptyClass(it) }.toTypedArray()
        val dupCalls = dupNames.map { caller(it) }.toTypedArray()

        // Retrospective duplicates (no-call -> 256 callers -> unique caller)
        val dexA = temp.sdkClassApk(*noCalls)
        val dexB = temp.sdkApk(*dupCalls, entry = "classes2.dex")
        val dexC = temp.sdkApk(sdkDefinition(), caller("Lapp/UniqueCaller;"), entry = "classes3.dex")
        val retroMatch = detect(listOf(dexA, dexB, dexC)).single()
        assertThat(retroMatch.callers.map { it.caller }).containsExactly("Lapp/UniqueCaller;->onCreate()V")
        assertThat(retroMatch.initialization.single().route).isEqualTo(SdkStartup.DEFERRED)

        // Known duplicates before unique caller (256 callers -> 256 duplicates -> unique caller)
        val forwardMatch = detect(listOf(dexB, dexA, dexC)).single()
        assertThat(forwardMatch.callers.map { it.caller }).containsExactly("Lapp/UniqueCaller;->onCreate()V")
        assertThat(forwardMatch.initialization.single().route).isEqualTo(SdkStartup.DEFERRED)
    }

    @Test
    fun givenSharedProviderAncestorReachedDeepThenShort_whenScanned_thenShortPathStillResolvesConcrete() = runTest {
        val deepFact = "component:provider:example.sdk.DeepProvider"
        val shortFact = "component:provider:example.sdk.ShortProvider"
        val rules = SdkRuleIndex(
            listOf(
                SdkRule(
                    id = "rule-101",
                    ruleId = 101,
                    match = listOf(
                        SdkMatchClause(
                            allOf = listOf("class:example.sdk.DeepProvider"),
                            initialization = listOf(SdkInitSpec(SdkStartup.AUTOMATIC, deepFact)),
                        ),
                    ),
                ),
                SdkRule(
                    id = "rule-102",
                    ruleId = 102,
                    match = listOf(
                        SdkMatchClause(
                            allOf = listOf("class:example.sdk.ShortProvider"),
                            initialization = listOf(SdkInitSpec(SdkStartup.AUTOMATIC, shortFact)),
                        ),
                    ),
                ),
            ),
        )
        val classes = mutableListOf<ImmutableClassDef>()
        // DeepProvider -> H01 -> ... -> H30 -> SharedBase -> TailBase -> ContentProvider (32 intermediates -> rejected)
        // ShortProvider -> SharedBase -> TailBase -> ContentProvider (2 intermediates -> concrete)
        classes.add(providerClass("Lexample/sdk/DeepProvider;", "Lexample/sdk/H01;"))
        for (i in 1..29) {
            classes.add(emptyClass("Lexample/sdk/H${i.toString().padStart(2, '0')};", "Lexample/sdk/H${(i + 1).toString().padStart(2, '0')};"))
        }
        classes.add(emptyClass("Lexample/sdk/H30;", "Lexample/sdk/SharedBase;"))
        classes.add(emptyClass("Lexample/sdk/SharedBase;", "Lexample/sdk/TailBase;"))
        classes.add(emptyClass("Lexample/sdk/TailBase;", "Landroid/content/ContentProvider;"))
        val deepApk = temp.sdkClassApk(*classes.toTypedArray())
        val shortApk = temp.sdkClassApk(
            providerClass("Lexample/sdk/ShortProvider;", "Lexample/sdk/SharedBase;"),
            entry = "classes2.dex",
        )

        val matches = SdkCodeMatches(rules, scanSdkFacts(listOf(deepApk, shortApk), rules))
            .resolve(installedApp("sample.app").key, SdkManifest(automatic = setOf(deepFact, shortFact)))
        assertThat(matches.single { it.sdkId == "rule-101" }.initialization.single().concrete).isFalse()
        assertThat(matches.single { it.sdkId == "rule-102" }.initialization.single().concrete).isTrue()
    }

    @Test
    fun givenIndexedProviderReusedAsAncestorUnderOneRoundBudget_whenScanned_thenResolvesBothInSingleRound() = runTest {
        val adsFact = "component:provider:example.sdk.AdsProvider"
        val secondFact = "component:provider:example.sdk.SecondProvider"
        val rules = SdkRuleIndex(
            listOf(
                SdkRule(
                    id = "rule-111",
                    ruleId = 111,
                    match = listOf(
                        SdkMatchClause(
                            allOf = listOf("class:example.sdk.AdsProvider"),
                            initialization = listOf(SdkInitSpec(SdkStartup.AUTOMATIC, adsFact)),
                        ),
                    ),
                ),
                SdkRule(
                    id = "rule-112",
                    ruleId = 112,
                    match = listOf(
                        SdkMatchClause(
                            allOf = listOf("class:example.sdk.SecondProvider"),
                            initialization = listOf(SdkInitSpec(SdkStartup.AUTOMATIC, secondFact)),
                        ),
                    ),
                ),
            ),
        )
        val secondApk = temp.sdkClassApk(providerClass("Lexample/sdk/SecondProvider;", "Landroid/content/ContentProvider;"))
        val baseApk = temp.sdkClassApk(emptyClass("Lexample/sdk/BaseProvider;", "Lexample/sdk/SecondProvider;"))
        val adsApk = temp.sdkClassApk(providerClass("Lexample/sdk/AdsProvider;", "Lexample/sdk/BaseProvider;"))
        val apks = listOf(secondApk, baseApk, adsApk)
        val onePassBytes = apks.sumOf { apk ->
            ZipFile(apk).use { zip -> zip.entries().asSequence().sumOf { it.size } }
        }

        var maxRound = 0
        val facts = scanSdkFactsWithOptions(
            apks = apks,
            index = rules,
            options = SdkScanOptions(
                maxVerificationBytes = onePassBytes,
                onDexOpen = { pass, _, _ -> maxRound = maxOf(maxRound, pass) },
            ),
        )
        val matches = SdkCodeMatches(rules, facts)
            .resolve(installedApp("sample.app").key, SdkManifest(automatic = setOf(adsFact, secondFact)))

        assertThat(maxRound).isEqualTo(1)
        assertThat(matches.single { it.sdkId == "rule-111" }.initialization.single().concrete).isTrue()
        assertThat(matches.single { it.sdkId == "rule-112" }.initialization.single().concrete).isTrue()
    }

    @Test
    fun givenDuplicateProviderWithOutstandingAncestry_whenScanned_thenSkipsOrphanedVerificationRounds() = runTest {
        val (rules, providerFact) = providerRules()
        val rootApk = temp.sdkClassApk(emptyClass("Lexample/sdk/RootProvider;", "Landroid/content/ContentProvider;"))
        val baseApk = temp.sdkClassApk(emptyClass("Lexample/sdk/BaseProvider;", "Lexample/sdk/RootProvider;"))
        val provider1 = temp.sdkClassApk(providerClass("Lexample/sdk/AdsProvider;", "Lexample/sdk/BaseProvider;"))
        val provider2 = temp.sdkClassApk(providerClass("Lexample/sdk/AdsProvider;", "Lexample/sdk/BaseProvider;"))

        var dexOpens = 0
        val facts = scanSdkFactsWithOptions(
            apks = listOf(rootApk, baseApk, provider1, provider2),
            index = rules,
            options = SdkScanOptions(onDexOpen = { _, _, _ -> dexOpens++ }),
        )

        assertThat(dexOpens).isEqualTo(4)
        assertThat(facts.ambiguousSdkTypes).containsExactly("Lexample/sdk/AdsProvider;")
        assertThat(facts.hookableSignals).doesNotContain(providerFact)
    }

    @Test
    fun givenCallerClassLaterRequestedAsProviderAncestor_whenScanned_thenVerifiesBothCallAndAncestry() = runTest {
        val (providerRuleSet, providerFact) = providerRules()
        val combinedIndex = SdkRuleIndex(listOf(index.rules.single(), providerRuleSet.rules.single()))
        val baseCallerApk = temp.sdkClassApk(
            ImmutableClassDef(SDK_OWNER, AccessFlags.PUBLIC.value, "Ljava/lang/Object;", null, null, null, null, listOf(sdkDefinition())),
            ImmutableClassDef(
                "Lapp/BaseCallerProvider;",
                AccessFlags.PUBLIC.value,
                "Landroid/content/ContentProvider;",
                null,
                null,
                null,
                null,
                listOf(caller("Lapp/BaseCallerProvider;")),
            ),
        )
        val providerApk = temp.sdkClassApk(
            providerClass("Lexample/sdk/AdsProvider;", "Lapp/BaseCallerProvider;"),
            entry = "classes2.dex",
        )

        val facts = scanSdkFacts(listOf(baseCallerApk, providerApk), combinedIndex)
        val matches = SdkCodeMatches(combinedIndex, facts)
            .resolve(installedApp("sample.app").key, SdkManifest(automatic = setOf(providerFact)))

        assertThat(matches.single { it.sdkId == "example" }.callers.map { it.caller })
            .containsExactly("Lapp/BaseCallerProvider;->onCreate()V")
        assertThat(matches.single { it.sdkId == "rule-99" }.initialization.single().concrete).isTrue()
    }

    @Test
    fun givenBloomSaturationAndConstrainedVerificationBudget_whenScanned_thenFailsClosedToMetadataIncomplete() = runTest {
        val noise = Array(32) { i -> emptyClass("Lapp/Noise$i;") }
        val first = temp.sdkClassApk(*noise)
        val second = temp.sdkApk(sdkDefinition(), caller("Lapp/Main;"), entry = "classes2.dex")

        val facts = scanSdkFactsWithOptions(
            apks = listOf(first, second),
            index = index,
            options = SdkScanOptions(bloomFilterBits = 64, maxVerificationBytes = 1L),
        )
        val match = SdkCodeMatches(index, facts).resolve(installedApp("sample.app").key, SdkManifest()).single()

        assertThat(match.callers).isEmpty()
        assertThat(match.initialization).isEmpty()
        assertThat(match.startupMetadataReadable).isFalse()
        assertThat(evaluateSdkHookEligibility(match)).isEqualTo(SdkHookEligibility.MetadataIncomplete)
    }

    @Test
    fun givenLongDuplicateWitnessesExhaustingPerTargetBytes_whenFollowedByCleanLongCaller_thenCleanCallerSurvivesInBothOrders() = runTest {
        val dupNames = Array(8) { i -> "Lapp/LongDup${i}_" + "D".repeat(2500) + ";" }
        val cleanName = "Lapp/CleanLong_" + "U".repeat(2050) + ";"
        val sdkApk = temp.sdkApk(sdkDefinition())
        val dupCallApk = temp.sdkApk(*dupNames.map { caller(it) }.toTypedArray(), entry = "classes2.dex")
        val dupNoCallApk = temp.sdkClassApk(*dupNames.map { emptyClass(it) }.toTypedArray(), entry = "classes3.dex")
        val cleanApk = temp.sdkApk(caller(cleanName), entry = "classes4.dex")

        val orders = listOf(
            listOf(sdkApk, dupCallApk, dupNoCallApk, cleanApk),
            listOf(sdkApk, dupNoCallApk, dupCallApk, cleanApk),
            listOf(sdkApk, cleanApk, dupCallApk, dupNoCallApk),
        )
        for (apks in orders) {
            val match = detect(apks).single()
            assertThat(match.callersTruncated).isTrue()
            assertThat(match.initialization.single().route).isEqualTo(SdkStartup.DEFERRED)
            assertThat(match.startupMetadataReadable).isTrue()
            assertThat(evaluateSdkHookEligibility(match)).isInstanceOf(SdkHookEligibility.Supported::class.java)
        }
    }

    @Test
    fun givenSingleWitnessExceedingPerTargetCap_whenScanned_thenFailsClosedToMetadataIncomplete() = runTest {
        val hugeCaller = "Lapp/Huge_" + "H".repeat(17_000) + ";"
        val apk = temp.sdkApk(sdkDefinition(), caller(hugeCaller))

        val match = detect(listOf(apk)).single()

        assertThat(match.callers).isEmpty()
        assertThat(match.callersTruncated).isFalse()
        assertThat(match.startupMetadataReadable).isFalse()
        assertThat(evaluateSdkHookEligibility(match)).isEqualTo(SdkHookEligibility.MetadataIncomplete)
    }

    @Test
    fun givenProvisionalCallerWhoseOnlyTargetIsAmbiguous_whenScanned_thenSkipsUnnecessaryPass2() = runTest {
        val first = temp.sdkClassApk(
            ImmutableClassDef(SDK_OWNER, AccessFlags.PUBLIC.value, "Ljava/lang/Object;", null, null, null, null, listOf(sdkDefinition())),
            emptyClass("Lapp/Helper;"),
        )
        val second = temp.sdkApk(sdkDefinition(), caller("Lapp/Helper;"), entry = "classes2.dex")

        var dexOpens = 0
        val facts = scanSdkFactsWithOptions(
            apks = listOf(first, second),
            index = index,
            options = SdkScanOptions(onDexOpen = { _, _, _ -> dexOpens++ }),
        )

        assertThat(dexOpens).isEqualTo(2)
        assertThat(facts.ambiguousSdkTypes).containsExactly(SDK_OWNER)
        assertThat(facts.callers).isEmpty()
    }

    @Test
    fun givenRepeatedDuplicateCallerBatches_whenCompacted_thenPreservesFinalUniqueCaller() = runTest {
        val dexMap = linkedMapOf<String, List<ImmutableClassDef>>()
        var dexNum = 1
        fun nextEntry() = if (dexNum == 1) "classes.dex".also { dexNum++ } else "classes${dexNum++}.dex"
        dexMap[nextEntry()] = listOf(
            ImmutableClassDef(SDK_OWNER, AccessFlags.PUBLIC.value, "Ljava/lang/Object;", null, null, null, null, listOf(sdkDefinition())),
        )
        for (batch in 0 until 10) {
            val names = List(128) { i -> "Lapp/B${batch}C$i;" }
            dexMap[nextEntry()] = names.map { name ->
                ImmutableClassDef(name, AccessFlags.PUBLIC.value, "Ljava/lang/Object;", null, null, null, null, listOf(caller(name)))
            }
            dexMap[nextEntry()] = names.map { name -> emptyClass(name) }
        }
        dexMap[nextEntry()] = listOf(
            ImmutableClassDef(
                "Lapp/FinalUnique;",
                AccessFlags.PUBLIC.value,
                "Ljava/lang/Object;",
                null,
                null,
                null,
                null,
                listOf(caller("Lapp/FinalUnique;")),
            ),
        )
        val apk = temp.multiDexApk(dexMap)

        val match = detect(listOf(apk)).single()

        assertThat(match.callers.map { it.caller }).containsExactly("Lapp/FinalUnique;->onCreate()V")
        assertThat(match.initialization.single().route).isEqualTo(SdkStartup.DEFERRED)
    }

    private fun providerRules(): Pair<SdkRuleIndex, String> {
        val providerFact = "component:provider:example.sdk.AdsProvider"
        val rules = SdkRuleIndex(
            listOf(
                SdkRule(
                    id = "rule-99",
                    ruleId = 99,
                    match = listOf(
                        SdkMatchClause(
                            allOf = listOf("class:example.sdk.AdsProvider"),
                            initialization = listOf(SdkInitSpec(SdkStartup.AUTOMATIC, providerFact)),
                        ),
                    ),
                ),
            ),
        )
        return rules to providerFact
    }

    private fun providerClass(type: String, superclass: String): ImmutableClassDef {
        val onCreate = ImmutableMethod(type, "onCreate", null, "Z", AccessFlags.PUBLIC.value, null, null, null)
        return ImmutableClassDef(type, AccessFlags.PUBLIC.value, superclass, null, null, null, null, listOf(onCreate))
    }

    private fun emptyClass(
        type: String,
        superclass: String = "Ljava/lang/Object;",
        accessFlags: Int = AccessFlags.PUBLIC.value,
    ): ImmutableClassDef = ImmutableClassDef(type, accessFlags, superclass, null, null, null, null, emptyList())

    private fun caller(
        type: String,
        range: Boolean = false,
        opcode: Opcode = if (range) Opcode.INVOKE_STATIC_RANGE else Opcode.INVOKE_STATIC,
        targetMethod: String = "start",
    ): ImmutableMethod {
        val reference = ImmutableMethodReference(SDK_OWNER, targetMethod, emptyList<String>(), "V")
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
