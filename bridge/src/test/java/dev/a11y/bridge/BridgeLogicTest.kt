package dev.a11y.bridge

import dev.a11y.bridge.agent.SnapshotSerializer
import dev.a11y.bridge.compat.Rom
import dev.a11y.bridge.compat.RomCompat
import dev.a11y.bridge.compat.RomProfile
import dev.a11y.bridge.compat.RuntimeTuning
import dev.a11y.bridge.locator.LocateResult
import dev.a11y.bridge.locator.NodeLocator
import dev.a11y.bridge.locator.ResolveOutcome
import dev.a11y.bridge.model.Bounds
import dev.a11y.bridge.model.KeyTarget
import dev.a11y.bridge.model.Matcher
import dev.a11y.bridge.model.NodeActions
import dev.a11y.bridge.model.PageSnapshot
import dev.a11y.bridge.model.PointTarget
import dev.a11y.bridge.model.SemanticRole
import dev.a11y.bridge.model.SelectorTarget
import dev.a11y.bridge.model.TextMode
import dev.a11y.bridge.model.UiNode
import dev.a11y.bridge.model.byText
import dev.a11y.bridge.model.byId
import dev.a11y.bridge.model.selector
import dev.a11y.bridge.util.quantize
import dev.a11y.bridge.util.shapeOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

// ---------- 测试夹具：纯值快照，不碰 AccessibilityNodeInfo ----------

private var keySeq = 0

private fun node(
    text: String? = null,
    role: SemanticRole = SemanticRole.TEXT,
    parent: UiNode? = null,
    clickable: Boolean = false,
    visible: Boolean = true,
    enabled: Boolean = true,
    resourceId: String? = null,
    desc: String? = null,
    bounds: Bounds = Bounds(0, 100, 500, 160),
    password: Boolean = false,
    structuralKey: String = "sk${keySeq}",
): UiNode {
    val n = keySeq++
    val screen = Bounds(0, 0, 1000, 2000)
    return UiNode(
        key = "k$n", structuralKey = structuralKey, ordinal = n, parentKey = parent?.key,
        childKeys = emptyList(), depth = (parent?.depth ?: -1) + 1,
        path = (parent?.path?.plus("/") ?: "") + "android.widget.${role.name}[0]",
        packageName = "com.example", windowId = 1, resourceId = resourceId, className = "android.widget.${role.name}",
        text = text, contentDescription = desc, hintText = null, role = role,
        bounds = bounds, boundsNorm = bounds.normalized(screen),
        clickable = clickable, longClickable = false, scrollable = false, editable = role == SemanticRole.INPUT,
        checkable = false, checked = false, enabled = enabled, focused = false, visible = visible,
        password = password, redacted = password, actionMask = NodeActions.CLICK or NodeActions.SET_TEXT,
        structureHash = "h",
    )
}

private fun snap(vararg nodes: UiNode, pkg: String = "com.example"): PageSnapshot = PageSnapshot(
    id = "s1", timestamp = 0L, packageName = pkg, activityName = "com.example.MainActivity", windowId = 1,
    screen = Bounds(0, 0, 1000, 2000), rotation = 0, density = 3f, imeVisible = false, rom = "AOSP",
    structureFingerprint = "fp-struct", layoutFingerprint = "fp-layout", nodes = nodes.toList(),
    rootKey = nodes.firstOrNull()?.key, truncated = false, dumpDurationMs = 5L,
)

private fun tuning() = RuntimeTuning(RomCompat.profile(Rom.AOSP))

class BoundsTest {
    @Test
    fun `normalized maps pixels into the 0-1000 device-independent space`() {
        val screen = Bounds(0, 0, 1000, 2000)
        val b = Bounds(100, 400, 300, 600).normalized(screen)
        assertEquals(Bounds(100, 200, 300, 300), b)
        assertEquals(Bounds(0, 0, 0, 0), Bounds(10, 10, 20, 20).normalized(Bounds.ZERO), "degenerate screen → zero bounds")
    }

    @Test
    fun `geometry helpers`() {
        val a = Bounds(0, 0, 100, 100)
        assertEquals(100, a.width); assertEquals(50, a.centerX); assertEquals(50, a.centerY)
        assertTrue(Bounds(0, 0, 0, 10).empty)
        assertTrue(a.intersects(Bounds(50, 50, 150, 150)))
        assertFalse(a.intersects(Bounds(100, 0, 200, 100)), "touching edges do not intersect")
        assertEquals(0.25f, a.overlapRatio(Bounds(50, 50, 150, 150)))
        assertEquals(0f, a.overlapRatio(Bounds(200, 200, 300, 300)))
    }
}

