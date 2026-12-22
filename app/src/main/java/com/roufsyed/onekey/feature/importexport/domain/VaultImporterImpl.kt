package com.roufsyed.onekey.feature.importexport.domain

import com.google.gson.Gson
import com.google.gson.JsonElement
import com.google.gson.JsonParser
import com.google.gson.reflect.TypeToken
import com.opencsv.CSVReader
import com.roufsyed.onekey.core.domain.card.FieldLabelCatalog
import com.roufsyed.onekey.core.domain.model.AppResult
import com.roufsyed.onekey.core.domain.model.CardTheme
import com.roufsyed.onekey.core.domain.model.Credential
import com.roufsyed.onekey.core.domain.model.CredentialType
import com.roufsyed.onekey.core.domain.model.CustomField
import com.roufsyed.onekey.core.domain.model.OtpParams
import com.roufsyed.onekey.core.domain.model.Passkey
import com.roufsyed.onekey.core.domain.model.PasskeyOrigin
import com.roufsyed.onekey.core.domain.model.runCatchingResult
import com.roufsyed.onekey.core.domain.notes.notesNormalize
import com.roufsyed.onekey.core.domain.usecase.ExportFormat
import com.roufsyed.onekey.core.domain.webauthn.Base64Url
import com.roufsyed.onekey.core.domain.webauthn.PasskeyAlgorithm
import com.roufsyed.onekey.core.domain.webauthn.Pkcs8Pem
import com.roufsyed.onekey.feature.importexport.domain.keepass.KeePassXcPasskeyFile
import com.roufsyed.onekey.feature.importexport.domain.keepass.KeePassXmlImporter
import com.roufsyed.onekey.feature.importexport.domain.proton.ProtonAuthenticatorExport
import com.roufsyed.onekey.core.security.CryptoManager
import com.roufsyed.onekey.feature.twofa.domain.OtpAuthUriParser
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileReader
import java.io.InputStreamReader
import java.io.Reader
import java.util.UUID
import javax.inject.Inject

