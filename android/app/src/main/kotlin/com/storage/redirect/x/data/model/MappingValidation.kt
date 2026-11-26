package com.storage.redirect.x.data.model

internal enum class MappingProblem {
    Empty, Absolute, Unsafe, PrivatePath, Pattern, Duplicate, SamePath, Cycle, TooDeep, Backend, LegacyConflict
}

internal sealed interface MappingEdit {
    data class Accepted(val mappings: List<StoragePathMapping>) : MappingEdit
    data class Rejected(val problem: MappingProblem) : MappingEdit
}

private const val MAX_MAPPING_DEPTH = 10
private val protectedNames = setOf(".transforms", ".picker_transcoded")
private val placeholders = listOf("\$APP_DATA_DIR", "\${APP_DATA_DIR}", "\$REDIRECT_TARGET",
    "\${REDIRECT_TARGET}", "{app_data_dir}", "{redirect_target}")

internal fun editMapping(
    mappings: List<StoragePathMapping>,
    index: Int?,
    request: String,
    target: String,
    packageName: String,
    userId: Int,
    supportsBranchMappings: Boolean,
    isSharedUid: Boolean,
): MappingEdit {
    val edited = StoragePathMapping(normalize(request), normalize(target))
    validateMappingPath(request, edited.requestPath, packageName, true, supportsBranchMappings, isSharedUid)
        ?.let { return MappingEdit.Rejected(it) }
    validateMappingPath(target, edited.finalPath, packageName, false, supportsBranchMappings, isSharedUid)
        ?.let { return MappingEdit.Rejected(it) }
    if (hasPattern(edited.requestPath) && isAndroidPath(edited.finalPath)) {
        return MappingEdit.Rejected(MappingProblem.Pattern)
    }
    val sourceKey = mappingKey(edited.requestPath, packageName, userId)
    if (sourceKey == mappingKey(edited.finalPath, packageName, userId)) {
        return MappingEdit.Rejected(MappingProblem.SamePath)
    }
    if (mappings.withIndex().any { (i, rule) ->
            i != index && mappingKey(rule.requestPath, packageName, userId) == sourceKey
        }) return MappingEdit.Rejected(MappingProblem.Duplicate)

    val candidate = mappings.toMutableList()
    if (index == null) candidate.add(edited) else candidate[index] = edited
    validateChains(candidate, index ?: mappings.size, packageName, userId, supportsBranchMappings, isSharedUid)?.let {
        return MappingEdit.Rejected(it)
    }
    return MappingEdit.Accepted(candidate)
}

private fun validateMappingPath(
    raw: String,
    path: String,
    packageName: String,
    isSource: Boolean,
    supportsBranch: Boolean,
    isSharedUid: Boolean,
): MappingProblem? {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return MappingProblem.Empty
    if (trimmed.startsWith('/')) return MappingProblem.Absolute
    val parts = path.split('/')
    if (parts.any { it == "." || it == ".." || it.lowercase() in protectedNames } ||
        trimmed.startsWith('!') || trimmed.startsWith('^') || '\u0000' in raw ||
        placeholders.any { it in raw }
    ) return MappingProblem.Unsafe

    if (isAndroidPath(path)) {
        // 只开放已限定包名的外置私有子目录，不触碰包根、沙盒或其它保护目录。
        if (parts.getOrNull(1) != "data" || parts.getOrNull(2) != packageName || parts.size < 4 ||
            parts[0] != "Android" || parts[3].equals("sdcard", ignoreCase = true) ||
            isSharedUid || hasPattern(path)
        ) return MappingProblem.PrivatePath
        if (!isSource && !supportsBranch) return MappingProblem.Backend
    }
    if (hasPattern(path)) {
        // FUSE 的通配映射只匹配请求，返回固定目标，不插值也不保留匹配后的路径后缀。
        if (!isSource || hasPattern(parts.first())) return MappingProblem.Pattern
        if (!supportsBranch) return MappingProblem.Backend
    }
    return null
}

internal fun isPortableMapping(mapping: StoragePathMapping): Boolean =
    listOf(mapping.requestPath, mapping.finalPath).all {
        validateMappingPath(it, normalize(it), "", false, false, true) == null
    }

private fun normalize(path: String): String = path.trim().split('/').filter(String::isNotEmpty).joinToString("/")
private fun hasPattern(path: String): Boolean = path.any { it == '*' || it == '?' }
private fun isAndroidPath(path: String): Boolean = path.substringBefore('/').equals("Android", ignoreCase = true)

private val storageAliasPattern = Regex(
    "^/(?:sdcard|storage/self/primary|storage/emulated/([0-9]+)|data/media/([0-9]+)|" +
        "mnt/user/([0-9]+)/primary|mnt/runtime/(?:default|read|write|full)/emulated/([0-9]+)|" +
        "mnt/(?:user|installer|androidwritable|pass_through)/[0-9]+/emulated/([0-9]+))(?=/|$)"
)