class ShapeTest {
    @Test
    fun `dynamic numbers collapse to the same shape so keys survive 12_34 to 12_35`() {
        assertEquals(shapeOf("12:34"), shapeOf("12:35"))
        assertEquals(shapeOf("¥1,299.00"), shapeOf("¥1,300.00"))
        assertTrue(shapeOf("12:34").startsWith("num"))
        assertTrue(shapeOf("Hello world").startsWith("str"))
        assertEquals("-", shapeOf(null)); assertEquals("-", shapeOf("   "))
    }

    @Test
    fun `quantize absorbs one or two pixel jitter`() {
        assertEquals(16.quantize(8), 18.quantize(8))
        assertTrue(16.quantize(8) != 40.quantize(8))
    }
}

class SelectorTest {
    private val root = node(text = "Settings", role = SemanticRole.ROOT, bounds = Bounds(0, 0, 1000, 2000))
    private val list = node(role = SemanticRole.LIST, parent = root, bounds = Bounds(0, 100, 1000, 1500))
    private val a = node(text = "Add", role = SemanticRole.BUTTON, parent = list, clickable = true, bounds = Bounds(50, 150, 450, 250))
    private val b = node(text = "Remove", role = SemanticRole.BUTTON, parent = list, clickable = true, bounds = Bounds(550, 150, 950, 250))
    private val hidden = node(text = "Hidden", role = SemanticRole.BUTTON, visible = false, bounds = Bounds(0, 300, 100, 350))
    private val disabled = node(text = "Disabled", role = SemanticRole.BUTTON, enabled = false, bounds = Bounds(0, 400, 100, 450))
    private val s = snap(root, list, a, b, hidden, disabled)

    @Test
    fun `text matchers honour mode`() {
        val exact = selector { text("Add") }
        assertEquals(a, locate(exact))
        val contains = selector { text("emov", TextMode.CONTAINS) }
        assertEquals(b, locate(contains))
        val regex = selector { textMatches("^Ad+$") }
        assertEquals(a, locate(regex))
        assertNull(locate(selector { text("add", ignoreCase = false) }), "case-sensitive must miss")
    }

    @Test
    fun `visibility and enabled gates apply unless relaxed`() {
        assertNull(locate(selector { text("Hidden") }))
        assertNull(locate(selector { text("Disabled") }))
        assertEquals(hidden, locate(selector { text("Hidden"); requireVisible = false }))
        assertEquals(disabled, locate(selector { text("Disabled"); requireEnabled = false }))
    }

    @Test
    fun `any combines with OR and excludes filter out`() {
        val any = selector { any(); text("Add"); text("Remove") }
        val ranked = s.nodes.mapNotNull { any.evaluate(it, s) }
        assertEquals(2, ranked.size)
        val excluded = selector { text("Add"); not(Matcher.Role(SemanticRole.BUTTON)) }
        assertNull(locate(excluded, s))
    }

    @Test
    fun `resource id matches full or short form`() {
        val withId = node(text = "Ok", resourceId = "com.example:id/btn_ok", bounds = Bounds(0, 500, 100, 550))
        val s2 = snap(root, withId)
        assertEquals(withId, locate(byId("com.example:id/btn_ok"), s2))
        assertEquals(withId, locate(byId("btn_ok"), s2))
    }

    @Test
    fun `scope and ancestor constraints require descent`() {
        val inList = selector { text("Add"); scope(list.key) }
        assertEquals(a, locate(inList))
        assertNull(locate(selector { text("Settings"); scope(list.key) }), "root itself is not inside its own scope")
        val underList = selector { text("Remove"); under { role(SemanticRole.LIST) } }
        assertEquals(b, locate(underList))
        assertNull(locate(selector { text("Settings"); under { role(SemanticRole.LIST) } }))
    }

    @Test
    fun `ordinal disambiguates equal candidates and describe renders the expression`() {
        val both = selector { role(SemanticRole.BUTTON); clickable() }
        val second = selector { role(SemanticRole.BUTTON); clickable(); nth(1) }
        assertEquals(a, locate(both))
        assertEquals(b, locate(second))
        val text = selector { text("Add"); clickable(); nth(2) }.describe()
        assertTrue("text[EXACT]=Add" in text && "clickable" in text && "#2" in text, text)
    }

    private fun locate(sel: dev.a11y.bridge.model.Selector, snapshot: PageSnapshot = s): UiNode? =
        when (val r = NodeLocator(tuning()).locate(snapshot, sel)) {
            is LocateResult.Found -> r.node
            else -> null
        }
}

class NodeLocatorTest {
    private val root = node(text = "Chat", role = SemanticRole.ROOT, bounds = Bounds(0, 0, 1000, 2000))
    private val send = node(text = "Send", role = SemanticRole.BUTTON, parent = root, clickable = true,
        bounds = Bounds(800, 1800, 1000, 1900), structuralKey = "send-btn")
    private val before = snap(root, send)

