package com.storage.redirect.x.data.repository

import com.google.gson.GsonBuilder
import com.google.gson.JsonParseException
import com.google.gson.JsonParser
import com.storage.redirect.x.data.model.RedirectTemplate
import com.storage.redirect.x.data.service.CommandResult
import java.io.File
import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TemplateStoreTest {
    @get:Rule val directory = TemporaryFolder()

    private class Fixture(val module: File, legacy: String = "") {
        val control = module.resolve("bin/srxctl")
        val disk = module.resolve("config/templates.json")
        var preference = legacy
        var initialized = false
        var denyRead = false
        var beforePublish: (() -> Unit)? = null
        val repo = TemplateRepository(TemplateStore(
            moduleDir = module.absolutePath,
            command = { shell, input ->
                if (input != null) beforePublish?.invoke()
                if (input == null && denyRead) CommandResult(1, "", "denied") else {
                    val process = ProcessBuilder("sh", "-c", shell).start()
                    process.outputStream.bufferedWriter().use { if (input != null) it.write(input) }
                    CommandResult(process.waitFor(), process.inputStream.bufferedReader().readText(),
                        process.errorStream.bufferedReader().readText())
                }
            },
            readLegacy = { preference },
            writeLegacy = { preference = it },
            isModuleInitialized = { initialized },
            markModuleInitialized = { initialized = true },
        ))

        fun installModule() {
            module.resolve("bin").mkdirs()
            control.writeText("")
            module.resolve("config").mkdirs()
        }
    }

    @Test fun moduleBeatsConflictingPreferenceIncludingEmptyDocument() = runBlocking {
        val local = legacy("same", "旧偏好")
        val f = Fixture(directory.newFolder(), local).apply { installModule() }
        f.disk.writeText(MODULE_DOC)
        assertEquals("WebUI", f.repo.loadTemplates().single().name)
        f.disk.writeText("""{"templates":[]}""")
        assertTrue(f.repo.loadTemplates().isEmpty())
        f.repo.saveTemplate(RedirectTemplate(name = "Manager"))
        assertEquals("Manager", RedirectTemplate.parseModuleDocument(f.disk.readText()).single().name)
        assertEquals(local, f.preference)
    }

    @Test fun missingFileMigratesOnceAndKeepsFallback() = runBlocking {
        val local = legacy("same", "旧偏好")
        val f = Fixture(directory.newFolder(), local).apply { installModule() }
        assertEquals("same", f.repo.loadInstallTemplates().single().id)
        assertEquals("same", RedirectTemplate.parseModuleDocument(f.disk.readText()).single().id)
        assertTrue(f.initialized)
        assertTrue(f.disk.delete())
        assertTrue(f.repo.loadTemplates().isEmpty())
        assertFalse(f.disk.exists())
        assertTrue(f.control.delete())
        assertEquals("旧偏好", f.repo.loadTemplates().single().name)
        assertTrue(f.repo.loadInstallTemplates().isEmpty())
        assertFalse(f.repo.selectInstallTemplate("same") { error("fallback ID must not be written") })
        assertTrue(f.repo.selectInstallTemplate("") { true })
        f.repo.saveTemplate(RedirectTemplate(name = "Local"))
        assertTrue(f.preference.contains("Local"))
        assertFalse(f.disk.exists())
    }

    @Test fun malformedOrUnreadableFileDoesNotFallbackOrGetOverwritten() {
        val local = legacy("same", "旧偏好")
        val f = Fixture(directory.newFolder(), local).apply { installModule() }
        for (bad in listOf("", "{", local, """{"templates":[{"id":"same","name":"No config"}]}""")) {
            f.disk.writeText(bad)
            assertThrows(JsonParseException::class.java) { runBlocking { f.repo.loadInstallTemplates() } }
            assertThrows(JsonParseException::class.java) {
                runBlocking { f.repo.saveTemplate(RedirectTemplate(name = "Replacement")) }
            }
            assertEquals(bad, f.disk.readText())
        }
        f.denyRead = true
        assertThrows(IOException::class.java) { runBlocking { f.repo.loadTemplates() } }
        assertFalse(f.initialized)
        assertEquals(local, f.preference)
    }

    @Test fun concurrentModuleCreateOrEditIsNotClobbered() {
        val f = Fixture(directory.newFolder(), legacy("same", "旧偏好")).apply { installModule() }
        f.beforePublish = { f.disk.writeText(MODULE_DOC) }
        assertThrows(IOException::class.java) { runBlocking { f.repo.loadTemplates() } }
        assertEquals(MODULE_DOC, f.disk.readText())
        val changed = MODULE_DOC.replace("WebUI", "New WebUI edit")
        f.beforePublish = { f.disk.writeText(changed) }
        assertThrows(IOException::class.java) {
            runBlocking { f.repo.saveTemplate(RedirectTemplate(name = "Manager")) }
        }
        assertEquals(changed, f.disk.readText())
    }

    @Test fun installSelectionRechecksIdAndDeletionProtectsConfiguredTemplate() = runBlocking {
        val f = Fixture(directory.newFolder()).apply { installModule() }
        assertTrue(f.repo.loadInstallTemplates().isEmpty())
        f.disk.writeText(MODULE_DOC)
        assertEquals("same", f.repo.loadInstallTemplates().single().id)
        var selected = false
        assertTrue(f.repo.selectInstallTemplate("same") { selected = true; true })
        assertTrue(selected)
        val global = f.disk.resolveSibling("global.json")
        global.writeText("""{"auto_enable_new_apps_template_id":"same"}""")
        assertThrows(IOException::class.java) { runBlocking { f.repo.deleteTemplate("same") } }
        global.writeText("{}")
        assertTrue(f.repo.deleteTemplate("same").isEmpty())
        assertFalse(f.repo.selectInstallTemplate("same") { error("deleted ID must not be written") })
    }

    @Test fun managerDocumentAndGlobalIdDrivePackageAddedEvent() = runBlocking {
        val f = Fixture(directory.newFolder()).apply { installModule() }
        val config = f.module.resolve("config")
        val daemon = generateSequence(File(requireNotNull(System.getProperty("user.dir")))) { it.parentFile }
            .map { it.resolve("ports/srx-r/assets/zygisk_module/service.d/config_events.sh") }
            .first { it.isFile }
        val template = RedirectTemplate.parseDocument(legacy("install-demo", "测试模板")).single()
        f.repo.saveTemplate(template.copy(portableUserId = 10))
        val gson = GsonBuilder().setPrettyPrinting().create()
        assertTrue(f.repo.selectInstallTemplate(template.id) {
            val global = ConfigRepository.updateGlobalConfig(null, branch = true,
                isAutoRedirectNewAppsEnabled = true, autoRedirectTemplateId = template.id)
            config.resolve("global.json").writeText(gson.toJson(global))
            true
        })
        val process = ProcessBuilder("sh", "-ec", """
            CONFIG_DIR='${config.absolutePath}'
            APPS_CONFIG_DIR="${'$'}CONFIG_DIR/apps"
            LOGS_DIR='${f.module.absolutePath}/logs'
            AUTO_NEW_APPS_BASELINE_FILE="${'$'}CONFIG_DIR/baseline"
            mkdir -p "${'$'}APPS_CONFIG_DIR" "${'$'}LOGS_DIR"
            . '${daemon.absolutePath}'
            refresh_uid_map() { :; }
            log_hot_reload_packages_from_file() { :; }
            log() { :; }
            dumpsys() { printf 'firstInstallTime=test\n'; }
            cmd() {
                case "${'$'}*" in
                    *' -U '*) printf 'package:example.app uid:1012345\n';;
                    *) printf 'package:example.app\n';;
                esac
            }
            handle_package_event_line 'srx-package-event-v1|added|10|1012345|0|example.app|0'
        """.trimIndent()).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        assertEquals(output, 0, process.waitFor())
        val rules = JsonParser.parseString(config.resolve("apps/example.app.json").readText()).asJsonObject
        val profile = rules.getAsJsonObject("users").getAsJsonObject("10")
        assertTrue(profile.get("enabled").asBoolean)
        assertEquals("Pictures/Legacy", profile.getAsJsonArray("allowed_real_paths").single().asString)
    }

    private fun legacy(id: String, name: String) = """[{"id":"$id","name":"$name","allowed_real_paths":["Pictures/Legacy"]}]"""

    private companion object {
        const val MODULE_DOC = """{"templates":[{"id":"same","name":"WebUI","config":{"users":{"0":{"enabled":false}}}}]}"""
    }
}
