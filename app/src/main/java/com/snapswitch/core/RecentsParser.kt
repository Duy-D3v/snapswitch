package com.snapswitch.core

import com.snapswitch.RecentTaskInfo

/**
 * Parses `dumpsys activity recents` output across AOSP Android 11–16 and Xiaomi HyperOS / MIUI.
 *
 * Scans BOTH `Visible recent task #N:` summary blocks and full `* Recent #N:` blocks,
 * preserving first-seen MRU order and enriching earlier entries with full taskId,
 * componentName, and lastActiveTime details from later blocks for the same package.
 */
object RecentsParser {

    val DEFAULT_EXCLUDED_PACKAGES: Set<String> = setOf(
        "com.miui.home",
        "com.mi.android.globallauncher",
        "com.android.systemui",
        "com.android.launcher3",
        "com.google.android.apps.nexuslauncher",
        "com.miui.securitycenter",
        "com.snapswitch"
    )

    private val RECENT_HEADER_REGEX = Regex(
        """^\s*(?:\*\s*)?(?:Visible\s+recent\s+task|Recent)\s+#(\d+)\s*:\s*(.*)$""",
        RegexOption.IGNORE_CASE
    )
    private val TASK_ID_HASH_REGEX = Regex("""#(\d+)\b""")
    private val TASK_ID_FIELD_REGEX = Regex("""\b(?:taskId|id)=(\d+)\b""")

    private val TOP_ACTIVITY_REGEX = Regex("""\btopActivity=(?:ComponentInfo\{([^}]+)\}|([^\s}]+))""")
    private val REAL_ACTIVITY_REGEX = Regex("""\brealActivity=(?:ComponentInfo\{([^}]+)\}|([^\s}]+))""")
    private val BASE_ACTIVITY_REGEX = Regex("""\bbaseActivity=(?:ComponentInfo\{([^}]+)\}|([^\s}]+))""")
    private val ORIG_ACTIVITY_REGEX = Regex("""\borigActivity=(?:ComponentInfo\{([^}]+)\}|([^\s}]+))""")
    private val CMP_REGEX = Regex("""\bcmp=([^\s}]+)""")
    private val PKG_INTENT_REGEX = Regex("""\bpkg=([a-zA-Z0-9_]+(?:\.[a-zA-Z0-9_]+)+)""")
    private val AFFINITY_REGEX = Regex("""\b(?:A|affinity)=(?:\d+:)?([a-zA-Z0-9_]+(?:\.[a-zA-Z0-9_]+)+)""")
    private val LAST_ACTIVE_REGEX = Regex("""\blastActiveTime=(\d+)""")

    private val HOME_OR_RECENTS_TYPE_REGEX = Regex("""\btype=(?:home|recents)\b|\bACTIVITY_TYPE_(?:HOME|RECENTS)\b""")

    fun parse(
        dumpsysOutput: String,
        maxCount: Int = 40,
        excludedPackages: Set<String> = DEFAULT_EXCLUDED_PACKAGES
    ): List<RecentTaskInfo> {
        if (dumpsysOutput.isBlank() || maxCount <= 0) return emptyList()

        val blocks = splitIntoRecentBlocks(dumpsysOutput)
        val merged = LinkedHashMap<String, RecentTaskInfo>(minOf(maxCount, blocks.size).coerceAtLeast(8))

        for (block in blocks) {
            val parsed = parseBlock(block) ?: continue
            if (parsed.packageName in excludedPackages) continue

            val existing = merged[parsed.packageName]
            if (existing == null) {
                if (merged.size < maxCount) {
                    merged[parsed.packageName] = parsed
                }
            } else {
                // Enrich earlier summary block (e.g., Visible recent tasks) with full fields
                val enrichedTaskId = if (existing.taskId > 0) existing.taskId else parsed.taskId
                val enrichedCmp = if (existing.componentName.isNotBlank()) {
                    existing.componentName
                } else {
                    parsed.componentName
                }
                val enrichedTime = maxOf(existing.lastActiveTime, parsed.lastActiveTime)
                if (enrichedTaskId != existing.taskId ||
                    enrichedCmp != existing.componentName ||
                    enrichedTime != existing.lastActiveTime
                ) {
                    merged[parsed.packageName] = existing.copy(
                        taskId = enrichedTaskId,
                        componentName = enrichedCmp,
                        lastActiveTime = enrichedTime
                    )
                }
            }
        }

        return merged.values.toList()
    }

