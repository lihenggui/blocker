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

package com.merxury.core.ifw

/**
 * Whether `<name>.xml` is a rule file Blocker may open in the Intent Firewall directory: the file
 * stays inside the directory, is not hidden like the temporary files of
 * [com.merxury.core.ifw.fs.replaceIfwFile], and is not reserved by another feature through
 * [reservedPrefixes]. Any other name passes, including those the global rule editor stores rules
 * under, such as `my-rules` or `custom..rules`.
 *
 * Rejects an empty name, `.` and `..`, a name that starts with `.`, and any name that contains
 * `/` or NUL. A `..` inside a name cannot leave the directory and is accepted.
 */
fun isRuleFileName(name: String, reservedPrefixes: Set<String> = emptySet()): Boolean = name.isNotEmpty() &&
    name != "." &&
    name != ".." &&
    !name.startsWith('.') &&
    '/' !in name &&
    '\u0000' !in name &&
    !matchesReservedPrefix(name, reservedPrefixes)

/**
 * Whether [name] matches any reserved feature file prefix in [reservedPrefixes] (exact match or
 * `<prefix>-<owner>` form).
 */
fun matchesReservedPrefix(name: String, reservedPrefixes: Set<String>): Boolean = reservedPrefixes.any { prefix ->
    name == prefix || name.startsWith("$prefix-")
}

/**
 * Whether [name] is a valid Android package name: dot-separated segments of letters, digits and
 * underscores that each start with a letter. When [requireMultipleSegments] is `true`, a single
 * segment such as `android` is rejected.
 */
fun isValidPackageName(name: String, requireMultipleSegments: Boolean = false): Boolean = PACKAGE_NAME.matches(name) && (!requireMultipleSegments || '.' in name)

/**
 * Whether `<name>.xml` is the rule file of the package [name]: a [isRuleFileName] that is also an
 * Android package name. A single segment such as `android` is a package name; a name with a hyphen,
 * a space or a segment that starts with a digit is not.
 */
fun isPackageRuleFileName(name: String, reservedPrefixes: Set<String> = emptySet()): Boolean = isValidPackageName(name) && isRuleFileName(name, reservedPrefixes)

private val PACKAGE_NAME = Regex("""[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z][A-Za-z0-9_]*)*""")
