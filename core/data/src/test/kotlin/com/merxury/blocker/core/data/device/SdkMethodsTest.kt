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
import com.merxury.blocker.core.model.sdk.SdkEntryPoint
import com.merxury.blocker.core.model.sdk.SdkInitSpec
import com.merxury.blocker.core.model.sdk.SdkInitialization
import com.merxury.blocker.core.model.sdk.SdkMatchClause
import com.merxury.blocker.core.model.sdk.SdkRule
import com.merxury.blocker.core.model.sdk.SdkStartup
import kotlinx.coroutines.test.runTest
import org.jf.dexlib2.Opcode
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
