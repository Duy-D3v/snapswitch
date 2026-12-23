package com.snapswitch.core

import com.snapswitch.RecentTaskInfo

/**
 * Parses `dumpsys activity recents` output across AOSP Android 11–16 and Xiaomi HyperOS / MIUI.
 *
 * Strictly scopes to the `Visible recent tasks` section whenever that header is present
 * (never scraping excluded/historical `Recent tasks:` entries). Falls back to `Recent tasks:`
 * only when no `Visible recent tasks` header exists.
 * Emits at most one canonical entry per task block, deduplicated by packageName in MRU order.
 */
object RecentsParser {

    const val FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS: Long = 0x00800000L

    val DEFAULT_EXCLUDED_PACKAGES: Set<String> = setOf(
        "com.miui.home",
        "com.mi.android.globallauncher",
        "com.android.systemui",
        "com.android.launcher",
        "com.android.launcher2",
        "com.android.launcher3",
        "com.google.android.apps.nexuslauncher",
        "com.miui.screenrecorder",
        "com.android.settings.intelligence",
        "com.google.android.permissioncontroller",
        "com.android.permissioncontroller",
        "com.android.packageinstaller",
        "com.google.android.packageinstaller",
        "com.snapswitch"
    )

    private val VISIBLE_SECTION_HEADER_REGEX = Regex(
        """^(\s*)Visible\s+recent\s+tasks\b.*:\s*$""",
        RegexOption.IGNORE_CASE
    )
    private val ANY_SECTION_HEADER_REGEX = Regex(
        """^\s*(?:Recent\s+tasks|Persisted\s+recent\s+tasks|Last\s+time|ACTIVITY\s+MANAGER)\b.*$""",
        RegexOption.IGNORE_CASE
    )
    private val RECENT_HEADER_REGEX = Regex(
        """^\s*(?:\*\s*)?(?:Visible\s+recent\s+task|RecentTaskInfo|Recent)\s+#(\d+)\s*:\s*(.*)$""",
        RegexOption.IGNORE_CASE
    )
    private val TASK_ID_HASH_REGEX = Regex("""#(\d+)\b""")
    private val TASK_ID_FIELD_REGEX = Regex("""\btaskId=(\d+)\b""")
    private val ID_FIELD_REGEX = Regex("""\bid=(\d+)\b""")
    private val PERSISTENT_ID_FIELD_REGEX = Regex("""\bpersistentId=(\d+)\b""")

    private val FLAGS_HEX_REGEX = Regex("""\bflg=0x([0-9a-fA-F]+)\b""")
    private val EXCLUDED_BOOL_REGEX = Regex("""\b(?:isExcluded|excludeFromRecents)=true\b""", RegexOption.IGNORE_CASE)
    private val HOME_CATEGORY_REGEX = Regex("""\bcat=\[[^\]]*android\.intent\.category\.HOME[^\]]*]""")
    private val NON_STANDARD_TYPE_REGEX = Regex(
        """\btype=(?:home|recents|assistant|dream)\b|\bACTIVITY_TYPE_(?:HOME|RECENTS|ASSISTANT|DREAM)\b|\btopActivityType=[2345]\b|\bmActivityType=(?:home|recents|assistant|dream)\b""",
        RegexOption.IGNORE_CASE
    )

    private val TOP_ACTIVITY_REGEX = Regex("""\btopActivity=(?:ComponentInfo\{([^}]+)\}|([^\s}]+))""")
    private val REAL_ACTIVITY_REGEX = Regex("""\brealActivity=(?:ComponentInfo\{([^}]+)\}|([^\s}]+))""")
    private val BASE_ACTIVITY_REGEX = Regex("""\bbaseActivity=(?:ComponentInfo\{([^}]+)\}|([^\s}]+))""")
    private val ORIG_ACTIVITY_REGEX = Regex("""\borigActivity=(?:ComponentInfo\{([^}]+)\}|([^\s}]+))""")
    private val CMP_REGEX = Regex("""\bcmp=([^\s}]+)""")
    private val PKG_INTENT_REGEX = Regex("""\bpkg=([a-zA-Z][a-zA-Z0-9_]*(?:\.[a-zA-Z0-9_]+)+)""")
    private val AFFINITY_REGEX = Regex("""\b(?:A|affinity)=(?:\d+:)?([a-zA-Z][a-zA-Z0-9_]*(?:\.[a-zA-Z0-9_]+)+)""")
    private val LAST_ACTIVE_REGEX = Regex("""\blastActiveTime=(\d+)""")
    private val VALID_PACKAGE_REGEX = Regex("""^[a-zA-Z][a-zA-Z0-9_]*(?:\.[a-zA-Z0-9_]+)+$""")

