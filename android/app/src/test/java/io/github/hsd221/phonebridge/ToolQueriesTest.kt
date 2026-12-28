package io.github.hsd221.phonebridge

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ToolQueriesTest {
    private val app = "com.example.app"
    private fun node() = JSONObject().put("nodeId", "snapshot:5").put("packageName", app)
        .put("className", "android.widget.Button").put("text", "Continue").put("description", "Continue")
        .put("viewId", "$app:id/next").put("bounds", JSONArray("[1,2,30,40]"))
        .put("enabled", true).put("clickable", true).put("longClickable", false).put("editable", false)
        .put("scrollable", false).put("focused", false).put("password", false)

    @Test fun standaloneAndBatchSelectorsUseUtf16AndRejectWhitespace() {
        for ((tool, field, max) in listOf(
            Triple("phone_ui", "query", 200), Triple("phone_apps", "query", 200),
            Triple("phone_tap", "target", 200), Triple("phone_input", "target", 200),
            Triple("phone_tap", "nodeId", 100), Triple("phone_input", "nodeId", 100),
            Triple("phone_input", "text", 10000), Triple("phone_set_clipboard", "text", 10000),
        )) {
            val args = JSONObject()
            if (tool == "phone_tap" || tool == "phone_input") args.put("packageName", app)
            if (tool == "phone_input") args.put("text", "")
            val exact = "𠮷".repeat(max / 2)
            validateToolArguments(tool, args.put(field, exact))
            val invalid = mutableListOf(exact + "a")
            if (field == "target" || field == "query") invalid.addAll(listOf("\u001c", "\u001f\t\uFEFF", "\u00a0\u3000", "\uFEFF"))
            for (value in invalid) {
                args.put(field, value)
                assertEquals("INVALID_ARGUMENT", assertThrows(ToolFailure::class.java) { validateToolArguments(tool, args) }.code)
                val step = JSONObject().put("tool", tool).put("args", args)
                assertEquals(1, assertThrows(ToolFailure::class.java) {
                    ToolBatch.parse(JSONObject().put("steps", JSONArray().put(step)))
                }.step)
            }
        }
    }

    @Test fun phoneValidatesFiltersAndRejectsMixedSelectors() {
        val valid = JSONObject().put("packageName", app).put("target", "Continue").put("waitMs", 1500)
        validateToolArguments("phone_tap", valid)
        validateToolArguments("phone_input", JSONObject(valid.toString()).put("text", "demo"))
        for ((tool, invalid) in listOf(
            "phone_tap" to JSONObject(valid.toString()).put("x", 1).put("y", 1),
            "phone_tap" to JSONObject(valid.toString()).put("nodeId", "old"),
            "phone_input" to JSONObject(valid.toString()).put("text", "demo").put("target", " "),
            "phone_input" to JSONObject(valid.toString()).put("text", "demo").put("nodeId", "old"),
            "phone_ui" to JSONObject().put("waitMs", 1000),
            "phone_ui" to JSONObject().put("query", "Continue").put("waitMs", 5001),
            "phone_ui" to JSONObject().put("actionableOnly", "true"),
            "phone_status" to JSONObject().put("compact", 1),
            "phone_apps" to JSONObject().put("query", "x".repeat(201)),
            "phone_apps" to JSONObject().put("offset", -1),
            "phone_apps" to JSONObject().put("limit", 201),
            "phone_lock" to JSONObject().put("compact", true),
            "phone_unlock" to JSONObject().put("target", "anything"),
        )) {
            assertEquals(tool, "INVALID_ARGUMENT", assertThrows(ToolFailure::class.java) {
                validateToolArguments(tool, invalid)
            }.code)
        }
    }

    @Test fun appPagesFilterBeforeSortingAndAvoidUnneededLookups() {
        val apps = sequenceOf(
            LaunchableApp("com.example.b", "Demo", enabled = false, system = false),
            LaunchableApp("com.example.a", "Demo", enabled = true, system = false),
            LaunchableApp("com.example.system", "Demo", enabled = true, system = true),
            LaunchableApp("com.example.other", "Other", enabled = true, system = false),
            LaunchableApp("com.example.hidden", "Demo", enabled = true, system = false),
        )
        val versions = mutableListOf<String>()
        fun page(args: JSONObject) = appPage(args, apps, { it != "com.example.hidden" }) { versions.add(it); "1.0" to 1L }
        val args = JSONObject().put("query", "deMO").put("limit", 1).put("compact", true)
        val first = page(args)
        assertEquals(2, first.getInt("total"))
        assertEquals(1, first.getInt("count"))
        assertEquals(1, first.getInt("nextOffset"))
        val row = first.getJSONArray("apps").getJSONObject(0)
        assertEquals("com.example.a", row.getString("packageName"))
        assertEquals(setOf("packageName", "label"), row.keys().asSequence().toSet())
        val last = page(args.put("offset", 1))
        assertFalse(last.has("nextOffset"))
        assertFalse(last.getJSONArray("apps").getJSONObject(0).getBoolean("enabled"))
        assertEquals(0, page(args.put("offset", 10)).getInt("count"))
        assertTrue(versions.isEmpty())
        val system = page(JSONObject().put("query", "EXAMPLE.SYSTEM").put("includeSystem", true))
        assertEquals(listOf("com.example.system"), versions)
        assertEquals("1.0", system.getJSONArray("apps").getJSONObject(0).getString("versionName"))
        val all = page(JSONObject())
        assertEquals(3, all.getInt("count"))
        assertFalse(all.has("total"))
        assertTrue(all.getJSONArray("apps").getJSONObject(0).getBoolean("launchable"))
    }

    @Test fun compactListsKeepIdentifiersAndReduceRepeatedFields() {
        val apps = (1..50).asSequence().map { LaunchableApp("com.example.app$it", "App $it", enabled = true, system = false) }
        fun page(compact: Boolean) = appPage(JSONObject().put("compact", compact), apps, { true }) { "1.0.0" to 42L }
        val full = page(false).toString()
        val small = page(true).toString()
        assertTrue(small.length * 2 < full.length)
        val query = UiQuery(JSONObject().put("compact", true))
        val row = query.project(node(), app)
        assertEquals(setOf("nodeId", "className", "viewId", "bounds", "text", "clickable"), row.keys().asSequence().toSet())
        assertTrue(row.toString().length * 3 < node().toString().length * 2)
        val other = query.project(node().put("enabled", false).put("password", true)
            .put("text", "[redacted]").put("description", "[redacted]"), "com.example.other")
        assertEquals(app, other.getString("packageName"))
        assertTrue(other.getBoolean("password"))
        assertFalse(other.getBoolean("enabled"))
        assertFalse(other.toString().contains("Continue"))
        val original = node()
        val before = original.toString()
        assertEquals(before, UiQuery(JSONObject()).project(original, app).toString())
    }

    @Test fun stateSurvivesCompactProjectionAndOnlyPlainWrappersCanBeCollapsed() {
        val args = JSONObject().put("collapseContainers", true).put("compact", true)
        validateToolArguments("phone_ui", args)
        val query = UiQuery(args)
        fun wrapper() = JSONObject().put("className", "android.view.View").put("enabled", true)
            .put("text", " ").put("selected", false).put("checkable", false).put("checked", false)
            .put("partiallyChecked", false)
        assertTrue(UiQuery(JSONObject()).matches(wrapper(), true))
        assertTrue(query.matches(wrapper(), false))
        assertFalse(query.matches(wrapper(), true))
        assertTrue(query.matches(wrapper().put("className", "android.webkit.WebView"), true))
        assertTrue(query.matches(wrapper().put("enabled", false), true))
        for (label in listOf("viewId", "description", "text")) {
            assertTrue(query.matches(wrapper().put(label, "important"), true))
        }
        for (flag in listOf("selected", "checkable", "checked", "partiallyChecked", "clickable", "longClickable",
            "focused", "editable", "scrollable", "password")) {
            val row = wrapper().put(flag, true)
            assertTrue(flag, query.matches(row, true))
            assertTrue(flag, query.project(row, app).getBoolean(flag))
        }
        val compact = query.project(wrapper(), app)
        for (flag in listOf("selected", "checkable", "checked", "partiallyChecked")) {
            assertFalse(compact.has(flag))
            assertFalse(UiQuery(JSONObject()).project(wrapper(), app).getBoolean(flag))
        }
        for (invalid in listOf("yes", 1, JSONObject.NULL)) {
            assertEquals("INVALID_ARGUMENT", assertThrows(ToolFailure::class.java) {
                validateToolArguments("phone_ui", JSONObject().put("collapseContainers", invalid))
            }.code)
        }
    }

    @Test fun mixedMediaKeepsTheNewestItemsAcrossBothCollections() {
        fun item(type: String, at: Long) = JSONObject().put("type", type).put("uri", "content://media/external/$type/media/$at")
            .put("relativePath", "Sample/").put("dateAdded", at)
        val all = listOf(item("images", 4), item("images", 3), item("video", 5))
        val result = recentMedia(all, "all", 2, true)
        assertEquals(2, result.getInt("count"))
        val list = result.getJSONArray("items")
        assertEquals("content://media/external/video/media/5", list.getJSONObject(0).getString("uri"))
        assertEquals(4L, list.getJSONObject(1).getLong("dateAdded"))
        assertFalse(list.getJSONObject(1).has("relativePath"))
    }

    @Test fun targetChecksExactLabelPackageActionAndRedaction() {
        val args = JSONObject().put("target", "Continue").put("packageName", app)
        val tap = UiQuery(args, "phone_tap")
        assertTrue(tap.matches(node()))
        assertFalse(tap.matches(node().put("enabled", false)))
        assertFalse(tap.matches(node().put("packageName", "com.example.other")))
        assertFalse(tap.matches(node().put("password", true)))
        assertFalse(tap.matches(node().put("clickable", false)))
        val hold = UiQuery(JSONObject(args.toString()).put("durationMs", 500), "phone_tap")
        assertFalse(hold.matches(node()))
        assertTrue(hold.matches(node().put("longClickable", true)))
        val edit = UiQuery(JSONObject(args.toString()).put("target", "$app:id/next"), "phone_input")
        assertFalse(edit.matches(node()))
        assertTrue(edit.matches(node().put("editable", true)))
        val search = UiQuery(JSONObject().put("query", "NTIN").put("actionableOnly", true))
        assertTrue(search.matches(node()))
        assertFalse(search.matches(node().put("password", true)))
        assertFalse(search.matches(node().put("clickable", false)))
        assertFalse(UiQuery(JSONObject(args.toString()).put("target", "Cont"), "phone_tap").matches(node()))
    }

    @Test fun clickableParentOnlyAppliesToShortTapsOnExactLabels() {
        val args = JSONObject().put("packageName", app).put("target", "Continue").put("allowClickableParent", true)
        validateToolArguments("phone_tap", args)
        for ((tool, invalid) in listOf(
            "phone_input" to JSONObject(args.toString()).put("text", "test"),
            "phone_tap" to JSONObject(args.toString()).put("durationMs", 500),
            "phone_tap" to JSONObject(args.toString()).put("allowClickableParent", 1),
            "phone_tap" to JSONObject().put("packageName", app).put("x", 1).put("y", 1).put("allowClickableParent", true),
            "phone_tap" to JSONObject().put("packageName", app).put("nodeId", "old").put("allowClickableParent", true),
        )) assertThrows(ToolFailure::class.java) { validateToolArguments(tool, invalid) }
    }

    @Test fun nearestClickableAncestorStaysWithinVisibleAuthorizedBranch() {
        val ancestors = ClickableAncestors(app, 10)
        fun label() = node().put("clickable", false)
        assertEquals(0, ancestors.record(emptyList(), node(), 10))
        assertEquals(1, ancestors.record(listOf(0), node(), 10))
        assertEquals(0, ancestors.record(listOf(1), label(), 10))
        assertEquals(1, ancestors.record(listOf(0, 0), label(), 10))
        assertEquals(1, ancestors.record(listOf(0, 0, 1), label(), 10))
        assertEquals(3, ancestors.record(listOf(0, 0, 2), node(), 10))
        // 不可见的父节点不会进入索引，其子节点不得跨过缺失的层级向上查找。
        assertNull(ancestors.record(listOf(2, 0), label(), 10))
        assertNull(ancestors.record(listOf(3), node(), 11))
        assertNull(ancestors.record(listOf(3, 0), label(), 10))
        val barriers = listOf(label().put("enabled", false), label().put("password", true),
            label().put("packageName", "com.example.other"))
        assertEquals(1, ancestors.record(listOf(4), node(), 10))
        for ((index, barrier) in barriers.withIndex()) {
            assertNull(ancestors.record(listOf(4, index), barrier, 10))
            assertNull(ancestors.record(listOf(4, index, 0), label(), 10))
        }
    }

    @Test fun readPolicyIsScopedToOneTraversalAndRejectsRevocationBeforeReturning() {
        val enabled = AccessPolicy(tools = setOf("phone_ui"), apps = mapOf(app to AppAccess(read = true)))
        var current = enabled
        var loads = 0
        fun start() = UiReadPolicy { loads++; current }
        val first = start()
        repeat(300) { first.policy.requireApp(app) }
        assertEquals("APP_DENIED", assertThrows(ToolFailure::class.java) {
            first.policy.requireApp("com.example.other")
        }.code)
        first.verify()
        assertEquals(2, loads)
        for (changed in listOf(enabled.copy(apps = emptyMap()), enabled.copy(pausedAll = true),
            enabled.copy(tools = emptySet(), toolPermissionsConfigured = true))) {
            current = enabled
            val reading = start()
            current = changed
            assertEquals("CANCELLED", assertThrows(ToolFailure::class.java) { reading.verify() }.code)
        }
        assertEquals("CAPABILITY_DENIED", assertThrows(ToolFailure::class.java) { start() }.code)
    }

    @Test fun uiLimitCountsOnlyMatchesAndOnlyReportsUnfinishedWork() {
        val seen = mutableListOf<List<Int>>()
        fun read(maxNodes: Int) = traverseUi(0, maxNodes, { if (it == 0) 2 else 0 }, { _, i -> i + 1 }) { node, path ->
            seen.add(path)
            node != 0
        }
        assertTrue(read(2).isEmpty())
        assertEquals(listOf(emptyList(), listOf(0), listOf(1)), seen)
        seen.clear()
        assertEquals(setOf("maxNodes"), read(1))
        assertEquals(listOf(emptyList(), listOf(0)), seen)
    }

    @Test fun uiTraversalDistinguishesBudgetFromMissingAndExcessChildren() {
        fun read(last: Int, missing: Boolean = false, stopEarly: Boolean = false): Set<String> {
            var visited = 0
            val reasons = traverseUi(0, 1, { node ->
                when (node) { 0 -> 4; in 1..3 -> 500; 4 -> last; else -> 0 }
            }, { node, i ->
                when { node == 0 -> i + 1; missing && node == 4 && i < 2 -> null; else -> 5 }
            }) { node, _ ->
                visited++
                stopEarly && node == 4
            }
            assertTrue(visited <= 2000)
            if (!stopEarly && !missing && last >= 495) assertEquals(2000, visited)
            return reasons
        }
        assertTrue(read(495).isEmpty())
        assertEquals(setOf("traversalLimit"), read(496))
        assertEquals(setOf("missingChild"), read(495, missing = true))
        assertEquals(setOf("childLimit", "traversalLimit", "missingChild", "maxNodes"),
            read(501, missing = true, stopEarly = true))
        var children = 0
        val reasons = traverseUi(0, 1, { if (it == 0) 501 else 0 }, { _, _ -> ++children }) { _, _ -> false }
        assertEquals(500, children)
        assertEquals(setOf("childLimit"), reasons)
    }

    private fun snapshot(size: Int, truncated: Boolean = false) = JSONObject().put("truncated", truncated)
        .put("nodes", JSONArray(List(size) { node() }))

    @Test fun stableWaitsRejectBadBudgetsAndActionsWithoutTargets() {
        for (tool in listOf("phone_ui", "phone_tap", "phone_input")) {
            val args = JSONObject().put("waitForStableMs", 200)
            if (tool != "phone_ui") args.put("target", "Continue").put("packageName", app)
            if (tool == "phone_input") args.put("text", "")
            validateToolArguments(tool, args)
            validateToolArguments(tool, args.put("waitMs", 5000))
            for (bad in listOf(0, -1, 0.1, 5000, "20", JSONObject.NULL)) {
                assertEquals("INVALID_ARGUMENT", assertThrows(ToolFailure::class.java) {
                    validateToolArguments(tool, args.put("waitForStableMs", bad))
                }.code)
            }
            args.put("waitForStableMs", 200)
            for (timeout in listOf(199, 200)) {
                assertThrows(ToolFailure::class.java) { validateToolArguments(tool, args.put("waitMs", timeout)) }
            }
            if (tool != "phone_ui") {
                args.remove("target")
                args.remove("waitMs")
                assertThrows(ToolFailure::class.java) { validateToolArguments(tool, args.put("nodeId", "old")) }
            }
        }
    }

    @Test fun oversizedJsonNumbersCannotWrapIntoValidWaitDurations() {
        for (literal in listOf("18446744073709552000", "1e301", "-18446744073709551616")) {
            val single = JSONObject("""{"waitForStableMs":$literal}""")
            val batch = JSONObject("""{"steps":[{"tool":"phone_status","waitFor":{"query":"Ready","waitMs":$literal}}]}""")
            assertEquals("INVALID_ARGUMENT", assertThrows(ToolFailure::class.java) {
                validateToolArguments("phone_ui", single)
            }.code)
            val failure = assertThrows(ToolFailure::class.java) { ToolBatch.parse(batch) }
            assertEquals("INVALID_ARGUMENT", failure.code)
            assertEquals(1, failure.step)
        }
    }

    @Test fun stableWindowIgnoresSnapshotIdsButRestartsOnMovementStateOrMissingResults() {
        val stable = UiStability(300L)
        fun page(id: Int, top: Int = 2, selected: Boolean = false) = snapshot(1).put("snapshotId", "s$id")
            .put("capturedAt", id).put("packageName", app).apply {
                getJSONArray("nodes").getJSONObject(0).put("nodeId", "s$id:0")
                    .put("bounds", JSONArray(listOf(1, top, 30, 40))).put("selected", selected)
            }
        assertEquals(300L, stable.remaining(page(1), 1, 0))
        assertEquals(150L, stable.remaining(page(2), 1, 150))
        assertEquals(300L, stable.remaining(page(3, 9), 1, 300))
        assertEquals(300L, stable.remaining(page(4, 9, true), 1, 450))
        assertEquals(300L, stable.remaining(page(5, 9, true), 2, 600))
        stable.remaining(null, 2, 750)
        assertEquals(300L, stable.remaining(page(6, 9, true), 2, 900))
        assertEquals(0L, stable.remaining(page(7, 9, true), 2, 1200))
        assertEquals(300L, stable.remaining(page(8, 9, true).put("packageName", "com.example.other"), 2, 1350))
    }

    @Test fun waitingReturnsOnlyFreshStableNodesAndStopsOnTimeoutOrDenial() = runBlocking {
        val args = JSONObject().put("target", "Continue").put("packageName", app).put("waitForStableMs", 20)
        var calls = 0
        val result = UiQuery(args, "phone_tap").await({}) {
            calls++
            if (calls == 2) throw ToolFailure("UI_CHANGED", "changed")
            snapshot(1).put("snapshotId", "s$calls")
        }
        assertTrue(calls >= 4)
        assertEquals("s$calls", result.getString("snapshotId"))
        for (expected in listOf("UI_UNSTABLE", "UI_NOT_FOUND", "CAPABILITY_DENIED")) {
            calls = 0
            val failure = runCatching {
                UiQuery(args.put("waitMs", 100), "phone_tap").await({}) {
                    calls++
                    when (expected) {
                        "UI_UNSTABLE" -> snapshot(1).put("packageName", "com.example.app$calls")
                        "UI_NOT_FOUND" -> snapshot(0)
                        else -> throw ToolFailure(expected, "denied")
                    }
                }
            }.exceptionOrNull() as ToolFailure
            assertEquals(expected, failure.code)
            if (expected == "CAPABILITY_DENIED") assertEquals(1, calls)
        }
    }

    @Test fun exactTargetsFailClosedOnPartialMissingAndAmbiguousResults() {
        val tap = UiQuery(JSONObject().put("target", "Continue").put("packageName", app), "phone_tap")
        for ((page, expected) in listOf(snapshot(0) to "UI_NOT_FOUND", snapshot(2) to "AMBIGUOUS_TARGET",
            snapshot(1, true) to "UI_TRUNCATED")) {
            assertEquals(expected, assertThrows(ToolFailure::class.java) { runBlocking { tap.await({}) { page } } }.code)
        }
    }

    @Test fun awaitRechecksBetweenReadsAndStopsOnDenialOrCancellation() = runBlocking {
        val query = UiQuery(JSONObject().put("query", "Continue").put("waitMs", 2000))
        var checks = 0
        val result = query.await({ checks++ }) { snapshot(if (checks == 1) 0 else 1) }
        assertEquals(1, result.getJSONArray("nodes").length())
        assertEquals(2, checks)
        val failure = runCatching { query.await({ checks++ }) { throw ToolFailure("APP_DENIED", "denied") } }.exceptionOrNull()
        assertEquals("APP_DENIED", (failure as ToolFailure).code)
        assertEquals(3, checks)
        val job = launch(start = CoroutineStart.UNDISPATCHED) { query.await({ checks++ }) { snapshot(0) } }
        job.cancel()
        job.join()
        assertEquals(4, checks)
    }
}
