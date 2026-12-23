package com.snapswitch.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RecentsParserTest {

    @Test
    fun parsesHyperOsAndroid14To16DumpsysRecents() {
        val hyperOsDumpsys = """
            ACTIVITY MANAGER RECENT TASKS (dumpsys activity recents)
            mRecentsUid=10142
            mRecentsComponent=ComponentInfo{com.miui.home/com.miui.home.recents.RecentsActivity}
            Recent tasks:
              * Recent #0: Task{a1b2c3d #512 type=standard A=10256:com.android.chrome U=0 visible=true visibleRequested=true mode=fullscreen translucent=false sz=1}
                mBounds=Rect(0, 0 - 2560, 1600)
                topActivity=ComponentInfo{com.android.chrome/org.chromium.chrome.browser.ChromeTabbedActivity}
                realActivity=ComponentInfo{com.android.chrome/com.google.android.apps.chrome.Main}
                lastActiveTime=1734829100421
              * Recent #1: Task{e4f5a6b #508 type=home A=10142:com.miui.home U=0 visible=false mode=fullscreen sz=1}
                realActivity=ComponentInfo{com.miui.home/com.miui.home.launcher.Launcher}
                lastActiveTime=1734829050000
              * Recent #2: Task{1234567 #499 type=standard A=10311:md.obsidian U=0 visible=false mode=fullscreen sz=1}
                topActivity=ComponentInfo{md.obsidian/md.obsidian.MainActivity}
                realActivity=ComponentInfo{md.obsidian/.MainActivity}
                lastActiveTime=1734828990123
              * Recent #3: Task{89abcde #495 type=standard A=10100:com.mi.android.globallauncher U=0 visible=false mode=fullscreen sz=1}
                realActivity=ComponentInfo{com.mi.android.globallauncher/com.miui.home.launcher.Launcher}
              * Recent #4: Task{2468ace #487 type=standard A=10290:com.termux U=0 visible=false mode=fullscreen sz=1}
                realActivity=com.termux/.app.TermuxActivity
                baseIntent=Intent { act=android.intent.action.MAIN cat=[android.intent.category.LAUNCHER] flg=0x10200000 cmp=com.termux/.app.TermuxActivity }
                lastActiveTime=1734828700000
              * Recent #5: Task{13579bd #480 type=standard A=10256:com.android.chrome U=0 visible=false mode=fullscreen sz=1}
                topActivity=ComponentInfo{com.android.chrome/org.chromium.chrome.browser.ChromeTabbedActivity}
              * Recent #6: Task{f0e1d2c #470 type=standard A=10399:com.snapswitch U=0 visible=false mode=fullscreen sz=1}
                realActivity=ComponentInfo{com.snapswitch/com.snapswitch.ui.MainActivity}
              * Recent #7: Task{369cf25 #462 type=standard A=10045:com.android.systemui U=0 visible=false mode=fullscreen sz=1}
                realActivity=ComponentInfo{com.android.systemui/.recents.RecentsActivity}
              * Recent #8: Task{778899a #455 type=standard A=10281:com.google.android.youtube U=0 visible=false mode=fullscreen sz=1}
                baseIntent=Intent { act=android.intent.action.MAIN flg=0x10200000 cmp=com.google.android.youtube/.app.honeycomb.Shell${'$'}HomeActivity }
                lastActiveTime=1734828100000
        """.trimIndent()

        val parsed = RecentsParser.parse(hyperOsDumpsys, maxCount = 8)

        assertEquals(4, parsed.size)

        assertEquals(512, parsed[0].taskId)
        assertEquals("com.android.chrome", parsed[0].packageName)
        assertEquals("com.android.chrome/org.chromium.chrome.browser.ChromeTabbedActivity", parsed[0].componentName)
        assertEquals(1734829100421L, parsed[0].lastActiveTime)

        assertEquals(499, parsed[1].taskId)
        assertEquals("md.obsidian", parsed[1].packageName)
        assertEquals("md.obsidian/md.obsidian.MainActivity", parsed[1].componentName)

        assertEquals(487, parsed[2].taskId)
        assertEquals("com.termux", parsed[2].packageName)
        assertEquals("com.termux/.app.TermuxActivity", parsed[2].componentName)

        assertEquals(455, parsed[3].taskId)
        assertEquals("com.google.android.youtube", parsed[3].packageName)
        assertEquals(
            "com.google.android.youtube/.app.honeycomb.Shell\$HomeActivity",
            parsed[3].componentName
        )
    }

    @Test
    fun parsesAospAndroid13And15Variations() {
        val aospDumpsys = """
            ACTIVITY MANAGER RECENT TASKS (dumpsys activity recents)
              * Recent #0: TaskRecord{9a8b7c6 #88 A=com.Slack U=0 StackId=1 sz=1}
                realActivity=com.Slack/.ui.HomeActivity
                lastActiveTime=900100
              * Recent #1: Task{5d4e3f2 id=91 type=standard A=10188:org.mozilla.firefox U=0 sz=2}
                origActivity=org.mozilla.firefox/.App
                baseIntent=Intent { act=android.intent.action.MAIN cmp=org.mozilla.firefox/org.mozilla.fenix.HomeActivity }
              * Recent #2: Task{1112223 taskId=94 ACTIVITY_TYPE_STANDARD A=10200:com.spotify.music U=0}
                topActivity=com.spotify.music/com.spotify.music.MainActivity
              * Recent #3: Task{4445556 #99 ACTIVITY_TYPE_HOME A=10010:com.custom.launcher U=0}
                realActivity=com.custom.launcher/.Home
              * Recent #4: Task{7778889 #105 type=standard A=10250:com.notion.id U=0}
                affinity=10250:com.notion.id
        """.trimIndent()

        val parsed = RecentsParser.parse(aospDumpsys, maxCount = 10)

        assertEquals(4, parsed.size)
        assertEquals(88, parsed[0].taskId)
        assertEquals("com.Slack", parsed[0].packageName)
        assertEquals("com.Slack/.ui.HomeActivity", parsed[0].componentName)

        assertEquals(91, parsed[1].taskId)
        assertEquals("org.mozilla.firefox", parsed[1].packageName)
        assertEquals("org.mozilla.firefox/.App", parsed[1].componentName)

        assertEquals(94, parsed[2].taskId)
        assertEquals("com.spotify.music", parsed[2].packageName)
        assertEquals("com.spotify.music/com.spotify.music.MainActivity", parsed[2].componentName)

        assertEquals(105, parsed[3].taskId)
        assertEquals("com.notion.id", parsed[3].packageName)
        assertEquals("", parsed[3].componentName)
    }

    @Test
    fun respectsMaxCountAndHandlesEmptyInput() {
        assertTrue(RecentsParser.parse("", maxCount = 8).isEmpty())
        assertTrue(RecentsParser.parse("No tasks here", maxCount = 8).isEmpty())

        val sample = """
              * Recent #0: Task{a #1 type=standard}
                realActivity=com.app.one/.Main
              * Recent #1: Task{b #2 type=standard}
                baseActivity=ComponentInfo{com.app.two/com.app.two.HomeActivity}
              * Recent #2: Task{c #3 type=standard}
                realActivity=com.app.three/.Main
        """.trimIndent()

        val limited = RecentsParser.parse(sample, maxCount = 2)
        assertEquals(2, limited.size)
        assertEquals("com.app.one", limited[0].packageName)
        assertEquals("com.app.two", limited[1].packageName)
        assertEquals("com.app.two/com.app.two.HomeActivity", limited[1].componentName)
    }

    @Test
    fun parsesFullHyperOsVisiblePlusRecentSectionsWithEnrichment() {
        val fullHyperOsDumpsys = """
            ACTIVITY MANAGER RECENT TASKS (dumpsys activity recents)
            mRecentsUid=10142
            mRecentsComponent=ComponentInfo{com.miui.home/com.miui.home.recents.RecentsActivity}
            Visible recent tasks (most recent first):
              * Visible recent task #0: Task{100001 #601 type=standard A=10301:com.google.android.apps.antigravity U=0 sz=1}
                pkg=com.google.android.apps.antigravity
              * Visible recent task #1: Task{100002 #602 type=standard A=10111:com.miui.gallery U=0 sz=1}
                pkg=com.miui.gallery
              * Visible recent task #2: Task{100003 #603 type=standard A=10302:com.example.universalinstaller U=0 sz=1}
                pkg=com.example.universalinstaller
              * Visible recent task #3: Task{100004 #604 type=standard A=10303:io.github.sds100.keymapper U=0 sz=1}
                pkg=io.github.sds100.keymapper
              * Visible recent task #4: Task{100005 #605 type=standard A=10256:com.android.chrome U=0 sz=1}
                pkg=com.android.chrome
              * Visible recent task #5: Task{100006 #606 type=standard A=10304:com.github.android U=0 sz=1}
                pkg=com.github.android
            Recent tasks:
              * Recent #0: Task{100001 #601 type=standard A=10301:com.google.android.apps.antigravity U=0 visible=true sz=1}
                topActivity=ComponentInfo{com.google.android.apps.antigravity/.MainActivity}
                lastActiveTime=1734829999000
              * Recent #1: Task{100002 #602 type=standard A=10111:com.miui.gallery U=0 visible=false sz=1}
                realActivity=ComponentInfo{com.miui.gallery/.activity.HomePageActivity}
                lastActiveTime=1734829980000
              * Recent #2: Task{100000 #599 type=home A=10142:com.miui.home U=0 visible=false sz=1}
                realActivity=ComponentInfo{com.miui.home/com.miui.home.launcher.Launcher}
              * Recent #3: Task{100003 #603 type=standard A=10302:com.example.universalinstaller U=0 visible=false sz=1}
                realActivity=com.example.universalinstaller/.InstallActivity
                lastActiveTime=1734829970000
              * Recent #4: Task{100004 #604 type=standard A=10303:io.github.sds100.keymapper U=0 visible=false sz=1}
                topActivity=ComponentInfo{io.github.sds100.keymapper/.BaseActivity}
                lastActiveTime=1734829960000
              * Recent #5: Task{100005 #605 type=standard A=10256:com.android.chrome U=0 visible=false sz=1}
                topActivity=ComponentInfo{com.android.chrome/org.chromium.chrome.browser.ChromeTabbedActivity}
                lastActiveTime=1734829950000
              * Recent #6: Task{100006 #606 type=standard A=10304:com.github.android U=0 visible=false sz=1}
                topActivity=ComponentInfo{com.github.android/.main.MainActivity}
                lastActiveTime=1734829940000
              * Recent #7: Task{100007 #607 type=standard A=10399:com.snapswitch U=0 visible=false sz=1}
                realActivity=ComponentInfo{com.snapswitch/com.snapswitch.ui.MainActivity}
              * Recent #8: Task{100008 #608 type=standard A=10290:com.termux U=0 visible=false sz=1}
                baseIntent=Intent { act=android.intent.action.MAIN cmp=com.termux/.app.TermuxActivity }
                lastActiveTime=1734829930000
              * Recent #9: Task{100009 #609 type=standard A=10305:com.google.android.apps.bard U=0 visible=false sz=1}
                realActivity=ComponentInfo{com.google.android.apps.bard/.shellapp.BardEntryPointActivity}
                lastActiveTime=1734829920000
        """.trimIndent()

        val parsed = RecentsParser.parse(fullHyperOsDumpsys)

        assertEquals(6, parsed.size)
        assertEquals(
            listOf(
                "com.google.android.apps.antigravity",
                "com.miui.gallery",
                "com.example.universalinstaller",
                "io.github.sds100.keymapper",
                "com.android.chrome",
                "com.github.android"
            ),
            parsed.map { it.packageName }
        )

        // Verify strictly scoped to Visible recent tasks (never leaks Recent tasks: history)
        assertEquals(601, parsed[0].taskId)
        assertEquals("", parsed[0].componentName)
    }

    @Test
    fun parsesOnlyVisibleRecentTasksWhenSectionExistsAndIgnoresGhostHistory() {
        val dumpsys = """
            ACTIVITY MANAGER RECENT TASKS (dumpsys activity recents)
            mRecentsUid=10142
            mRecentsComponent=ComponentInfo{com.miui.home/com.miui.home.recents.RecentsActivity}
            Visible recent tasks (most recent first):
              * RecentTaskInfo #0: id=901 userId=0 hasTask=true lastActiveTime=990000
                baseIntent=Intent { act=android.intent.action.MAIN cat=[android.intent.category.LAUNCHER] flg=0x10200000 cmp=com.miui.gallery/.activity.HomePageActivity }
                topActivity=ComponentInfo{com.miui.gallery/.activity.HomePageActivity}
                realActivity=ComponentInfo{com.miui.gallery/.activity.HomePageActivity}
              * RecentTaskInfo #1: id=902 userId=0 hasTask=true lastActiveTime=980000
                baseIntent=Intent { act=android.intent.action.MAIN flg=0x10200000 cmp=com.google.android.apps.adm/.activities.MainActivity }
                realActivity=ComponentInfo{com.google.android.apps.adm/.activities.MainActivity}
              * RecentTaskInfo #2: id=903 userId=0 hasTask=true lastActiveTime=970000
                baseIntent=Intent { act=android.intent.action.MAIN flg=0x10200000 cmp=com.mi.android.globalFileexplorer/.FileExplorerTabActivity }
                realActivity=ComponentInfo{com.mi.android.globalFileexplorer/.FileExplorerTabActivity}
              * RecentTaskInfo #3: id=904 userId=0 hasTask=true lastActiveTime=960000
                baseIntent=Intent { act=android.intent.action.MAIN flg=0x10200000 cmp=com.google.android.googlequicksearchbox/.SearchActivity }
                realActivity=ComponentInfo{com.google.android.googlequicksearchbox/.SearchActivity}

            Recent tasks:
              * Recent #0: Task{a1 #901 type=standard A=10111:com.miui.gallery U=0}
                realActivity=ComponentInfo{com.miui.gallery/.activity.HomePageActivity}
              * Recent #1: Task{a2 #880 type=standard A=10111:com.miui.gallery U=0}
                realActivity=ComponentInfo{com.miui.gallery/.activity.ExternalPhotoPageActivity}
              * Recent #2: Task{a3 #870 type=standard A=10199:com.miui.screenrecorder U=0}
                realActivity=ComponentInfo{com.miui.screenrecorder/.activity.HomeActivity}
              * Recent #3: Task{a4 #860 type=standard A=1000:com.android.admt U=0}
                realActivity=ComponentInfo{com.android.admt/.MainActivity}
              * Recent #4: Task{a5 #850 type=standard A=1001:com.android.imsservice U=0}
                realActivity=ComponentInfo{com.android.imsservice/.ImsActivity}
              * Recent #5: Task{a6 #840 type=standard A=10123:com.google.android.googlequicksearchbox U=0}
                baseIntent=Intent { flg=0x10800000 cmp=com.google.android.googlequicksearchbox/.AssistantActivity }
        """.trimIndent()

        val parsed = RecentsParser.parse(dumpsys, maxCount = 20)
        assertEquals(
            listOf(
                "com.miui.gallery",
                "com.google.android.apps.adm",
                "com.mi.android.globalFileexplorer",
                "com.google.android.googlequicksearchbox"
            ),
            parsed.map { it.packageName }
        )
        assertEquals(listOf(901, 902, 903, 904), parsed.map { it.taskId })
    }

    @Test
    fun rejectsExcludedFromRecentsFlagBit0x00800000AndNonStandardTypes() {
        val dumpsys = """
            ACTIVITY MANAGER RECENT TASKS (dumpsys activity recents)
            Recent tasks:
              * Recent #0: Task{a #101 type=standard}
                baseIntent=Intent { act=android.intent.action.MAIN flg=0x00800000 cmp=com.example.excl1/.Main }
                realActivity=com.example.excl1/.Main
              * Recent #1: Task{b #102 type=standard}
                baseIntent=Intent { act=android.intent.action.MAIN flg=0x10800000 cmp=com.example.excl2/.Main }
                realActivity=com.example.excl2/.Main
              * Recent #2: Task{c #103 type=standard}
                baseIntent=Intent { act=android.intent.action.MAIN flg=0x80800000 cmp=com.example.excl3/.Main }
                realActivity=com.example.excl3/.Main
              * Recent #3: Task{d #104 type=standard isExcluded=true}
                realActivity=com.example.excl4/.Main
              * Recent #4: Task{e #105 type=standard}
                baseIntent=Intent { act=android.intent.action.MAIN cat=[android.intent.category.HOME] flg=0x10200000 cmp=com.example.homeapp/.Home }
              * Recent #5: Task{f #106 type=assistant}
                realActivity=com.example.assistant/.Assist
              * Recent #6: Task{g #107 type=recents}
                realActivity=com.example.recents/.Recents
              * Recent #7: Task{h #108 type=dream}
                realActivity=com.example.dream/.Dream
              * Recent #8: Task{i #109 type=home}
                realActivity=com.example.home2/.Home
              * Recent #9: Task{j #110 type=standard}
                baseIntent=Intent { act=android.intent.action.MAIN flg=0x10200000 cmp=com.example.valid/.Main }
                realActivity=com.example.valid/.Main
        """.trimIndent()

        val parsed = RecentsParser.parse(dumpsys, maxCount = 20)
        assertEquals(listOf("com.example.valid"), parsed.map { it.packageName })
        assertEquals(110, parsed[0].taskId)
    }

    @Test
    fun extractsSingleCanonicalEntryPerRecentTaskInfoEvenWithMultipleActivitiesOnOneLine() {
        val dumpsys = """
            Visible recent tasks (most recent first):
              * RecentTaskInfo #0: id=321 baseIntent=Intent { flg=0x10200000 cmp=com.miui.gallery/.activity.HomePageActivity } topActivity=ComponentInfo{com.google.android.gms/.auth.LoginActivity} realActivity=ComponentInfo{com.miui.gallery/.activity.HomePageActivity}
              * RecentTaskInfo #1: id=322 baseIntent=Intent { flg=0x10200000 cmp=com.miui.gallery/.activity.PhotoPageActivity } topActivity=ComponentInfo{com.miui.gallery/.activity.PhotoPageActivity} realActivity=ComponentInfo{com.miui.gallery/.activity.PhotoPageActivity}
              * RecentTaskInfo #2: id=323 baseIntent=Intent { flg=0x10200000 cmp=com.google.android.apps.docs/.app.NewMainProxyActivity } topActivity=ComponentInfo{com.google.android.apps.docs/.editor.DocActivity} realActivity=ComponentInfo{com.google.android.apps.docs/.app.NewMainProxyActivity}
        """.trimIndent()

        val parsed = RecentsParser.parse(dumpsys, maxCount = 20)
        assertEquals(2, parsed.size)
        assertEquals("com.miui.gallery", parsed[0].packageName)
        assertEquals(321, parsed[0].taskId)
        assertEquals("com.miui.gallery/.activity.HomePageActivity", parsed[0].componentName)
        assertEquals("com.google.android.apps.docs", parsed[1].packageName)
        assertEquals("com.google.android.apps.docs/.editor.DocActivity", parsed[1].componentName)
    }

    @Test
    fun excludesLaunchersAndSystemUtilitiesButAllowsNonExcludedSecurityCenter() {
        val dumpsys = """
            Visible recent tasks (most recent first):
              * RecentTaskInfo #0: id=10 realActivity=ComponentInfo{com.miui.home/.launcher.Launcher}
              * RecentTaskInfo #1: id=11 realActivity=ComponentInfo{com.miui.screenrecorder/.HomeActivity}
              * RecentTaskInfo #2: id=12 realActivity=ComponentInfo{com.android.launcher5/.Home}
              * RecentTaskInfo #3: id=13 realActivity=ComponentInfo{com.google.android.permissioncontroller/.Main}
              * RecentTaskInfo #4: id=14 realActivity=ComponentInfo{com.android.packageinstaller/.Install}
              * RecentTaskInfo #5: id=15 flg=0x10200000 realActivity=ComponentInfo{com.miui.securitycenter/.Main}
              * RecentTaskInfo #6: id=16 flg=0x10800000 realActivity=ComponentInfo{com.miui.securitycenter/.Hidden}
              * RecentTaskInfo #7: id=17 flg=0x10200000 realActivity=ComponentInfo{com.snapswitch/.ui.MainActivity}
        """.trimIndent()

        val parsed = RecentsParser.parse(dumpsys, maxCount = 20)
        assertEquals(listOf("com.miui.securitycenter"), parsed.map { it.packageName })
        assertEquals(15, parsed[0].taskId)
    }

    @Test
    fun returnsEmptyWhenVisibleSectionExistsWithNoValidUserTasks() {
        val dumpsys = """
            Visible recent tasks (most recent first):
              * Visible recent task #0: Task{a #10 type=home A=10142:com.miui.home U=0}
                pkg=com.miui.home

            Recent tasks:
              * Recent #0: Task{b #20 type=standard A=10199:com.miui.screenrecorder U=0}
                realActivity=ComponentInfo{com.miui.screenrecorder/.activity.HomeActivity}
        """.trimIndent()

        val parsed = RecentsParser.parse(dumpsys, maxCount = 20)
        assertTrue(parsed.isEmpty())
    }
}