// 已有规则可能来自手写配置。比较别名时用原生的同用户路径，不改写已保存的文本。
@android.annotation.SuppressLint("SdCardPath")
private fun mappingKey(raw: String, packageName: String, userId: Int): String {
    var path = (if (raw.trim().startsWith('/')) "/" else "") + normalize(raw)
    val storage = "/storage/emulated/$userId"
    val app = "/data/user/$userId/$packageName"
    path = path.replace("\${APP_DATA_DIR}", app).replace("\$APP_DATA_DIR", app)
        .replace("\${REDIRECT_TARGET}", "$storage/Android/data/$packageName/sdcard")
        .replace("\$REDIRECT_TARGET", "$storage/Android/data/$packageName/sdcard")
    val storageAlias = storageAliasPattern.find(path)
    if (storageAlias != null) {
        val aliasUser = storageAlias.groupValues.drop(1).firstOrNull(String::isNotEmpty)
        val resolvedUser = if (aliasUser == null || aliasUser == "0") "$userId" else aliasUser
        return ("/storage/emulated/$resolvedUser" + path.substring(storageAlias.value.length)).asciiLowercase()
    }
    for (alias in listOf("/data/data", "/data/user/0")) {
        if (atOrBelow(path, alias)) return ("/data/user/$userId" + path.removePrefix(alias)).asciiLowercase()
    }
    return (if (path.startsWith('/')) path else "$storage/$path").asciiLowercase()
}

private fun String.asciiLowercase(): String = map { if (it in 'A'..'Z') it.lowercaseChar() else it }.joinToString("")
private fun atOrBelow(path: String, root: String): Boolean = path == root || path.startsWith("$root/")
private fun overlaps(first: String, second: String): Boolean = atOrBelow(first, second) || atOrBelow(second, first)
private fun literalPrefix(path: String): String = path.split('/').takeWhile { !hasPattern(it) }.joinToString("/")

private fun validateChains(
    rules: List<StoragePathMapping>, editedIndex: Int, packageName: String, userId: Int,
    supportsBranch: Boolean, isSharedUid: Boolean,
): MappingProblem? {
    val sources = rules.map { literalPrefix(mappingKey(it.requestPath, packageName, userId)) }
    val targets = rules.map { literalPrefix(mappingKey(it.finalPath, packageName, userId)) }
    val edges = sources.indices.map { from -> sources.indices.filter { to -> overlaps(targets[from], sources[to]) } }
    // 新规则不能借旧规则间接到达未开放的路径，也不能让旧规则指向新的私有落点。
    val related = linkedSetOf(editedIndex)
    val pending = ArrayDeque(listOf(editedIndex))
    while (pending.isNotEmpty()) {
        val index = pending.removeFirst()
        for (other in rules.indices) {
            if ((other in edges[index] || index in edges[other]) && related.add(other)) pending.add(other)
        }
    }
    if (related.any { index -> index != editedIndex && !isSafeChainRule(
            rules[index], packageName, userId, supportsBranch, isSharedUid,
        ) }) return MappingProblem.LegacyConflict

    // 上游只有单跳路由：允许多个请求嵌套，但不接受依靠原生链式展开的结果。
    val visiting = BooleanArray(rules.size)
    val heights = IntArray(rules.size)
    fun visit(index: Int, depth: Int): MappingProblem? {
        if (visiting[index]) return MappingProblem.Cycle
        if (depth >= MAX_MAPPING_DEPTH) return MappingProblem.TooDeep
        if (heights[index] != 0) {
            return if (depth + heights[index] > MAX_MAPPING_DEPTH) MappingProblem.TooDeep else null
        }
        visiting[index] = true
        var height = 1
        for (child in edges[index]) {
            visit(child, depth + 1)?.let { return it }
            height = maxOf(height, heights[child] + 1)
        }
        visiting[index] = false
        heights[index] = height
        return null
    }
    for (index in related) visit(index, 0)?.let { return it }
    return if (!supportsBranch && related.any { edges[it].isNotEmpty() }) MappingProblem.Backend else null
}

private fun isSafeChainRule(
    rule: StoragePathMapping, packageName: String, userId: Int, supportsBranch: Boolean, isSharedUid: Boolean,
): Boolean {
    val storage = "/storage/emulated/$userId/"
    fun isSafe(raw: String, isSource: Boolean): Boolean {
        if (placeholders.any { it in raw }) return false
        val path = if (raw.trim().startsWith('/')) {
            // 保留原始文本，用当前用户的规范路径判断旧别名是否仍在边界内。
            val key = mappingKey(raw, packageName, userId)
            if (!key.startsWith(storage)) return false
            val relative = key.removePrefix(storage)
            // 包名须按原大小写验证；不通过别名认可旧的私有路径。
            if (isAndroidPath(relative)) return false
            relative
        } else raw
        return validateMappingPath(path, normalize(path), packageName, isSource, supportsBranch, isSharedUid) == null
    }
    return isSafe(rule.requestPath, true) && isSafe(rule.finalPath, false) &&
        (!hasPattern(rule.requestPath) || !isAndroidPath(rule.finalPath))
}
