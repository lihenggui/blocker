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

import org.jf.dexlib2.Opcodes
import org.jf.dexlib2.immutable.ImmutableClassDef
import org.jf.dexlib2.immutable.ImmutableMethod
import org.jf.dexlib2.immutable.ImmutableMethodParameter
import org.jf.dexlib2.writer.io.MemoryDataStore
import org.jf.dexlib2.writer.pool.DexPool
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

internal const val SDK_OWNER = "Lexample/sdk/Init;"

internal fun sdkDefinition(
    type: String = SDK_OWNER,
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

internal fun TemporaryFolder.sdkApk(vararg classes: ImmutableMethod, entry: String = "classes.dex", classAccess: Int = 1, superclass: String = "Ljava/lang/Object;"): File {
    val pool = DexPool(Opcodes.forApi(24))
    classes.forEach {
        pool.internClass(ImmutableClassDef(it.definingClass, classAccess, superclass, null, null, null, null, listOf(it)))
    }
    val file = newFile()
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