    @Test
    fun `identical candidates are reported as ambiguous instead of guessing`() {
        val x = node(text = "OK", role = SemanticRole.BUTTON, clickable = true, bounds = Bounds(0, 100, 200, 200))
        val y = node(text = "OK", role = SemanticRole.BUTTON, clickable = true, bounds = Bounds(0, 300, 200, 400))
        val result = NodeLocator(tuning()).locate(snap(root, x, y), byText("OK"))
        assertIs<LocateResult.Ambiguous>(result)
        assertEquals(2, result.count)
    }

    @Test
    fun `not found yields suggestions the agent can act on`() {
        val result = NodeLocator(tuning()).locate(before, byText("Sen"))
        assertIs<LocateResult.NotFound>(result)
        assertTrue(result.suggestions.any { "Send" in it }, "${result.suggestions}")
    }

    @Test
    fun `stale key rebinds onto the rebuilt node and reports the rebind`() {
        // 页面重建：key 变了，但结构位置、文本、坐标都一致
        val rebuilt = send.copy(key = "k-new", structuralKey = "send-btn", ordinal = 99)
        val after = snap(root.copy(key = "root2"), rebuilt)
        val outcome = NodeLocator(tuning()).resolve(KeyTarget(send.key), before, after)
        assertIs<ResolveOutcome.NodeHit>(outcome)
        assertEquals(rebuilt, outcome.node)
        assertNotNull(outcome.rebound)
    }

    @Test
    fun `same structural position with different content is not blindly trusted`() {
        // 列表滚动后同一结构位置已经是另一条内容：重绑必须仍然通过阈值，而不是直接命中
        val scrolled = send.copy(key = "k-other", text = "Delete", structuralKey = "send-btn", ordinal = 7,
            bounds = Bounds(800, 1800, 1000, 1900))
        val outcome = NodeLocator(tuning()).resolve(KeyTarget(send.key), before, snap(root, scrolled))
        // 结构 + 坐标 + 类名仍然足够相似时允许重绑，但分数必须明显低于「内容一致」的 1000
        if (outcome is ResolveOutcome.NodeHit) {
            val score = outcome.rebound?.score ?: 1000
            assertTrue(score < 1000, "content changed → score must drop below the exact-match score, got $score")
        }
    }

    @Test
    fun `unrelated page yields NODE_STALE and point targets pass through`() {
        val other = node(text = "Home", role = SemanticRole.ROOT, bounds = Bounds(0, 0, 1000, 2000))
        val outcome = NodeLocator(tuning()).resolve(KeyTarget(send.key), before, snap(other))
        assertIs<ResolveOutcome.Miss>(outcome)
        assertEquals("NODE_STALE", outcome.error.code)
        assertTrue(outcome.error.retryable)

        val point = NodeLocator(tuning()).resolve(PointTarget(120f, 340f), before, before)
        assertIs<ResolveOutcome.PointHit>(point)
        assertEquals(120f, point.x); assertEquals(340f, point.y)
    }

    @Test
    fun `selector target resolves through the same path as locate`() {
        val outcome = NodeLocator(tuning()).resolve(SelectorTarget(byText("Send")), null, before)
        assertIs<ResolveOutcome.NodeHit>(outcome)
        assertEquals(send, outcome.node)
        val miss = NodeLocator(tuning()).resolve(SelectorTarget(byText("Nope")), null, before)
        assertIs<ResolveOutcome.Miss>(miss)
        assertEquals("NODE_NOT_FOUND", miss.error.code)
    }
}

class SnapshotSerializerTest {
    private val root = node(text = "Login", role = SemanticRole.ROOT, bounds = Bounds(0, 0, 1000, 2000))
    private val user = node(text = "", role = SemanticRole.INPUT, parent = root, bounds = Bounds(100, 300, 900, 400))
    private val pass = node(text = "secret", role = SemanticRole.INPUT, parent = root, password = true, bounds = Bounds(100, 450, 900, 550))
    private val btn = node(text = "Sign in", role = SemanticRole.BUTTON, parent = root, clickable = true, bounds = Bounds(300, 650, 700, 750))
    private val s = snap(root, user, pass, btn)

    @Test
    fun `compact tree keeps ordinals, keys, normalized bounds and redaction markers`() {
        val page = SnapshotSerializer.compact(s, 10_000)
        assertFalse(page.truncated)
        assertTrue(page.text.startsWith("# com.example/Main"))
        assertTrue("ROOT \"Login\"" in page.text, page.text)
        assertTrue("Sign in" in page.text && "[click]" in page.text, page.text)
        assertTrue("[edit,redacted]" in page.text, "password nodes must be flagged redacted: ${page.text}")
        assertTrue("k=" in page.text)
        // 坐标为 0..1000 归一化值
        assertTrue("300,325-700,375" in page.text, page.text)
    }

