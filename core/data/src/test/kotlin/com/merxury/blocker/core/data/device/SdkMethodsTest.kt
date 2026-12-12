/*
 * Copyright 2025 Blocker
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
import com.merxury.blocker.core.model.sdk.SdkEntryPoint
import com.merxury.blocker.core.model.sdk.SdkRule
import com.merxury.blocker.core.model.sdk.SdkVariant
import kotlinx.coroutines.test.runTest
import org.jf.dexlib2.Opcode
import org.jf.dexlib2.Opcodes
import org.jf.dexlib2.immutable.ImmutableClassDef
import org.jf.dexlib2.immutable.ImmutableMethod
import org.jf.dexlib2.immutable.ImmutableMethodImplementation
import org.jf.dexlib2.immutable.ImmutableMethodParameter
import org.jf.dexlib2.immutable.instruction.ImmutableInstruction10x
import org.jf.dexlib2.immutable.instruction.ImmutableInstruction35c
import org.jf.dexlib2.immutable.reference.ImmutableMethodReference
import org.jf.dexlib2.writer.io.MemoryDataStore
import org.jf.dexlib2.writer.pool.DexPool
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class SdkMethodsTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val owner = "Lexample/sdk/Init;"
    private val descriptor = "$owner->start()V"
    private val index = SdkRuleIndex(
        listOf(
            SdkRule(
                id = "example",
                name = "Example",
                category = "analytics",
                variants = mapOf("main" to SdkVariant(listOf("method:$descriptor"))),
            ),
        ),
    )

    private suspend fun detect(files: List<File>) = index.match(installedApp("sample.app").key, scanSdkFacts(files, index))

    @Test
    fun givenCallInBaseAndDefinitionInSplit_whenScanned_thenReportsDirectCall() = runTest {
        val base = apk(caller("Lapp/Main;"))
        val split = apk(definition(), entry = "classes2.dex")

        val found = detect(listOf(base, split))

        assertThat(found.single().callers.single().caller).isEqualTo("Lapp/Main;->onCreate()V")
        assertThat(found.single().callers.single().target).isEqualTo(descriptor)
        assertThat(found.single().variants).containsExactly("main")
    }

    @Test
    fun givenOnlyReferencesOrSimilarDeclarations_whenScanned_thenNoMethodsMatch() = runTest {
        val decoys = listOf(
            caller("Lapp/Main;"),
            definition(type = "Lexample/sdk/Placeholder;"),
            definition(returnType = "Z"),
            definition(parameters = listOf("I")),
            definition(access = 1),
            definition(access = 10),
        )
        decoys.forEach { decoy ->
            assertThat(detect(listOf(apk(decoy)))).isEmpty()
        }
    }

    @Test
    fun givenSdkInternalCall_whenScanned_thenOnlyDefinitionIsShown() = runTest {
        val found = detect(listOf(apk(definition(), caller("Lexample/sdk/Bridge;"))))

        assertThat(found.single().rule.name).isEqualTo("Example")
        assertThat(found.single().callers).isEmpty()
    }

    @Test
    fun givenDuplicateDefinitionAcrossSplits_whenScanned_thenAmbiguousInputIsRejected() = runTest {
        val duplicate = apk(definition())
        val result = runCatching { detect(listOf(duplicate, duplicate)) }

        assertThat(result.exceptionOrNull()).isInstanceOf(IOException::class.java)
    }

    @Test
    fun givenDamagedSplit_whenScanned_thenDoesNotReturnEarlierMatchesAsComplete() = runTest {
        val damaged = temp.newFile().apply { writeText("invalid zip") }

        val result = runCatching { detect(listOf(apk(definition()), damaged)) }

        assertThat(result.exceptionOrNull()).isInstanceOf(IOException::class.java)
    }

    @Test
    fun givenTwoExternalCallersAcrossSplits_whenScanned_thenPreservesBothSites() = runTest {
        val base = apk(caller("Lapp/First;"))
        val split = apk(definition(), caller("Lapp/Second;"), entry = "classes10.dex")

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
        val base = apk(definition())
        val split = apk(definition(type = "Lexample/sdk/Options;"))

        assertThat(rules.match(installedApp("sample.app").key, scanSdkFacts(listOf(base), rules))).isEmpty()
        assertThat(rules.match(installedApp("sample.app").key, scanSdkFacts(listOf(base, split), rules))).hasSize(1)
    }

    @Test
    fun givenCompilerOutput_whenAddingThenWithdrawingAnUnknownSdk_thenSameApkGainsAndLosesItsEntryPoints() = runTest {
        val app = installedApp("host.app").key
        val base = apk(definition())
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
            facts.present.add("component:service:example.sdk.Events")
            snapshot.index.match(app, facts, "apk", snapshot.recognitionRevision)
        }

        assertThat(catalog.refresh(RuleServerProvider.GITHUB)).isNull()
        assertThat(scan(catalog)).isEmpty()
        body = checkNotNull(javaClass.getResourceAsStream("/sdk/v1/rules.json")).use { it.readBytes() }
        header = checkNotNull(javaClass.getResourceAsStream("/sdk/v1/manifest.json")).use { it.readBytes() }
        assertThat(catalog.refresh(RuleServerProvider.GITHUB)).isNull()
        val newSdk = scan(catalog).single()
        assertThat(newSdk.sdkId).isEqualTo("example.metrics")
        assertThat(newSdk.components.single().key.id.flatten()).isEqualTo("host.app/example.sdk.Events")
        assertThat(newSdk.recognitionRevision).isNotNull()
        assertThat(newSdk.initialization.getValue("standard").entries).containsExactly(SdkEntryPoint.StaticMethod(descriptor))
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

    private fun manifest(sequence: Int, body: ByteArray): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256").digest(body).toHexString()
        return """{"format":1,"sequence":$sequence,"size":${body.size},"sha256":"$digest"}""".encodeToByteArray()
    }

    private fun definition(
        type: String = owner,
        returnType: String = "V",
        parameters: List<String> = emptyList(),
        access: Int = 9,
    ) = ImmutableMethod(
        type,
        "start",
        parameters.map { ImmutableMethodParameter(it, null, null) },
        returnType,
        access,
        null,
        null,
        null,
    )

    private fun caller(type: String): ImmutableMethod {
        val reference = ImmutableMethodReference(owner, "start", emptyList<String>(), "V")
        val code = listOf(
            ImmutableInstruction35c(Opcode.INVOKE_STATIC, 0, 0, 0, 0, 0, 0, reference),
            ImmutableInstruction10x(Opcode.RETURN_VOID),
        )
        val body = ImmutableMethodImplementation(1, code, emptyList(), emptyList())
        return ImmutableMethod(type, "onCreate", null, "V", 1, null, null, body)
    }

    private fun apk(vararg classes: ImmutableMethod, entry: String = "classes.dex"): File {
        val pool = DexPool(Opcodes.forApi(24))
        classes.forEach {
            pool.internClass(ImmutableClassDef(it.definingClass, 1, "Ljava/lang/Object;", null, null, null, null, listOf(it)))
        }
        val file = temp.newFile()
        val data = MemoryDataStore()
        try {
            pool.writeTo(data)
            ZipOutputStream(file.outputStream()).use { zip ->
                zip.putNextEntry(ZipEntry(entry))
                zip.write(data.buffer, 0, data.size)
            }
        } finally {
            data.close()
        }
        return file
    }
}
