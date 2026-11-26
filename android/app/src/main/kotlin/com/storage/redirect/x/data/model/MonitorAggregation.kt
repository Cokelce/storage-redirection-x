package com.storage.redirect.x.data.model

// 只聚合显示用的连续重复访问，不合并创建、结果不同或身份不明的事件。
object MonitorAggregation {
    private const val WINDOW_MS = 3000L
    private val repeatable = setOf("READ", "WRITE", "OPEN", "UPDATE")

    fun group(entries: List<FileMonitorEntry>): List<FileMonitorEntry> {
        val result = ArrayList<FileMonitorEntry>(entries.size)
        for (entry in entries) {
            val previous = result.lastOrNull()
            if (previous == null || !canMerge(previous, entry)) {
                result.add(entry)
                continue
            }
            result[result.lastIndex] = previous.copy(
                timeMillis = minOf(previous.timeMillis, entry.timeMillis),
                lastTimeMillis = maxOf(previous.lastTimeMillis, entry.lastTimeMillis),
                count = previous.count + entry.count,
                bytes = previous.bytes + entry.bytes,
                lostRecords = previous.lostRecords + entry.lostRecords,
            )
        }
        return result
    }

    private fun canMerge(a: FileMonitorEntry, b: FileMonitorEntry): Boolean {
        // SRX-R 可能同时记录请求和独立观察；在没有严格配对证据时保留原样。
        if (a.isBranchRecord || b.isBranchRecord || a.hasCreateIntent || b.hasCreateIntent ||
            a.opType !in repeatable || a.opType != b.opType || a.timeMillis <= 0 || b.timeMillis <= 0 ||
            a.resultState != MonitorResultState.SUCCESS || b.resultState != MonitorResultState.SUCCESS ||
            a.uid <= 0 || a.processId <= 0 || a.caller.isBlank() || a.caller == "-") return false
        if (maxOf(a.lastTimeMillis, b.lastTimeMillis) - minOf(a.timeMillis, b.timeMillis) > WINDOW_MS) return false
        return a.packageName == b.packageName && a.processId == b.processId && a.uid == b.uid &&
            a.caller == b.caller && a.path == b.path && a.errorNo == b.errorNo &&
            a.identifyMethod == b.identifyMethod && a.extra == b.extra && a.nativeResult == b.nativeResult
    }
}
