// SPDX-FileCopyrightText: 2026 panhao356@gmail.com
// SPDX-License-Identifier: GPL-3.0-or-later
package com.example.keyboard_assistant

/**
 * Name validation errors for name-keyed password vault management.
 * The keyboard stores records under their trimmed printable-ASCII name (NVS
 * key limit), compares names ASCII case-insensitively and reserves `meta`.
 */
enum class PasswordNameError(val message: String) {
    EMPTY("Name cannot be empty"),
    TOO_LONG("Name must be 1–15 printable ASCII characters"),
    INVALID_CHARACTER("Name must contain only printable ASCII characters"),
    RESERVED("Name 'meta' is reserved"),
    DUPLICATE("Name already exists")
}

sealed interface PasswordNameValidation {
    data class Valid(val display: String, val canonical: String) : PasswordNameValidation
    data class Invalid(val error: PasswordNameError) : PasswordNameValidation
}

/**
 * Pure name rules shared by the UI, command validation and tests:
 * - trim leading/trailing ASCII space (0x20) only; internal spaces allowed;
 * - 1–15 printable ASCII bytes (0x20..0x7E) after trim;
 * - canonical key = trimmed name with ASCII A-Z folded to a-z;
 * - canonical `meta` is reserved in every case/space variant.
 */
object PasswordNameRules {
    const val MIN_LENGTH = 1
    const val MAX_LENGTH = 15
    const val RESERVED_CANONICAL = "meta"

    fun trimAsciiSpaces(value: String): String {
        var start = 0
        var end = value.length
        while (start < end && value[start] == ' ') start++
        while (end > start && value[end - 1] == ' ') end--
        return value.substring(start, end)
    }

    fun canonicalize(trimmed: String): String {
        val out = StringBuilder(trimmed.length)
        for (ch in trimmed) {
            out.append(if (ch in 'A'..'Z') (ch.code + 32).toChar() else ch)
        }
        return out.toString()
    }

    /** Canonical key for an existing name, or null when there is no non-space content. */
    fun canonicalKeyOrNull(name: String): String? {
        val trimmed = trimAsciiSpaces(name)
        if (trimmed.isEmpty()) return null
        return canonicalize(trimmed)
    }

    fun validate(input: String): PasswordNameValidation {
        val trimmed = trimAsciiSpaces(input)
        if (trimmed.isEmpty()) {
            return PasswordNameValidation.Invalid(PasswordNameError.EMPTY)
        }
        if (trimmed.toByteArray(Charsets.UTF_8).size > MAX_LENGTH) {
            return PasswordNameValidation.Invalid(PasswordNameError.TOO_LONG)
        }
        for (ch in trimmed) {
            val code = ch.code
            if (code !in 0x20..0x7E) {
                return PasswordNameValidation.Invalid(PasswordNameError.INVALID_CHARACTER)
            }
        }
        val canonical = canonicalize(trimmed)
        if (canonical == RESERVED_CANONICAL) {
            return PasswordNameValidation.Invalid(PasswordNameError.RESERVED)
        }
        return PasswordNameValidation.Valid(display = trimmed, canonical = canonical)
    }

    /**
     * Validates a name and checks canonical uniqueness against loaded record
     * names. On edit, [ownName] excludes exactly one occurrence of the record's
     * own canonical name so an unchanged/own-name rename is allowed, while a
     * collision with any other record (including a duplicate legacy record) is
     * reported.
     */
    fun check(
        input: String,
        existingNames: List<String>,
        ownName: String? = null
    ): PasswordNameValidation {
        val base = validate(input)
        if (base is PasswordNameValidation.Invalid) return base
        base as PasswordNameValidation.Valid
        val existingCanonicals = existingNames.mapNotNull { canonicalKeyOrNull(it) }.toMutableList()
        ownName?.let { canonicalKeyOrNull(it) }?.let { ownCanonical ->
            val ownIndex = existingCanonicals.indexOf(ownCanonical)
            if (ownIndex >= 0) {
                existingCanonicals.removeAt(ownIndex)
            }
        }
        if (base.canonical in existingCanonicals) {
            return PasswordNameValidation.Invalid(PasswordNameError.DUPLICATE)
        }
        return base
    }

    fun duplicateCanonicalKeys(names: List<String>): Set<String> {
        val seen = mutableSetOf<String>()
        val duplicates = mutableSetOf<String>()
        for (name in names) {
            val canonical = canonicalKeyOrNull(name) ?: continue
            if (!seen.add(canonical)) {
                duplicates.add(canonical)
            }
        }
        return duplicates
    }
}

/**
 * UI/action view of a parsed vault record keyed by its trimmed plaintext name.
 * The storage id remains available on [record] only for raw backup export.
 */
data class PasswordRecordInfo(
    val record: VaultRecord,
    val index: Int,
    val displayName: String,
    val validation: PasswordNameValidation,
    val duplicateName: Boolean,
    val manageable: Boolean,
    val unmanageableReason: String?
) {
    val displayTitle: String
        get() = displayName.ifEmpty { "(unnamed)" }
}

object PasswordRecordNames {
    fun existingNames(records: List<VaultRecord>): List<String> =
        records.map { PasswordNameRules.trimAsciiSpaces(it.name) }.filter { it.isNotEmpty() }

    fun analyze(records: List<VaultRecord>): List<PasswordRecordInfo> {
        val duplicates = PasswordNameRules.duplicateCanonicalKeys(records.map { it.name })
        return records.mapIndexed { index, record ->
            val validation = PasswordNameRules.validate(record.name)
            val canonical = PasswordNameRules.canonicalKeyOrNull(record.name)
            val duplicate = canonical != null && canonical in duplicates
            val reason = when {
                duplicate -> "Duplicate record name — cannot target safely"
                validation is PasswordNameValidation.Invalid -> validation.error.message
                else -> null
            }
            PasswordRecordInfo(
                record = record,
                index = index,
                displayName = PasswordNameRules.trimAsciiSpaces(record.name),
                validation = validation,
                duplicateName = duplicate,
                manageable = validation is PasswordNameValidation.Valid && !duplicate,
                unmanageableReason = reason
            )
        }
    }
}
