package com.storage.redirect.x.data.repository

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class BackupArchiveTest {
    // 用 WebUI 原 stableJson + SHA-256/FNV 函数生成校验值；不从 Kotlin 被测实现取预期值。
    private val data = """{
        "global":{"app_config_auto_save":false,"file_monitor_enabled":true,"retention":9007199254740991},
        "apps":{"test.app":{"other":[null,"中文 & < \u001f \u2028 😀",1e+21,1e-7,5e-324,0.000001,1000000000000000100],
          "users":{"10":{"read_only_paths":["!Pictures/*"],"path_mappings":[{"request_path":"Music","final_path":"Download/Music","future":{"x":true}}]},
                   "0":{"sandboxed_paths":["DCIM"],"rule_v3":{"future":true}}}}},
        "templates":[{"id":"templ.1","name":"模板","config":{"users":{"0":{"enabled":true},"10":{"enabled":false}}}}],
        "monitor_filters":{"excluded_operations":[]}, "ui":{"page_scale":0.9}, "future":"retained"
    }""".trimIndent()
    private val sha = "c44762c4d161e77e2b8d40728e614cadc4211ad748384fbf6a97ff44ea05ba34"

    @Test fun webUiFixtureAndManagerExportUseSameCanonicalDigest() {
        val expected = BackupArchive.parseObject(data.toByteArray())
        val webBytes = envelope(data, "SHA-256", sha)
        val imported = BackupArchive.decode(webBytes)
        assertEquals(expected, imported.data)
        val androidBytes = BackupArchive.encode(imported.data, "test")
        assertEquals(sha, BackupArchive.parseObject(androidBytes).getAsJsonObject("integrity").get("value").asString)
        assertEquals(expected, BackupArchive.decode(androidBytes).data)
        assertEquals(expected, BackupArchive.read(zip("backup.json" to webBytes).inputStream()).second.data)
    }

    @Test fun legacyWebUiDigestSignsOnlyFieldsPresentInThatFormat() {
        val old = BackupArchive.parseObject(data.toByteArray()).apply { remove("ui"); remove("monitor_filters") }
        val oldText = BackupJson.storage(old)
        val digest = "fnv32-027aa6f1"
        val imported = BackupArchive.decode(envelope(oldText, "fnv-1a-32", digest, 1))
        assertEquals(old, imported.data)
        assertFalse(imported.data.has("monitor_filters"))
        old.addProperty("ui", "injected")
        fails { BackupArchive.decode(envelope(BackupJson.storage(old), "FNV-1A-32", digest, 1)) }
    }

    @Test fun storedZipHasNoDescriptorAndIsReadableAsWebUiLocalHeader() {
        val payload = envelope(data, "SHA-256", sha)
        val output = ByteArrayOutputStream()
        BackupArchive.writeZip(output, payload)
        val bytes = output.toByteArray()
        assertEquals(0, bytes[6].toInt() and 8)
        assertEquals(0, bytes[8].toInt())
        assertEquals("backup.json", bytes.copyOfRange(30, 41).decodeToString())
        assertEquals(BackupArchive.decode(payload).data, BackupArchive.read(bytes.inputStream()).second.data)
    }

    @Test fun oldManagerPlainAndDescriptorZipImportWithoutOverwritingMissingSections() {
        val app = """{"users":{"0":{"enabled":false},"10":{"unknown":[1,2]}}}"""
        val encoded = Base64.getEncoder().encodeToString(app.toByteArray())
        val bytes = """{"version":1,"created_at":1700000000000,"packages":{"legacy.app":"$encoded"},
            "templates":[{"id":"test","name":"旧模板","allowed_real_paths":["DCIM"],"created_at":12}]}""".toByteArray()
        val legacy = BackupArchive.decode(bytes)
        assertTrue(legacy.isLegacy)
        assertEquals(legacy.data, BackupArchive.read(zip("apps_config_backup.json" to bytes).inputStream()).second.data)
        assertFalse(legacy.data.has("global"))
        assertEquals(2, legacy.apps.getAsJsonObject("legacy.app").getAsJsonObject("users").size())
        val template = legacy.data.getAsJsonArray("templates")[0].asJsonObject
        assertTrue(template.get("android_legacy_paths_only").asBoolean)
        assertEquals(12, template.get("created_at").asInt)
        assertEquals("DCIM", template.getAsJsonObject("config").getAsJsonObject("users")
            .getAsJsonObject("0").getAsJsonArray("allowed_real_paths")[0].asString)
    }

    @Test fun rejectsMalformedAmbiguousOversizeAndTamperedArchives() {
        val payload = envelope(data, "SHA-256", sha)
        fails { BackupArchive.decode(envelope(data.replace("Download/Music", "Download/Other"), "SHA-256", sha)) }
        fails { BackupArchive.decode(envelope(data, "SHA-256", sha, 3)) }
        fails { BackupArchive.decode(envelope(data, "SHA-256", sha, module = "other")) }
        fails { BackupArchive.decode(envelope(data, "none", sha)) }
        fails { BackupArchive.decode("""{"version":1,"packages":{},"packages":{}}""".toByteArray()) }
        fails { BackupArchive.decode(byteArrayOf(-1)) }
        fails { BackupArchive.read(ByteArray(BackupArchive.MAX_BYTES + 1).inputStream()) }
        fails { BackupArchive.read(zip("backup.json" to ByteArray(BackupArchive.MAX_BYTES + 1)).inputStream()) }
        fails { BackupArchive.read(zip("../backup.json" to payload).inputStream()) }
        fails { BackupArchive.read(zip("backup.json" to payload, "extra.json" to payload).inputStream()) }
        fails { BackupArchive.read(zip("backup.json" to payload).dropLast(22).toByteArray().inputStream()) }
        fails { BackupArchive.read(zip("apps_config_backup.json" to payload).inputStream()) }
    }

    @Test fun rejectsUnsafeConfigKeysAndPathsWithoutSilentlyDroppingThem() {
        for (bad in listOf("../app", "__proto__", "..")) {
            val json = """{"apps":{"$bad":{"users":{"0":{}}}}}"""
            fails { BackupArchive.encode(BackupArchive.parseObject(json.toByteArray()), "") }
        }
        for (bad in listOf("DCIM/../Other", "/data/adb/modules", "!^../bad", "x\\u0000y")) {
            val json = """{"apps":{"valid.app":{"users":{"0":{"read_only_paths":["$bad"]}}}}}"""
            fails { BackupArchive.encode(BackupArchive.parseObject(json.toByteArray()), "") }
        }
        val tooDeep = "[".repeat(70) + "0" + "]".repeat(70)
        fails { BackupArchive.decode("""{"version":1,"packages":{},"extra":$tooDeep}""".toByteArray()) }
    }

    private fun envelope(data: String, algorithm: String, digest: String, schema: Int = 2, module: String = "storage.redirect.x") =
        """{"magic":"storage.redirect.x.backup","schema":$schema,"module":{"id":"$module"},
            "data":$data,"integrity":{"algorithm":"$algorithm","value":"$digest"}}""".toByteArray()

    private fun zip(vararg entries: Pair<String, ByteArray>): ByteArray = ByteArrayOutputStream().apply {
        ZipOutputStream(this).use { stream ->
            for ((name, value) in entries) {
                stream.putNextEntry(ZipEntry(name))
                stream.write(value)
                stream.closeEntry()
            }
        }
    }.toByteArray()

    private fun fails(block: () -> Unit) { assertThrows(Exception::class.java) { block() } }
}
