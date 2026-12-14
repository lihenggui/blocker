// Copyright 2026 Blocker
// SPDX-License-Identifier: Apache-2.0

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

internal fun TemporaryFolder.sdkApk(vararg classes: ImmutableMethod, entry: String = "classes.dex"): File {
    val pool = DexPool(Opcodes.forApi(24))
    classes.forEach {
        pool.internClass(ImmutableClassDef(it.definingClass, 1, "Ljava/lang/Object;", null, null, null, null, listOf(it)))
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