    @Test
    fun `char budget truncates explicitly instead of silently dropping nodes`() {
        val page = SnapshotSerializer.compact(s, 160)
        assertTrue(page.truncated)
        assertTrue("nodes omitted" in page.text, page.text)
        assertTrue(page.emitted < page.total)
    }

    @Test
    fun `diff reports text, checked and coarse bounds changes but ignores jitter`() {
        val jitter = btn.copy(bounds = Bounds(301, 651, 701, 751), boundsNorm = Bounds(301, 651, 701, 751).normalized(Bounds(0, 0, 1000, 2000)))
        assertEquals(true, SnapshotSerializer.diff(s, snap(root, user, pass, jitter), 50).empty)

        val changed = btn.copy(text = "Signing in…")
        val d = SnapshotSerializer.diff(s, snap(root, user, pass, changed), 50)
        assertTrue(d.changed.any { it.field == "text" && it.after == "Signing in…" }, "$d")

        val removedPage = SnapshotSerializer.diff(s, snap(root, user, pass), 50)
        assertEquals(1, removedPage.removed.size)
        val added = node(text = "Tip", bounds = Bounds(0, 900, 100, 950))
        assertEquals(1, SnapshotSerializer.diff(s, snap(root, user, pass, btn, added), 50).added.size)
    }

    @Test
    fun `diff caps each bucket at maxItems and flags truncation`() {
        val many = (1..10).map { node(text = "row$it", bounds = Bounds(0, it * 50, 500, it * 50 + 40)) }
        val d = SnapshotSerializer.diff(snap(root), snap(root, *many.toTypedArray()), 3)
        assertEquals(3, d.added.size)
        assertTrue(d.truncated)
    }
}

class RuntimeTuningTest {
    @Test
    fun `repeated gesture failures switch to node actions and raise the interval`() {
        val tuning = RuntimeTuning(RomCompat.profile(Rom.AOSP))
        var changes = 0
        tuning.onProfileChanged = { changes++ }
        repeat(3) { tuning.onGestureResult(false) }
        assertTrue(tuning.profile.preferNodeActionOverGesture, "3 failures in a row must prefer performAction")
        assertTrue(changes >= 1)
        repeat(4) { tuning.onNodeActionResult(false) }
        assertFalse(tuning.profile.preferNodeActionOverGesture, "node actions failing too → fall back to gestures")
    }

    @Test
    fun `missing roots twice disable interactive windows`() {
        val tuning = RuntimeTuning(RomCompat.profile(Rom.AOSP))
        assertTrue(tuning.profile.retrieveInteractiveWindows)
        tuning.onRootMissing(); tuning.onRootMissing()
        assertFalse(tuning.profile.retrieveInteractiveWindows)
        tuning.onRootOk()
        tuning.onRootMissing()
        assertTrue(tuning.profile.rootRetryMs >= RomCompat.profile(Rom.AOSP).rootRetryMs)
    }

    @Test
    fun `override replaces the whole profile and notifies`() {
        val tuning = RuntimeTuning(RomCompat.profile(Rom.AOSP))
        val custom = RomCompat.profile(Rom.EMUI).copy(maxNodes = 123)
        var notified: RomProfile? = null
        tuning.onProfileChanged = { notified = it }
        tuning.override(custom)
        assertEquals(123, tuning.profile.maxNodes)
        assertEquals(custom, notified)
    }
}

class RomProfileTest {
    @Test
    fun `every ROM profile keeps a non-zero safe inset and sane thresholds`() {
        Rom.entries.forEach { rom ->
            val p = RomCompat.profile(rom)
            assertTrue(p.safeInset.bottom > 0 && p.safeInset.left > 0, "$rom inset ${p.safeInset}")
            assertTrue(p.rebindScoreThreshold in 100..200, "$rom threshold ${p.rebindScoreThreshold}")
            assertTrue(p.maxNodes in 100..2_000 && p.dumpTimeoutMs in 100..2_000, "$rom ${p.maxNodes}/${p.dumpTimeoutMs}")
        }
    }

    @Test
    fun `Huawei profiles distrust resource ids and prefer node actions`() {
        val huawei = RomCompat.profile(Rom.HARMONYOS)
        assertFalse(huawei.viewIdsReliable)
        assertTrue(huawei.preferNodeActionOverGesture)
        assertFalse(huawei.multiFingerOk)
        assertTrue(RomCompat.profile(Rom.AOSP).viewIdsReliable)
    }
}
