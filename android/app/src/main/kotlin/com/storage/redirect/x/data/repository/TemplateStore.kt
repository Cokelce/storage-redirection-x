package com.storage.redirect.x.data.repository

import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import com.google.gson.JsonParseException
import com.google.gson.Strictness
import com.storage.redirect.x.data.cache.AppPreferences
import com.storage.redirect.x.data.service.CommandResult
import com.storage.redirect.x.data.service.RootService
import com.storage.redirect.x.util.Paths
import java.io.IOException
import java.security.MessageDigest

internal sealed interface TemplateSource {
    data object Local : TemplateSource
    data object Missing : TemplateSource
    data class Module(val content: String) : TemplateSource
}

internal class TemplateStore(
    private val moduleDir: String = Paths.MODULE_DIR,
    private val command: suspend (String, String?) -> CommandResult = RootService::runCommand,
    val readLegacy: () -> String = { AppPreferences.getString(LEGACY_KEY) },
    val writeLegacy: (String) -> Unit = { AppPreferences.put(LEGACY_KEY, it) },
    val isModuleInitialized: () -> Boolean = { AppPreferences.getBoolean(INITIALIZED_KEY) },
    val markModuleInitialized: () -> Unit = {
        if (!AppPreferences.getBoolean(INITIALIZED_KEY)) AppPreferences.put(INITIALIZED_KEY, true)
    },
) {
    private val configDir = "$moduleDir/config"
    private val templatesPath = "$configDir/templates.json"
    private val moduleProbe = "[ -f '$moduleDir/bin/srxctl' ] && [ -r '$moduleDir/bin/srxctl' ]"
    private val moduleParents = generateSequence("$moduleDir/bin") { it.substringBeforeLast('/').ifEmpty { null } }
        .toList().asReversed().joinToString(" ") { "'$it'" }
    private val parser = GsonBuilder().setStrictness(Strictness.STRICT).create()

    suspend fun read(): TemplateSource {
        val result = command("""
            if ! ($moduleProbe); then
                for dir in $moduleParents; do
                    if [ -e "${'$'}dir" ] || [ -L "${'$'}dir" ]; then
                        [ -d "${'$'}dir" ] && [ -x "${'$'}dir" ] && ls -a "${'$'}dir" >/dev/null || exit 1
                    fi
                done
                [ ! -e '$moduleDir/bin/srxctl' ] && [ ! -L '$moduleDir/bin/srxctl' ] || exit 1
                printf 'local\n'; exit 0
            fi
            ${readOptional(templatesPath)}
        """.trimIndent(), null)
        if (!result.isSuccess) throw IOException("Cannot read template storage")
        return when (result.stdout.substringBefore('\n')) {
            "local" -> TemplateSource.Local
            "missing" -> TemplateSource.Missing
            "present" -> TemplateSource.Module(result.stdout.substringAfter('\n'))
            else -> throw IOException("Unknown template storage status")
        }
    }

    suspend fun selectedTemplateId(): String? {
        val result = command(readOptional("$configDir/global.json"), null)
        if (!result.isSuccess) throw IOException("Cannot read auto-redirect configuration")
        if (result.stdout == "missing\n") return null
        if (!result.stdout.startsWith("present\n")) throw IOException("Unknown auto-redirect configuration status")
        val json = parser.fromJson(result.stdout.substringAfter('\n'), JsonObject::class.java)
            ?: throw JsonParseException("Empty auto-redirect configuration")
        return json.get("auto_enable_new_apps_template_id")
            ?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
    }

    suspend fun writeModule(expected: String?, content: String) {
        // 首次发布用硬链接拒绝覆盖；更新在原子替换前检测其他写入方已发布的版本。
        val publish = if (expected == null) {
            "[ ! -L '$templatesPath' ] && ln -T \"${'$'}tmp\" '$templatesPath'"
        } else {
            val digest = MessageDigest.getInstance("SHA-256").digest(expected.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
            """
                [ -f '$templatesPath' ] && [ ! -L '$templatesPath' ] || exit 1
                current=${'$'}(sha256sum '$templatesPath') || exit 1
                [ "${'$'}{current%% *}" = '$digest' ] && mv -fT "${'$'}tmp" '$templatesPath'
            """.trimIndent()
        }
        val result = command("""
            $moduleProbe || exit 1
            [ ! -L '$configDir' ] && mkdir -p '$configDir' || exit 1
            umask 077
            tmp=${'$'}(mktemp '$configDir/.templates.manager.XXXXXX') || exit 1
            trap 'rm -f "${'$'}tmp"' EXIT
            cat > "${'$'}tmp" && chmod 644 "${'$'}tmp" || exit 1
            $publish
        """.trimIndent(), content)
        if (!result.isSuccess) throw IOException("Cannot publish templates: storage changed or write failed")
    }

    private fun readOptional(path: String): String = """
        if [ -e '$configDir' ] || [ -L '$configDir' ]; then
            [ ! -L '$configDir' ] && [ -d '$configDir' ] && [ -x '$configDir' ] && ls -a '$configDir' >/dev/null || exit 1
        fi
        if [ -e '$path' ] || [ -L '$path' ]; then
            [ ! -L '$path' ] && [ -f '$path' ] || exit 1
            printf 'present\n'; cat '$path'
        else
            printf 'missing\n'
        fi
    """.trimIndent()

    private companion object {
        const val LEGACY_KEY = "redirect_templates"
        const val INITIALIZED_KEY = "redirect_templates_module_initialized"
    }
}