    private fun splitIntoRecentBlocks(output: String): List<String> {
        val blocks = ArrayList<String>()
        var current: StringBuilder? = null

        for (line in output.lineSequence()) {
            if (RECENT_HEADER_REGEX.containsMatchIn(line)) {
                current?.let { blocks.add(it.toString()) }
                current = StringBuilder(line).append('\n')
            } else if (current != null) {
                // Stop accumulating if we hit a new top-level section header
                if (line.isNotEmpty() && !line[0].isWhitespace() && !line.startsWith("*")) {
                    blocks.add(current.toString())
                    current = null
                } else {
                    current.append(line).append('\n')
                }
            }
        }
        current?.let { blocks.add(it.toString()) }
        return blocks
    }

    private fun parseBlock(block: String): RecentTaskInfo? {
        if (HOME_OR_RECENTS_TYPE_REGEX.containsMatchIn(block)) {
            return null
        }

        val firstLine = block.lineSequence().firstOrNull().orEmpty()
        val taskId = extractTaskId(firstLine, block)

        val rawComponent = extractComponent(TOP_ACTIVITY_REGEX, block)
            ?: extractComponent(REAL_ACTIVITY_REGEX, block)
            ?: extractComponent(BASE_ACTIVITY_REGEX, block)
            ?: extractComponent(ORIG_ACTIVITY_REGEX, block)
            ?: extractComponent(CMP_REGEX, block)

        val (pkg, component) = if (rawComponent != null) {
            parseComponent(rawComponent)
        } else {
            val intentPkg = PKG_INTENT_REGEX.find(block)?.groupValues?.getOrNull(1)
            if (!intentPkg.isNullOrBlank()) {
                intentPkg to ""
            } else {
                val affinityPkg = AFFINITY_REGEX.find(block)?.groupValues?.getOrNull(1)
                if (affinityPkg.isNullOrBlank()) return null
                affinityPkg to ""
            }
        }

        if (pkg.isBlank() || !pkg.contains('.')) return null

        val lastActiveTime = LAST_ACTIVE_REGEX.find(block)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: 0L

        return RecentTaskInfo(
            taskId = taskId,
            packageName = pkg,
            componentName = component,
            lastActiveTime = lastActiveTime
        )
    }

    private fun extractTaskId(headerLine: String, fullBlock: String): Int {
        // First look inside the Task{... #123 ...} portion of the header line (after "Recent #N:")
        val afterColon = headerLine.substringAfter(':', "")
        TASK_ID_HASH_REGEX.find(afterColon)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { return it }
        TASK_ID_FIELD_REGEX.find(fullBlock)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { return it }
        return -1
    }

    private fun extractComponent(regex: Regex, text: String): String? {
        val match = regex.find(text) ?: return null
        val candidate = match.groupValues.drop(1).firstOrNull { it.isNotBlank() }?.trim() ?: return null
        if (candidate == "null" || !candidate.contains('/')) return null
        return candidate
    }

    private fun parseComponent(raw: String): Pair<String, String> {
        val cleaned = raw.trim().trimEnd(',', '}', ')')
        val slashIndex = cleaned.indexOf('/')
        if (slashIndex <= 0) return "" to ""
        val pkg = cleaned.substring(0, slashIndex).trim()
        val cls = cleaned.substring(slashIndex + 1).trim()
        if (pkg.isBlank() || cls.isBlank()) return pkg to ""
        return pkg to "$pkg/$cls"
    }
}
