package com.storage.redirect.x.data.model

import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MappingValidationTest {
    private val owner = "com.example.owner"
    private val privatePath = "Android/data/$owner/cache"

    private fun edit(
        source: String, target: String, old: List<StoragePathMapping> = emptyList(),
        index: Int? = null, branch: Boolean = true, shared: Boolean = false,
    ) = editMapping(old, index, source, target, owner, 10, branch, shared)

    @Test fun nestedRequestsAndEditKeepUntouchedRules() {
        val old = listOf(StoragePathMapping("Download/A", "Pictures/A"))
        val added = edit(" Download//A/child/ ", "Documents/B", old) as MappingEdit.Accepted
        assertEquals(old + StoragePathMapping("Download/A/child", "Documents/B"), added.mappings)
        val changed = edit("Download/A/child", "Documents/C", added.mappings, 1) as MappingEdit.Accepted
        assertEquals(old + StoragePathMapping("Download/A/child", "Documents/C"), changed.mappings)
    }

    @Test fun wildcardIsBranchOnlyAndMapsToFixedPublicTarget() {
        assertTrue(edit("Download/a?*.tmp", "Documents/fixed") is MappingEdit.Accepted)
        assertEquals(MappingEdit.Rejected(MappingProblem.Backend), edit("Download/a*", "Documents/fixed", branch = false))
        assertEquals(MappingEdit.Rejected(MappingProblem.Pattern), edit("Download/a*", "Documents/*"))
        assertEquals(MappingEdit.Rejected(MappingProblem.Pattern), edit("*/data/x", "Documents/fixed"))
        assertEquals(MappingEdit.Rejected(MappingProblem.Pattern), edit("Download/a*", privatePath))
    }

    @Test fun onlyOwnExternalSubdirectoriesPassPrivateChecks() {
        assertTrue(edit(privatePath, "Download/cache") is MappingEdit.Accepted)
        assertTrue(edit("Download/cache", privatePath) is MappingEdit.Accepted)
        assertEquals(MappingEdit.Rejected(MappingProblem.Backend), edit("Download/cache", privatePath, branch = false))
        for (path in listOf("Android", "Android/data", "Android/data/$owner", "Android/data/$owner/sdcard/x",
            "Android/data/com.other/cache", "android/DaTa/com.other/cache", "Android/media/com.other/cache",
            "Android/obb/com.other/cache", "Android/data/$owner/c*")) {
            assertEquals(path, MappingEdit.Rejected(MappingProblem.PrivatePath), edit(path, "Download/cache"))
            assertEquals(path, MappingEdit.Rejected(MappingProblem.PrivatePath), edit("Download/cache", path))
        }
        assertEquals(MappingEdit.Rejected(MappingProblem.PrivatePath), edit(privatePath, "Download/cache", shared = true))
        for (path in listOf("/data/user/10/$owner/cache", "/sdcard/Android/data/com.other/cache", "/proc/self")) {
            assertEquals(MappingEdit.Rejected(MappingProblem.Absolute), edit(path, "Download/cache"))
        }
        for (path in listOf("A/../B", "A/./B", "A/\u0000B", "A/.transforms/x", "A/.picker_transcoded/x",
            "\$APP_DATA_DIR/cache", "\${REDIRECT_TARGET}/cache", "!A", "^A")) {
            assertEquals(MappingEdit.Rejected(MappingProblem.Unsafe), edit(path, "Download/cache"))
        }
    }

    @Test fun detectsDuplicatesCyclesAndDepthWithoutChangingSourceRules() {
        val old = listOf(StoragePathMapping("/sdcard/Download/A", "Documents/B"))
        assertEquals(MappingEdit.Rejected(MappingProblem.Duplicate), edit("download//a", "Pictures/C", old))
        assertEquals(MappingEdit.Rejected(MappingProblem.Cycle), edit("Documents/B/x", "Download/A", old))
        assertEquals(MappingEdit.Rejected(MappingProblem.SamePath), edit("Download/A", "download/a"))
        val chain = (0..8).map { StoragePathMapping("Dir$it", "Dir${it + 1}") }
        assertTrue(edit("Dir9", "Dir10", chain) is MappingEdit.Accepted)
        assertEquals(MappingEdit.Rejected(MappingProblem.TooDeep),
            edit("Dir10", "Dir11", chain + StoragePathMapping("Dir9", "Dir10")))
        assertEquals(MappingEdit.Rejected(MappingProblem.Backend),
            edit("Documents/B", "Pictures/C", old, branch = false))
    }

    @Test fun legacyRulesStayIntactButCannotBecomeIndirectPrivateTargets() {
        val old = listOf(StoragePathMapping("/mnt/pass_through/0/emulated/0/Existing", "Android/data/com.other/cache"))
        assertEquals(MappingEdit.Rejected(MappingProblem.LegacyConflict), edit("Download/A", "Existing", old))
        assertEquals(MappingEdit.Rejected(MappingProblem.Duplicate), edit("Existing", "Pictures/B", old))
        val accepted = edit("Music/from", "Documents/to", old) as MappingEdit.Accepted
        assertEquals(old.single(), accepted.mappings.first())
    }

    @Test fun arrayAndObjectPersistenceDoNotFilterExistingRules() {
        val user = JsonParser.parseString("""{"path_mappings":[
          {"request_path":"A/*","final_path":"B","metadata":"keep"},
          {"request_path":"A/*","final_path":"C"},
          {"request_path":"/data/user/10/$owner/cache","final_path":"Android/data/$owner/cache"}
        ]}""").asJsonObject
        val app = AppRedirectConfig.fromUserJson(owner, user)
        val config = RedirectConfig().updateAppConfig(app)
        val reenabled = config.removeApp(owner).addApp(owner).addAllowedRealPath(owner, "Music")
        assertEquals(app.pathMappings, reenabled.getAppConfig(owner)?.pathMappings)
        assertEquals(app.pathMappings, AppRedirectConfig.fromUserJson(owner, app.toUserJson()).pathMappings)
        val edited = app.pathMappings + StoragePathMapping("DCIM", "Pictures/Mapped")
        assertTrue(AppRedirectConfig.writeMappings(user, edited))
        assertEquals(edited, AppRedirectConfig.fromUserJson(owner, user).pathMappings)
        assertEquals("keep", user.getAsJsonArray("path_mappings")[0].asJsonObject.get("metadata").asString)
        val obj = JsonParser.parseString("""{"path_mappings":{"A/*":"B","A/Child":"C"}}""").asJsonObject
        val before = obj.deepCopy()
        assertTrue(AppRedirectConfig.writeMappings(obj, AppRedirectConfig.fromUserJson(owner, obj).pathMappings))
        assertEquals(before, obj)
    }

    @Test fun mappingWriteRefusesToOverwriteUnrecognizedEntries() {
        val user = JsonParser.parseString("""{"path_mappings":[{"request_path":"A","final_path":"B"},{"other":1}]}""").asJsonObject
        val before = user.deepCopy()
        assertFalse(AppRedirectConfig.writeMappings(user, listOf(StoragePathMapping("A", "C"))))
        assertEquals(before, user)
    }
}