class VaultImporterImpl @Inject constructor(
    private val crypto: CryptoManager,
) : VaultImporter {

    private val gson = Gson()

    override suspend fun isEncrypted(path: String): Boolean = BackupEncryption.isEncrypted(path)

    override suspend fun parse(path: String): AppResult<ParsedImport> =
        runCatchingResult {
            val file = File(path)
            when (detectFormat(file)) {
                SourceFormat.KEEPASS_XML -> KeePassXmlImporter.parse(file)
                SourceFormat.JSON -> {
                    val content = file.readText()
                    // Objects, and arrays small enough to be a handful of .passkey files,
                    // are sniffed once. A KeePassXC .passkey file carries a private key
                    // and must never reach the generic path, which would file that key
                    // as a custom field; a Proton Authenticator export is an object the
                    // generic path would reject outright.
                    val root = sniffJsonRoot(content)
                    when {
                        root != null && KeePassXcPasskeyFile.looksLike(root) -> KeePassXcPasskeyFile.parse(content)
                        root != null && ProtonAuthenticatorExport.looksLike(root) -> ProtonAuthenticatorExport.parse(content)
                        else -> parseJsonContent(content)
                    }
                }
                SourceFormat.CSV -> parseCsvReader(FileReader(file))
            }
        }

    private enum class SourceFormat { JSON, CSV, KEEPASS_XML }

    private fun detectFormat(file: File): SourceFormat {
        file.bufferedReader().use { reader ->
            var c = reader.read()
            while (c != -1 && (c.toChar().isWhitespace() || c == BYTE_ORDER_MARK)) c = reader.read()
            return when (c.toChar()) {
                '<' -> SourceFormat.KEEPASS_XML
                '[', '{' -> SourceFormat.JSON
                else -> SourceFormat.CSV
            }
        }
    }

    /**
     * Parses the root of a JSON object, or of an array small enough to be a few
     * .passkey objects. Large arrays are 1Key or third-party exports and go to
     * the generic path without being parsed twice.
     */
    private fun sniffJsonRoot(content: String): JsonElement? {
        val trimmed = content.trimStart('\uFEFF', ' ', '\n', '\r', '\t')
        if (!(trimmed.startsWith('{') || (trimmed.startsWith('[') && content.length <= PASSKEY_FILE_SNIFF_LIMIT))) return null
        return runCatching { JsonParser.parseString(trimmed) }.getOrNull()
    }

    override suspend fun parseEncrypted(
        path: String,
        password: CharArray,
        secretKey: ByteArray?,
    ): EncryptedParseResult =
        runCatching {
            val fileBytes = File(path).readBytes()
            val (plaintext, format) = BackupEncryption.decrypt(
                fileBytes = fileBytes,
                password = password,
                secretKey = secretKey,
                crypto = crypto,
            )
            when (format) {
                ExportFormat.JSON -> parseJsonContent(plaintext.toString(Charsets.UTF_8))
                ExportFormat.CSV -> parseCsvReader(InputStreamReader(ByteArrayInputStream(plaintext)))
            }
        }.fold(
            onSuccess = { EncryptedParseResult.Success(it) },
            onFailure = { e ->
                // SK-required is a control-flow branch, not a failure. The
                // catch order matters: SecretKeyRequiredException is checked
                // FIRST so the message-matching below never folds it into a
                // generic "Failed to decrypt backup" bucket.
                if (e is BackupEncryption.SecretKeyRequiredException) {
                    return@fold EncryptedParseResult.SecretKeyRequired(
                        createdAtMs = e.createdAtMs,
                        vaultVersion = e.vaultVersion,
                    )
                }
                val msg = when {
                    e is javax.crypto.AEADBadTagException -> "Wrong password or corrupted backup"
                    e.message?.startsWith("Not a 1Key") == true -> "This is not a 1Key encrypted backup"
                    e.message?.startsWith("Unsupported backup") == true -> e.message!!
                    else -> e.message ?: "Failed to decrypt backup"
                }
                EncryptedParseResult.Failure(throwable = IllegalStateException(msg), message = msg)
            }
        )

    // ── JSON ─────────────────────────────────────────────────────────────────

    @Suppress("UNCHECKED_CAST")
    private fun parseJsonContent(content: String): ParsedImport {
        require(content.trimStart().startsWith('[')) {
            "Not a recognised file. 1Key imports its own backups, .json and .csv exports, KeePass .xml exports, " +
                "KeePassXC .passkey files and Proton Authenticator exports."
        }
        val now = System.currentTimeMillis()
        val failed = mutableListOf<FailedEntry>()
        val credentials = mutableListOf<Credential>()
        var unreadablePasskeys = 0

        val type = object : TypeToken<List<Map<String, Any>>>() {}.type
        val list: List<Map<String, Any>> = gson.fromJson(content, type)

        list.forEachIndexed { index, map ->
            runCatching {
                // Translate foreign-tool keys (Firefox `timeCreated`, Bitwarden
                // `revisionDate`, generic `createdAt`, …) into our canonical
                // snake_case names so the rest of the parser doesn't need to
                // know about every tool's flavour. Canonical wins on collision:
                // if a source carries both `created_at` AND `timeCreated`, we
                // keep the explicit canonical one. Then drop known-noise keys
                // so they don't pollute the credential's custom-fields list.
                val normalized: MutableMap<String, Any> = map.toMutableMap()
                for ((alias, canonical) in JSON_KEY_ALIASES) {
                    val value = normalized.remove(alias) ?: continue
                    normalized.putIfAbsent(canonical, value)
                }
                JSON_KEY_IGNORED.forEach { normalized.remove(it) }

                val knownCustomFields = parseCustomFields(normalized["custom_fields"])
                val unknownCustomFields = normalized.entries
                    .filter { (k, v) ->
                        k !in KNOWN_JSON_KEYS && (v is String || v is Number || v is Boolean)
                    }
                    .map { (k, v) ->
                        val key = CustomFieldKeyFormatter.prettify(k)
                        CustomField(
                            key = key,
                            value = v.toString(),
                            // Foreign exports carry no sensitivity flag. A label the
                            // catalogue treats as sensitive (Card Number, CVV, API
                            // Token, ...) is masked from its first view instead of
                            // rendering plain; everything else stays visible as before.
                            isSensitive = FieldLabelCatalog.sensitiveByDefault(key),
                        )
                    }

                val allCustomFields = (knownCustomFields + unknownCustomFields).take(CustomField.MAX_FIELDS)

                // Notes is the only field that can legitimately carry multi-line
                // markdown, foreign line endings (CRLF / CR), and zero-width
                // characters from cross-platform exports. Run it through
                // notesNormalize at the importer ingress so the per-row
                // runCatching surfaces a clean "Notes contained null bytes"
                // FailedEntry in the import-results screen rather than failing
                // the whole transaction later inside the repo write. The repo
                // still runs notesNormalize defensively at toEntity() - both
                // layers are idempotent, so double-normalisation is a no-op.
                val rawNotes = normalized["notes"] as? String ?: ""
                val credentialId = (normalized["id"] as? String) ?: UUID.randomUUID().toString()
                // Passkeys from an encrypted 1Key backup (plan section 9.2). A
                // malformed passkey is dropped on its own; the credential and
                // its other passkeys still import. The dropped ones are counted
                // only once the credential is added: an entry that cannot be
                // read counts in `failed`, its passkeys with it.
                val passkeys = parsePasskeys(normalized["passkeys"], credentialId, now)
                credentials.add(
                    Credential(
                        id = credentialId,
                        title = normalized["title"] as? String ?: "",
                        username = normalized["username"] as? String ?: "",
                        password = normalized["password"] as? String ?: "",
                        url = normalized["url"] as? String ?: "",
                        notes = notesNormalize(rawNotes),
                        otpParams = parseImportedOtp(normalized["totp_secret"] as? String),
                        tags = (normalized["tags"] as? List<*>)?.filterIsInstance<String>() ?: emptyList(),
                        isFavorite = (normalized["is_favorite"] as? Boolean)
                            ?: (normalized["favorite"] as? Boolean) ?: false,
                        customFields = allCustomFields,
                        // Foreign exports may encode timestamps as ISO strings, RFC dates,
                        // or epoch sec/μs/ns rather than the ms Long we write - TimestampParser
                        // normalises every shape. Unrecognised input -> fall through to `now`.
                        createdAt = TimestampParser.parseToEpochMillis(normalized["created_at"]) ?: now,
                        updatedAt = TimestampParser.parseToEpochMillis(normalized["updated_at"]) ?: now,
                        // Forward-compat: missing `type` (older exports, third-party files)
                        // becomes LOGIN, matching the migration default for legacy rows.
                        type = CredentialType.fromNameOrDefault(normalized["type"] as? String),
                        // Round-trip the recycle-bin marker so a backup->restore preserves
                        // bin state. Older exports without the field stay active (null).
                        deletedAt = TimestampParser.parseToEpochMillis(normalized["deleted_at"]),
                        // Optional - null when the source export didn't carry a
                        // last-used timestamp (e.g. our own pre-DB-v10 backups).
                        accessedAt = TimestampParser.parseToEpochMillis(normalized["accessed_at"]),
                        // Audit-trail stamp for every imported credential. `now` is the
                        // single import-batch timestamp computed above, so every row
                        // produced by one parse() call shares the same `imported_at`
                        // value - matching the semantics "all of these arrived in one
                        // batch at this instant". In-app SaveCredentialUseCase paths
                        // do NOT set this field; they leave it null.
                        importedAt = now,
                        // Card colour theme (DB v16). A missing key (older backups), a
                        // name from a newer palette, or garbage all resolve to the
                        // neutral default - never a per-row failure.
                        cardTheme = CardTheme.fromNameOrDefault(normalized["card_theme"] as? String),
                        passkeys = passkeys.read,
                    )
                )
                unreadablePasskeys += passkeys.unreadable
            }.onFailure { e ->
                failed.add(FailedEntry(rowIndex = index + 1, reason = e.message ?: "Unknown error"))
            }
        }

        return ParsedImport(credentials, failed, unreadablePasskeys)
    }

    /** The passkeys of one entry that the importer read, and how many more of them it could not read. */
    private class EntryPasskeys(val read: List<Passkey>, val unreadable: Int)

    @Suppress("UNCHECKED_CAST")
    private fun parsePasskeys(raw: Any?, credentialId: String, now: Long): EntryPasskeys {
        // No `passkeys` key: an entry without passkeys. A value that is not an array holds no
        // passkey that could be counted, so it counts as none.
        val list = raw as? List<*> ?: return EntryPasskeys(read = emptyList(), unreadable = 0)
        val read = list.filterIsInstance<Map<String, Any>>().mapNotNull { pk ->
            runCatching {
                val rpId = (pk["rp_id"] as? String)?.trim()?.lowercase().orEmpty()
                require(rpId.isNotEmpty()) { "rp_id missing" }
                val originMap = pk["origin"] as? Map<String, Any>
                val origin = when (originMap?.get("type") as? String) {
                    "app" -> PasskeyOrigin.App(
                        packageName = originMap["package"] as? String ?: error("origin.package missing"),
                        certSha256 = (originMap["cert_sha256"] as? String ?: error("origin.cert_sha256 missing")).lowercase(),
                    )
                    // Browser-created, or an older/foreign file without a binding:
                    // served to browsers only until an app of its own creates one.
                    else -> PasskeyOrigin.Browser((originMap?.get("origin") as? String) ?: "https://$rpId")
                }
                val privateKey = Pkcs8Pem.decode(pk["private_key_pem"] as? String ?: error("private_key_pem missing"))
                // Rejects anything 1Key could not sign with (unknown algorithm, EC curve other than P-256) up front.
                requireNotNull(PasskeyAlgorithm.ofPkcs8(privateKey)) { "unsupported private key" }
                Passkey(
                    id = "",
                    credentialId = credentialId,
                    rpId = rpId,
                    rpName = pk["rp_name"] as? String ?: rpId,
                    userName = pk["user_name"] as? String ?: "",
                    userDisplayName = pk["user_display_name"] as? String ?: "",
                    userHandle = Base64Url.decode(pk["user_handle"] as? String ?: error("user_handle missing")),
                    webauthnCredentialId = Base64Url.decode(pk["credential_id"] as? String ?: error("credential_id missing")),
                    privateKeyPkcs8 = privateKey,
                    prfSecret = (pk["prf_secret"] as? String)?.let { Base64Url.decode(it) },
                    origin = origin,
                    createdAt = TimestampParser.parseToEpochMillis(pk["created_at"]) ?: now,
                    lastUsedAt = TimestampParser.parseToEpochMillis(pk["last_used_at"]),
                    // It arrived through a backup, so a backup containing it exists (BS flag).
                    backedUpAt = TimestampParser.parseToEpochMillis(pk["backed_up_at"]) ?: now,
                )
            }.getOrNull()
        }
        // Every element of the array that did not become a passkey, one that is not an object too.
        return EntryPasskeys(read, unreadable = list.size - read.size)
    }

    @Suppress("UNCHECKED_CAST")
    private fun parseCustomFields(raw: Any?): List<CustomField> {
        val list = raw as? List<*> ?: return emptyList()
        return list.filterIsInstance<Map<String, Any>>().map { cf ->
            val key = cf["key"] as? String ?: ""
            CustomField(
                key = key,
                value = cf["value"] as? String ?: "",
                // An explicit boolean flag (true or false) is the source's word and
                // is kept as is, so a 1Key backup round-trips faithfully. Only a
                // missing (or non-boolean) flag falls back to the catalogue default.
                isSensitive = cf["sensitive"] as? Boolean ?: FieldLabelCatalog.sensitiveByDefault(key),
            )
        }
    }

    // ── CSV ──────────────────────────────────────────────────────────────────

    private fun parseCsvReader(reader: Reader): ParsedImport {
        val now = System.currentTimeMillis()
        val failed = mutableListOf<FailedEntry>()
        val credentials = mutableListOf<Credential>()

        CSVReader(reader).use { csvReader ->
            val allRows = csvReader.readAll()
            if (allRows.isEmpty()) return ParsedImport(emptyList(), emptyList())

            val rawHeaders = allRows[0].map { it.trim() }
            val lowerHeaders = rawHeaders.map { it.lowercase() }
            val headerMapping: List<String?> = lowerHeaders.map { CSV_HEADER_MAP[it] }

            require(headerMapping.any { it != null }) {
                "No recognisable columns found. Expected headers like 'title', 'username', or 'password'. " +
                "Supported exports: 1Key, LastPass, KeePass, Google Passwords, Safari, Dashlane, NordPass, 1Password (CSV)."
            }

            val customFieldCols: List<Pair<Int, String>> = rawHeaders.mapIndexedNotNull { idx, h ->
                if (h.isNotBlank() && headerMapping[idx] == null) idx to h else null
            }

            allRows.drop(1).forEachIndexed { rowIndex, row ->
                runCatching {
                    val col = mutableMapOf<String, String>()
                    row.forEachIndexed { colIdx, cell ->
                        val field = headerMapping.getOrNull(colIdx) ?: return@forEachIndexed
                        // Column-aware normalisation. Tokens (title / username /
                        // url / password / tags / totp_secret / timestamps) are
                        // single-line values where leading and trailing
                        // whitespace is always noise - trim is correct. Notes
                        // is the only legitimately multi-line field; trimming
                        // it would silently delete trailing newlines that
                        // matter to the markdown renderer (and would still let
                        // CRLF / NUL through). Route the notes column through
                        // notesNormalize - NUL bytes throw IllegalArgumentException
                        // which the outer runCatching folds into a per-row
                        // FailedEntry with the thrown message as the reason.
                        col[field] = if (field == "notes") notesNormalize(cell) else cell.trim()
                    }

                    val customFields = customFieldCols
                        .mapNotNull { (idx, header) ->
                            val value = row.getOrElse(idx) { "" }.trim()
                            if (value.isEmpty()) {
                                null
                            } else {
                                // CSV has no sensitivity column; see the JSON path above.
                                val key = CustomFieldKeyFormatter.prettify(header)
                                CustomField(
                                    key = key,
                                    value = value,
                                    isSensitive = FieldLabelCatalog.sensitiveByDefault(key),
                                )
                            }
                        }
                        .take(CustomField.MAX_FIELDS)

                    credentials.add(
                        Credential(
                            id = col["id"] ?: UUID.randomUUID().toString(),
                            title = col["title"] ?: "",
                            username = col["username"] ?: "",
                            password = col["password"] ?: "",
                            url = col["url"] ?: "",
                            notes = col["notes"] ?: "",
                            otpParams = parseImportedOtp(col["totp_secret"]),
                            tags = col["tags"]?.split("|")?.filter { it.isNotBlank() } ?: emptyList(),
                            isFavorite = col["favorite"]?.lowercase() in TRUTHY_VALUES,
                            customFields = customFields,
                            createdAt = TimestampParser.parseToEpochMillis(col["created_at"]) ?: now,
                            updatedAt = TimestampParser.parseToEpochMillis(col["updated_at"]) ?: now,
                            accessedAt = TimestampParser.parseToEpochMillis(col["accessed_at"]),
                            // Same single-batch stamp as the JSON path: every row
                            // produced by this CSV parse shares one `imported_at`,
                            // marking "arrived via a foreign import at this instant".
                            importedAt = now,
                        )
                    )
                }.onFailure { e ->
                    failed.add(FailedEntry(rowIndex = rowIndex + 1, reason = e.message ?: "Unknown error"))
                }
            }
        }

        return ParsedImport(credentials, failed)
    }

    /**
     * Parse the `totp_secret` import column into [OtpParams]. Two shapes are
     * accepted to round-trip exports from this app and from third-party tools:
     *
     * - `otpauth://...` URI - extended exports (post-C8) and Aegis / 2FAS / 1Password
     *   files use this. We delegate to [OtpAuthUriParser], which carries algorithm,
     *   digits, period, counter, and Steam auto-detection through verbatim.
     * - Bare base32 secret - pre-C8 exports and CSV files from sources that only
     *   store the secret. We default everything else to TOTP / SHA-1 / 6 / 30,
     *   the same fallback the QR scanner used before C3.
     *
     * Blank / null collapses to no enrolment. Returning null rather than an empty
     * [OtpParams] keeps the contract simple: `credential.otpParams != null` always
     * means "this credential has 2FA."
     */
    private fun parseImportedOtp(raw: String?): OtpParams? {
        val trimmed = raw?.trim()?.takeIf { it.isNotBlank() } ?: return null
        return if (trimmed.startsWith(OTPAUTH_PREFIX)) {
            OtpAuthUriParser.parse(trimmed)?.params
                ?: OtpParams.defaultTotp(trimmed)
        } else {
            OtpParams.defaultTotp(trimmed)
        }
    }

    companion object {
        private const val OTPAUTH_PREFIX = "otpauth://"
        private const val BYTE_ORDER_MARK = 0xFEFF
        /** Arrays larger than this are 1Key backups, never concatenated .passkey files. */
        private const val PASSKEY_FILE_SNIFF_LIMIT = 1024 * 1024

        private val KNOWN_JSON_KEYS = setOf(
            "id", "title", "username", "password", "url", "notes",
            "totp_secret", "tags", "custom_fields", "created_at", "updated_at",
            "is_favorite", "favorite", "type", "deleted_at", "accessed_at",
            // Card colour theme (DB v16). Listed so the unknown-key fallback below
            // never demotes it to a visible "Card Theme" custom field.
            "card_theme",
            // Passkeys (DB v17). An array, so the scalar fallback would ignore it
            // anyway; listed for the same single-source-of-truth reason.
            "passkeys",
        )

        // Foreign-tool JSON keys we translate into canonical snake_case before
        // the per-row parser runs. Resolved in `parseJsonContent` so
        // KNOWN_JSON_KEYS remains the single source of truth for "what we
        // handle natively".
        private val JSON_KEY_ALIASES = mapOf(
            // Firefox passwords export
            "timeCreated" to "created_at",
            "timePasswordChanged" to "updated_at",
            "timeLastUsed" to "accessed_at",
            "guid" to "id",
            // Bitwarden, 1Password (newer JSON shape), generic camelCase
            "createdAt" to "created_at",
            "updatedAt" to "updated_at",
            "creationDate" to "created_at",
            "revisionDate" to "updated_at",
            "dateCreated" to "created_at",
            "dateModified" to "updated_at",
            "modifiedAt" to "updated_at",
            "modifiedDate" to "updated_at",
            "lastModified" to "updated_at",
            // Generic "last accessed / used" variants
            "accessedAt" to "accessed_at",
            "lastAccessed" to "accessed_at",
            "lastUsed" to "accessed_at",
        )

        // Foreign-tool internal-metadata keys we silently drop instead of
        // exposing as custom fields. Firefox writes these on every entry and
        // they have no UX value to a 1Key user.
        private val JSON_KEY_IGNORED = setOf(
            "httpRealm",         // Firefox - HTTP basic-auth realm
            "formActionOrigin",  // Firefox - form-submission URL
        )

        private val CSV_HEADER_MAP = mapOf(
            "title" to "title", "name" to "title", "account" to "title",
            "username" to "username", "login" to "username", "email" to "username",
            "user" to "username", "login_name" to "username",
            "login name" to "username",                          // KeePass
            "password" to "password", "pass" to "password", "pwd" to "password",
            "url" to "url", "website" to "url", "uri" to "url",
            "web_address" to "url", "login_uri" to "url",
            "web site" to "url",                                 // KeePass
            "notes" to "notes", "note" to "notes", "comment" to "notes",
            "comments" to "notes", "extra" to "notes",
            "tags" to "tags", "category" to "tags", "group" to "tags",
            "type" to "tags", "folder" to "tags", "categories" to "tags",
            "grouping" to "tags",                                // LastPass
            "totp_secret" to "totp_secret", "totp" to "totp_secret",
            "otp" to "totp_secret", "authenticator_key" to "totp_secret",
            "created_at" to "created_at", "created" to "created_at",
            "date_created" to "created_at",
            "updated_at" to "updated_at", "updated" to "updated_at",
            "modified" to "updated_at", "last_modified" to "updated_at",
            "date_modified" to "updated_at",
            "accessed_at" to "accessed_at", "last_accessed" to "accessed_at",
            "last_used" to "accessed_at", "accessed_on" to "accessed_at",
            "id" to "id", "uuid" to "id",
            "favorite" to "favorite", "is_favorite" to "favorite", "starred" to "favorite",
            "fav" to "favorite",                                 // LastPass
        )

        private val TRUTHY_VALUES = setOf("true", "1", "yes")
    }
}