    fun isExcludedPackage(
        packageName: String,
        extraExcluded: Set<String> = emptySet()
    ): Boolean {
        if (packageName.isBlank()) return true
        if (packageName in DEFAULT_EXCLUDED_PACKAGES) return true
        if (packageName in extraExcluded) return true
        if (packageName.startsWith("com.android.launcher")) return true
        return false
    }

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
            if (parsed.packageName in excludedPackages || parsed.packageName.startsWith("com.android.launcher")) {
                continue
            }

            if (!merged.containsKey(parsed.packageName)) {
                if (merged.size >= maxCount) break
                merged[parsed.packageName] = parsed
            }
        }

        return merged.values.toList()
    }

    private fun splitIntoRecentBlocks(output: String): List<String> {
        val lines = output.lines()
        val visibleStartIdx = lines.indexOfFirst { VISIBLE_SECTION_HEADER_REGEX.containsMatchIn(it) }

        val targetLines: List<String> = if (visibleStartIdx >= 0) {
            val headerIndent = VISIBLE_SECTION_HEADER_REGEX.find(lines[visibleStartIdx])
                ?.groupValues?.getOrNull(1)?.length ?: 0
            val scoped = ArrayList<String>()
            var sawTaskBlock = false
            for (i in (visibleStartIdx + 1) until lines.size) {
                val line = lines[i]
                if (line.isBlank()) {
                    if (sawTaskBlock) break
                    continue
                }
                if (ANY_SECTION_HEADER_REGEX.containsMatchIn(line)) break
                val trimmed = line.trimStart()
                val indent = line.length - trimmed.length
                if (!trimmed.startsWith("*") && indent <= headerIndent) break
                if (RECENT_HEADER_REGEX.containsMatchIn(line)) {
                    sawTaskBlock = true
                }
                scoped.add(line)
            }
            scoped
        } else {
            lines
        }

        val blocks = ArrayList<String>()
        var current: StringBuilder? = null

        for (line in targetLines) {
            if (RECENT_HEADER_REGEX.containsMatchIn(line)) {
                current?.let { blocks.add(it.toString()) }
                current = StringBuilder(line).append('\n')
            } else if (current != null) {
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
        if (NON_STANDARD_TYPE_REGEX.containsMatchIn(block)) return null
        if (EXCLUDED_BOOL_REGEX.containsMatchIn(block)) return null
        if (HOME_CATEGORY_REGEX.containsMatchIn(block)) return null
        if (hasExcludeFromRecentsFlag(block)) return null

        val firstLine = block.lineSequence().firstOrNull().orEmpty()
        val taskId = extractTaskId(firstLine, block)

        val realCmp = extractComponent(REAL_ACTIVITY_REGEX, block)
        val baseCmp = extractComponent(BASE_ACTIVITY_REGEX, block)
        val origCmp = extractComponent(ORIG_ACTIVITY_REGEX, block)
        val intentCmp = extractComponent(CMP_REGEX, block)
        val topCmp = extractComponent(TOP_ACTIVITY_REGEX, block)

        val canonicalRaw = realCmp ?: baseCmp ?: origCmp ?: intentCmp ?: topCmp

        val (pkg, component) = if (canonicalRaw != null) {
            val (canonPkg, canonCmp) = parseComponent(canonicalRaw)
            val topParsed = topCmp?.let { parseComponent(it) }
            val chosenCmp = if (topParsed != null && topParsed.first == canonPkg && topParsed.second.isNotBlank()) {
                topParsed.second
            } else {
                canonCmp
            }
            canonPkg to chosenCmp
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

        if (!VALID_PACKAGE_REGEX.matches(pkg)) return null

        val lastActiveTime = LAST_ACTIVE_REGEX.find(block)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: 0L

        return RecentTaskInfo(
            taskId = taskId,
            packageName = pkg,
            componentName = component,
            lastActiveTime = lastActiveTime
        )
    }

    private fun hasExcludeFromRecentsFlag(block: String): Boolean {
        for (match in FLAGS_HEX_REGEX.findAll(block)) {
            val hex = match.groupValues.getOrNull(1) ?: continue
            val value = hex.toLongOrNull(16) ?: continue
            if ((value and FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS) != 0L) {
                return true
            }
        }
        return false
    }

    private fun extractTaskId(headerLine: String, fullBlock: String): Int {
        TASK_ID_FIELD_REGEX.find(fullBlock)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { return it }
        // Look inside the Task{... #123 ...} portion of the header line (after "Recent #N:")
        val afterColon = headerLine.substringAfter(':', "")
        TASK_ID_HASH_REGEX.find(afterColon)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { return it }
        ID_FIELD_REGEX.find(fullBlock)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { return it }
        PERSISTENT_ID_FIELD_REGEX.find(fullBlock)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { return it }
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
