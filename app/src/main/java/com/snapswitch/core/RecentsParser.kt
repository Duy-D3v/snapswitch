package com.snapswitch.core

import com.snapswitch.RecentTaskInfo

/**
 * Parses `dumpsys activity recents` output across AOSP Android 11–16 and Xiaomi HyperOS / MIUI.
 *
 * Supported activity patterns:
 * - `topActivity=ComponentInfo{pkg/act}` and `topActivity=pkg/act`
 * - `realActivity=ComponentInfo{pkg/act}` and `realActivity=pkg/act`
 * - `origActivity=ComponentInfo{pkg/act}` and `origActivity=pkg/act`
 * - `cmp=pkg/act` (inside baseIntent / intent)
 * - `A=10xxx:pkg` / `affinity=10xxx:pkg` as last-resort package fallback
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

    private val RECENT_HEADER_REGEX = Regex("""^\s*\*?\s*Recent\s+#(\d+)\s*:\s*(.*)$""")
    private val TASK_ID_HASH_REGEX = Regex("""#(\d+)\b""")
    private val TASK_ID_FIELD_REGEX = Regex("""\b(?:taskId|id)=(\d+)\b""")

    private val TOP_ACTIVITY_REGEX = Regex("""\btopActivity=(?:ComponentInfo\{([^}]+)\}|([^\s}]+))""")
    private val REAL_ACTIVITY_REGEX = Regex("""\brealActivity=(?:ComponentInfo\{([^}]+)\}|([^\s}]+))""")
    private val BASE_ACTIVITY_REGEX = Regex("""\bbaseActivity=(?:ComponentInfo\{([^}]+)\}|([^\s}]+))""")
    private val ORIG_ACTIVITY_REGEX = Regex("""\borigActivity=(?:ComponentInfo\{([^}]+)\}|([^\s}]+))""")
    private val CMP_REGEX = Regex("""\bcmp=([^\s}]+)""")
    private val AFFINITY_REGEX = Regex("""\b(?:A|affinity)=(?:\d+:)?([a-zA-Z0-9_]+(?:\.[a-zA-Z0-9_]+)+)""")
    private val LAST_ACTIVE_REGEX = Regex("""\blastActiveTime=(\d+)""")

    private val HOME_OR_RECENTS_TYPE_REGEX = Regex("""\btype=(?:home|recents)\b|\bACTIVITY_TYPE_(?:HOME|RECENTS)\b""")

    fun parse(
        dumpsysOutput: String,
        maxCount: Int = 20,
        excludedPackages: Set<String> = DEFAULT_EXCLUDED_PACKAGES
    ): List<RecentTaskInfo> {
        if (dumpsysOutput.isBlank() || maxCount <= 0) return emptyList()

        val blocks = splitIntoRecentBlocks(dumpsysOutput)
        val result = ArrayList<RecentTaskInfo>(minOf(maxCount, blocks.size))
        val seenPackages = HashSet<String>(maxCount * 2)

        for (block in blocks) {
            if (result.size >= maxCount) break
            val parsed = parseBlock(block) ?: continue
            if (parsed.packageName in excludedPackages) continue
            if (!seenPackages.add(parsed.packageName)) continue
            result.add(parsed)
        }

        return result
    }

    private fun splitIntoRecentBlocks(output: String): List<String> {
        val blocks = ArrayList<String>()
        var current: StringBuilder? = null

        for (line in output.lineSequence()) {
            if (RECENT_HEADER_REGEX.containsMatchIn(line)) {
                current?.let { blocks.add(it.toString()) }
                current = StringBuilder(line).append('\n')
            } else if (current != null) {
                // Stop accumulating if we leave the recents section for an unrelated top-level section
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
            val affinityPkg = AFFINITY_REGEX.find(block)?.groupValues?.getOrNull(1)
            if (affinityPkg.isNullOrBlank()) return null
            affinityPkg to ""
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
