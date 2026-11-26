package com.storage.redirect.x.data.repository

import com.google.gson.JsonParseException
import com.google.gson.JsonParser
import com.storage.redirect.x.data.model.AppRedirectConfig
import com.storage.redirect.x.data.model.RedirectTemplate
import com.storage.redirect.x.data.model.StoragePathMapping
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TemplateRulesTest {
    @Test
    fun webUiDocumentRoundTripAndProfileEditPreserveOtherUsersAndFields() {
        val document = """{"templates":[{"id":"tpl-demo","name":"Rules","config":{"users":{
            "0":{"enabled":true,"allowed_real_paths":["Documents"]},
            "10":{"enabled":false,"mapping_mode_only":true,"sandboxed_paths":["Games/*"],
                "read_only_paths":"DCIM","excluded_real_paths":["Download/cache"],
                "path_mappings":[{"request_path":"Download/*","final_path":"Pictures"}],"extra":null}
        }}}]}"""
        val original = RedirectTemplate.parseDocument(document).single()
        assertEquals(listOf(0, 10), original.userIds)
        assertNull(original.profileFor(11))
        val profile = requireNotNull(original.profileFor(10))
        val rules = AppRedirectConfig.fromUserJson("example.app", profile)
        assertFalse(rules.isEnabled)
        assertTrue(rules.isMappingModeOnly)
        assertEquals(listOf("Games/*"), rules.sandboxedPaths)
        assertEquals(listOf("DCIM"), rules.readOnlyPaths)
        assertEquals(listOf(StoragePathMapping("Download/*", "Pictures")), rules.pathMappings)
        profile.addProperty("mapping_mode_only", false)
        val changed = original.withProfile(10, profile)
        val reloaded = RedirectTemplate.parseDocument("""{"templates":[${changed.toJson()}]}""").single()
        assertEquals(original.profileFor(0), reloaded.profileFor(0))
        assertEquals(profile, reloaded.profileFor(10))
        assertTrue(requireNotNull(original.profileFor(10)).get("mapping_mode_only").asBoolean)
    }

    @Test
    fun mergeUpdatesOnlySelectedUserAndRetainsUnrelatedMappingsAndData() {
        val input = obj("""{"revision":1,"users":{
          "0":{"enabled":false,"unrelated":null},
          "10":{"enabled":true,"mapping_mode_only":false,"allowed_real_paths":["Music"],
            "sandboxed_paths":["Games"],"read_only_paths":["Pictures"],"unrelated":null,
            "path_mappings":[{"request_path":"Music/A","final_path":"Tunes","note":"keep"},
                             {"request_path":"Download","final_path":"Old"}]}
        }}""")
        val source = obj("""{"enabled":false,"mapping_mode_only":true,"allowed_real_paths":["Docs"],
          "sandboxed_paths":["Games/*"],"read_only_paths":["DCIM"],"excluded_real_paths":["Docs/cache"],
          "path_mappings":{"download":"Pics","Media/*":"Moved"}}""")
        val before = input.deepCopy()
        val status = TemplateRepository.mergeUserProfile(
            input, source, "example.app", 10, TemplateApplyMode.Merge, supportsBranch = true,
            isSharedUid = false, legacyPathsOnly = false,
        )
        assertEquals(TemplateApplyStatus.Saved, status)
        assertEquals(before.getAsJsonObject("users").get("0"), input.getAsJsonObject("users").get("0"))
        assertEquals(before.get("revision"), input.get("revision"))
        val selected = input.getAsJsonObject("users").getAsJsonObject("10")
        assertTrue(selected.get("unrelated").isJsonNull)
        assertEquals("keep", selected.getAsJsonArray("path_mappings")[0].asJsonObject.get("note").asString)
        val rules = AppRedirectConfig.fromUserJson("example.app", selected)
        assertFalse(rules.isEnabled)
        assertTrue(rules.isMappingModeOnly)
        assertEquals(listOf("Music", "Docs"), rules.allowedRealPaths)
        assertEquals(listOf("Games", "Games/*"), rules.sandboxedPaths)
        assertEquals(listOf("Pictures", "DCIM"), rules.readOnlyPaths)
        assertEquals(listOf("Docs/cache"), TemplateRepository.readPaths(selected, "excluded_real_paths"))
        assertEquals(listOf("Music/A", "download", "Media/*"), rules.pathMappings.map { it.requestPath })
    }

    @Test
    fun replaceClearsKnownRulesButLegacyReplacePreservesIndependentPolicies() {
        val old = obj("""{"allowed_real_paths":["Pictures"],"mapping_mode_only":true,
            "sandboxed_paths":["Games"],"read_only_paths":["DCIM"],"unknown":1}""")
        val legacy = RedirectTemplate.parseDocument("""[{"id":"old","name":"Legacy","allowed_real_paths":["Music"]}]""").single()
        assertTrue(legacy.legacyPathsOnly)
        assertEquals(legacy.profileFor(0), legacy.profileFor(10))
        val afterLegacy = requireNotNull(apply(old, requireNotNull(legacy.profileFor(10)), legacy = true))
        assertTrue(afterLegacy.get("mapping_mode_only").asBoolean)
        assertEquals(old.get("read_only_paths"), afterLegacy.get("read_only_paths"))
        val afterReplace = requireNotNull(apply(old, obj("""{"mapping_mode_only":false,"sandboxed_paths":["Download"]}""")))
        assertFalse(afterReplace.get("mapping_mode_only").asBoolean)
        assertEquals(0, afterReplace.getAsJsonArray("allowed_real_paths").size())
        assertEquals(0, afterReplace.getAsJsonArray("read_only_paths").size())
        assertEquals(listOf("Download"), TemplateRepository.readPaths(afterReplace, "sandboxed_paths"))
        assertEquals(old.get("unknown"), afterReplace.get("unknown"))
    }

    @Test
    fun invalidOrUnsupportedProfileIsNotPartiallyApplied() {
        val input = obj("""{"users":{"0":{"enabled":true},"10":{"mapping_mode_only":true}}}""")
        val before = input.deepCopy()
        val invalidSources = listOf(
            obj("""{"path_mappings":{"Download":"Android/data/other.app/Files"}}"""),
            obj("""{"path_mappings":{"Download":"Android/data/example.app/sdcard/Subdir"}}"""),
            obj("""{"path_mappings":{"From":"To","To":"From"}}"""),
            obj("""{"sandboxed_paths":["Games",false]}"""),
            obj("""{"path_mappings":[{"request_path":"From","final_path":"To","unknown":true}]}"""),
            obj("""{"unknown":true}"""),
        )
        for (source in invalidSources) {
            assertEquals(TemplateApplyStatus.UnsupportedRules, TemplateRepository.mergeUserProfile(
                input, source, "example.app", 10, TemplateApplyMode.Replace, supportsBranch = true,
                isSharedUid = false, legacyPathsOnly = false,
            ))
            assertEquals(before, input)
        }
        val privatePath = obj("""{"path_mappings":{"Download":"Android/data/example.app/Files"}}""")
        assertTrue(apply(obj("{}"), privatePath) != null)
        assertNull(apply(obj("{}"), privatePath, shared = true))
        val wildcard = obj("""{"path_mappings":{"Download/*":"Photos"}}""")
        assertNull(apply(obj("{}"), wildcard, branch = false))
    }

    @Test(expected = JsonParseException::class)
    fun ambiguousUserIdIsNotRetargeted() {
        RedirectTemplate.parseDocument("""{"templates":[{"id":"test","name":"Rules","config":{"users":{"010":{}}}}]}""")
    }

    private fun apply(current: com.google.gson.JsonObject, source: com.google.gson.JsonObject,
                      legacy: Boolean = false, branch: Boolean = true, shared: Boolean = false) =
        TemplateRepository.applyProfile(current, source, "example.app", 10, TemplateApplyMode.Replace, branch, shared, legacy)

    private fun obj(text: String) = JsonParser.parseString(text).asJsonObject
}
