package com.storage.redirect.x.data.repository

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.time.Instant
import java.util.Base64
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

internal object BackupArchive {
    const val MAX_BYTES = 8 * 1024 * 1024
    const val MAX_APPS = 3000
    private const val MAGIC = "storage.redirect.x.backup"
    private const val MODULE_ID = "storage.redirect.x"
    private const val ZIP_ENTRY = "backup.json"
    private const val LEGACY_ZIP_ENTRY = "apps_config_backup.json"
    private val packagePattern = Regex("[A-Za-z0-9_.-]{1,240}")
    private val templatePattern = Regex("[A-Za-z0-9_.-]{1,80}")
    private val userPattern = Regex("[0-9]{1,10}")
    private val reservedPackageNames = setOf(".", "..", "__proto__")
    val sections = setOf("apps", "global", "templates", "monitor_filters")

    data class Snapshot(val data: JsonObject, val isLegacy: Boolean = false) {
        val apps: JsonObject get() = data.getAsJsonObject("apps")
    }

    fun isPackageName(name: String): Boolean = name !in reservedPackageNames && packagePattern.matches(name)

    fun read(input: InputStream): Pair<ByteArray, Snapshot> {
        val bytes = input.readBounded(MAX_BYTES)
        if (bytes.size < 4 || bytes[0] != 0x50.toByte() || bytes[1] != 0x4b.toByte()) return bytes to decode(bytes)
        val central = zipDirectory(bytes)
        return ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            val entry = requireNotNull(zip.nextEntry) { "Missing backup ZIP entry" }
            require(!entry.isDirectory && entry.name in setOf(ZIP_ENTRY, LEGACY_ZIP_ENTRY)) {
                "Unexpected backup ZIP entry"
            }
            require(entry.size <= MAX_BYTES) { "Backup ZIP payload exceeds size limit" }
            val json = zip.readBounded(MAX_BYTES)
            require(entry.size == central.size && entry.compressedSize == central.compressedSize &&
                entry.crc == central.crc && entry.method == central.method && entry.name == central.name) {
                "Inconsistent backup ZIP directory"
            }
            require(zip.nextEntry == null) { "Multiple entries in backup ZIP" }
            val snapshot = decode(json)
            require(snapshot.isLegacy == (entry.name == LEGACY_ZIP_ENTRY)) { "Backup ZIP entry does not match format" }
            json to snapshot
        }
    }

    private fun zipDirectory(bytes: ByteArray): ZipEntry {
        val zip = ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        fun short(at: Int) = zip.getShort(at).toInt() and 0xffff
        fun uint(at: Int) = zip.getInt(at).toLong() and 0xffffffffL
        val eocd = (bytes.size - 22 downTo maxOf(0, bytes.size - 22 - 65535)).firstOrNull {
            zip.getInt(it) == 0x06054b50 && it + 22 + short(it + 20) == bytes.size
        } ?: error("Missing backup ZIP directory")
        require(short(eocd + 4) == 0 && short(eocd + 6) == 0 && short(eocd + 8) == 1 && short(eocd + 10) == 1) {
            "Expected one entry in a single-volume backup ZIP"
        }
        val offset = uint(eocd + 16).toInt()
        require(offset in 30..eocd - 46 && offset.toLong() + uint(eocd + 12) == eocd.toLong() &&
            zip.getInt(offset) == 0x02014b50 && short(offset + 34) == 0 && uint(offset + 42) == 0L &&
            zip.getInt(0) == 0x04034b50 && short(6) == short(offset + 8)) { "Invalid backup ZIP records" }
        val nameLength = short(offset + 28)
        require(offset + 46 + nameLength + short(offset + 30) + short(offset + 32) == eocd)
        val endOfData = 30L + short(26) + short(28) + uint(offset + 20)
        val descriptorLength = offset - endOfData
        require(if (short(6) and 8 != 0) descriptorLength == 12L || descriptorLength == 16L else descriptorLength == 0L) {
            "Unexpected bytes between ZIP records"
        }
        return ZipEntry(utf8(bytes.copyOfRange(offset + 46, offset + 46 + nameLength))).apply {
            method = short(offset + 10)
            size = uint(offset + 24)
            compressedSize = uint(offset + 20)
            crc = uint(offset + 16)
        }
    }

    fun writeZip(output: OutputStream, json: ByteArray) {
        // WebUI 直接读本地 ZIP 头，不接受 data descriptor。
        val entry = ZipEntry(ZIP_ENTRY).apply {
            method = ZipEntry.STORED
            size = json.size.toLong()
            crc = CRC32().apply { update(json) }.value
        }
        require(json.size <= MAX_BYTES - 512) { "Backup ZIP exceeds size limit" }
        ZipOutputStream(output).use { zip ->
            zip.putNextEntry(entry)
            zip.write(json)
            zip.closeEntry()
        }
    }

    fun encode(data: JsonObject, version: String): ByteArray {
        validate(data)
        val apps = data.getAsJsonObject("apps")
        val backup = JsonObject().apply {
            addProperty("magic", MAGIC)
            addProperty("schema", 2)
            add("module", JsonObject().apply {
                addProperty("id", MODULE_ID)
                addProperty("version", version)
            })
            addProperty("createdAt", Instant.now().toString())
            add("summary", JsonObject().apply {
                addProperty("appCount", apps.size())
                addProperty("userCount", apps.entrySet().sumOf { (_, app) -> app.asJsonObject.getAsJsonObject("users").size() })
                addProperty("templateCount", data.getAsJsonArray("templates")?.size() ?: 0)
            })
            add("integrity", JsonObject().apply {
                addProperty("algorithm", "SHA-256")
                addProperty("value", digest(data, "SHA-256"))
            })
            add("data", data)
        }
        return jsonBytes(backup).also { require(it.size <= MAX_BYTES - 512) { "Backup exceeds size limit" } }
    }

    fun decode(bytes: ByteArray): Snapshot {
        require(bytes.size in 1..MAX_BYTES) { "Invalid backup size" }
        val root = parseObject(bytes)
        if (!(root.has("magic") || root.has("schema") || root.has("integrity") || root.has("data"))) {
            return decodeLegacy(root)
        }
        require(root.get("magic").string() == MAGIC) { "Invalid backup magic" }
        val schema = root.get("schema")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asDouble
        require(schema == 1.0 || schema == 2.0) { "Unsupported backup schema" }
        require(root.getAsJsonObject("module")?.get("id").string() == MODULE_ID) { "Wrong backup module" }
        val data = requireNotNull(root.getAsJsonObject("data")) { "Missing backup data" }
        val integrity = requireNotNull(root.getAsJsonObject("integrity")) { "Missing backup integrity" }
        val algorithm = integrity.get("algorithm").string()?.trim()?.uppercase()
        require(algorithm == "SHA-256" || algorithm == "FNV-1A-32") { "Unsupported backup checksum" }
        val expected = integrity.get("value").string()
        // 老版本导出时只签名当时存在的字段；不在校验前补默认值或删除已存在字段。
        require(expected == digest(data, algorithm)) { "Backup checksum mismatch" }
        validate(data)
        return Snapshot(data)
    }

    private fun decodeLegacy(root: JsonObject): Snapshot {
        require(root.keySet().all { it in setOf("version", "created_at", "packages", "templates") } &&
            root.get("version")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asDouble == 1.0) {
            "Unsupported legacy manager backup"
        }
        val packages = requireNotNull(root.getAsJsonObject("packages"))
        require(packages.size() <= MAX_APPS) { "Too many backup packages" }
        val data = JsonObject().apply {
            add("apps", JsonObject().apply {
                for ((name, raw) in packages.entrySet()) {
                    require(isPackageName(name)) { "Invalid backup package name" }
                    val encoded = requireNotNull(raw.string()) { "Invalid legacy package data" }
                    val decoded = Base64.getDecoder().decode(encoded)
                    add(name, parseObject(decoded))
                }
            })
            root.get("templates")?.let { add("templates", convertTemplates(it.asJsonArray)) }
        }
        validate(data)
        return Snapshot(data, isLegacy = true)
    }

    fun convertTemplates(templates: JsonArray): JsonArray = JsonArray().apply {
        templates.forEach { element ->
            val template = element.asJsonObject.deepCopy()
            if (!template.has("config")) {
                val config = template.remove("app_config") ?: if (template.has("users")) {
                    JsonObject().apply { add("users", template.remove("users")) }
                } else {
                    val user = JsonObject()
                    for (key in listOf("allowed_real_paths", "path_mappings", "excluded_real_paths",
                        "read_only_paths", "sandboxed_paths", "enabled", "mapping_mode_only")) {
                        template.remove(key)?.let { user.add(key, it) }
                    }
                    template.addProperty("android_portable_user", 0)
                    if (listOf("mapping_mode_only", "sandboxed_paths", "read_only_paths", "excluded_real_paths").none(user::has)) {
                        template.addProperty("android_legacy_paths_only", true)
                    }
                    JsonObject().apply { add("users", JsonObject().apply { add("0", user) }) }
                }
                template.add("config", config)
            }
            add(template)
        }
    }

    private fun digest(data: JsonObject, algorithm: String): String {
        val bytes = BackupJson.canonical(data).toByteArray(Charsets.UTF_8)
        return if (algorithm == "SHA-256") {
            MessageDigest.getInstance(algorithm).digest(bytes).joinToString("") { "%02x".format(it) }
        } else {
            var hash = 0x811c9dc5u
            for (byte in bytes) hash = (hash xor (byte.toInt() and 255).toUInt()) * 0x01000193u
            "fnv32-" + hash.toString(16).padStart(8, '0')
        }
    }

    fun parseObject(bytes: ByteArray): JsonObject = BackupJson.parse(utf8(bytes)).asJsonObject
    fun utf8(bytes: ByteArray): String = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
    fun jsonBytes(value: JsonElement): ByteArray = (BackupJson.storage(value) + "\n").toByteArray(Charsets.UTF_8)

    fun InputStream.readBounded(limit: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (out.size() <= limit) {
            val size = read(buffer, 0, minOf(buffer.size, limit + 1 - out.size()))
            if (size == -1) return out.toByteArray()
            out.write(buffer, 0, size)
        }
        error("Backup exceeds size limit")
    }

    private fun validate(data: JsonObject) {
        val apps = requireNotNull(data.getAsJsonObject("apps")) { "Missing backup apps" }
        require(apps.size() <= MAX_APPS) { "Too many backup packages" }
        for ((name, app) in apps.entrySet()) {
            require(isPackageName(name)) { "Invalid backup package name" }
            validateApp(app.asJsonObject)
        }
        for (key in listOf("global", "monitor_filters", "ui")) {
            require(!data.has(key) || data.get(key).isJsonObject) { "Invalid backup $key section" }
        }
        data.getAsJsonObject("global")?.get("auto_enable_new_apps_template_id")?.let { id ->
            require(id.string()?.let { it.isEmpty() || templatePattern.matches(it) } == true) { "Invalid global template ID" }
        }
        data.getAsJsonArray("templates")?.let { templates ->
            require(templates.size() <= MAX_APPS) { "Too many backup templates" }
            val ids = mutableSetOf<String>()
            for (item in templates) {
                val template = item.asJsonObject
                val id = requireNotNull(template.get("id").string()) { "Missing backup template ID" }
                require(templatePattern.matches(id) && ids.add(id) && !template.get("name").string().isNullOrBlank()) {
                    "Invalid or duplicate backup template"
                }
                validateApp(requireNotNull(template.getAsJsonObject("config")))
            }
        }
    }

    private fun validateApp(app: JsonObject) {
        val users = requireNotNull(app.getAsJsonObject("users")) { "Missing backup users" }
        require(users.size() > 0) { "Empty backup users" }
        for ((id, raw) in users.entrySet()) {
            require(userPattern.matches(id) && id.toIntOrNull()?.toString() == id) { "Invalid backup user ID" }
            val profile = raw.asJsonObject
            for (key in listOf("allowed_real_paths", "excluded_real_paths", "sandboxed_paths", "read_only_paths")) {
                profile.get(key)?.let { paths ->
                    if (paths.isJsonArray) paths.asJsonArray.forEach { validatePath(it.string()) }
                    else validatePath(paths.string())
                }
            }
            profile.get("path_mappings")?.let { mappings ->
                if (mappings.isJsonObject) mappings.asJsonObject.entrySet().forEach { (from, to) ->
                    validatePath(from, isMapping = true)
                    validatePath(to.string(), isMapping = true)
                } else mappings.asJsonArray.forEach { row ->
                    validatePath(row.asJsonObject.get("request_path").string(), isMapping = true)
                    validatePath(row.asJsonObject.get("final_path").string(), isMapping = true)
                }
            }
        }
    }

    private val unsafeAbsolute = Regex("^/(proc|sys|dev|data/adb)(/|$)", RegexOption.IGNORE_CASE)
    private val storageAlias = Regex("^/(storage/emulated/[0-9]+|data/media/[0-9]+|sdcard)/", RegexOption.IGNORE_CASE)

    private fun validatePath(raw: String?, isMapping: Boolean = false) {
        val value = requireNotNull(raw) { "Invalid backup rule path" }
        val text = value.trim()
        val path = (if (isMapping) text else text.removePrefix("!").removePrefix("^").trimStart())
            .replace('\\', '/').replace(Regex("/+"), "/")
        require(path.isNotBlank() && path != "/" && value.length <= 512 && value.none { it.isISOControl() } &&
            path.split('/').none { it == "." || it == ".." } && !unsafeAbsolute.containsMatchIn(path)) {
            "Invalid backup rule path"
        }
        require(if (isMapping) path.none { it in "<>:\"|?*" } && !path.startsWith('!') && !path.startsWith('^')
            else !path.startsWith('/') || storageAlias.containsMatchIn(path)) { "Unsupported backup rule path" }
    }

    private fun JsonElement?.string(): String? =
        this?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
}
