package com.kilon.agentvscreen.core

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The shareable pack of kept routines, notes and habits: format, checksum, scrubbing, checks and conflicts. */
class KeptPackTest {
    private fun pkg(tag: String) = "com.keptpack.$tag${System.nanoTime() % 100000}"

    private fun ok(json: String): KeptPack.Pack = (KeptPack.read(json) as KeptPack.Read.Ok).pack
    private fun bad(json: String): KeptPack.Problem = (KeptPack.read(json) as KeptPack.Read.Bad).problem

    @Test fun roundTripKeepsStepsNotesAndHabitsButNotWho() {
        val p = pkg("rt")
        VScreenMap.saveSegment(p, "搜索", "tap 搜索; type 天气", by = "tok123")
        VScreenMap.addNote(p, "首页有广告弹窗", by = "tok123")
        VScreenMap.setProfile(p, mapOf("before" to "key back", "orientation" to "landscape"))
        val b = KeptPack.build(listOf(KeptPack.Pick(p)), "9.9")
        assertEquals(1, b.segments); assertEquals(1, b.notes); assertEquals(1, b.habits)
        assertFalse("agent ids stay home", b.json.contains("tok123"))
        assertFalse("orientation is measured, not shared", b.json.contains("landscape"))
        val pack = ok(b.json)
        assertEquals(p, pack.apps.single().pkg)
        assertEquals("tap 搜索; type 天气", pack.apps.single().segments.single().steps)
        assertEquals(mapOf("before" to "key back"), pack.apps.single().habits)
    }

    @Test fun checksumCatchesEditsAndIgnoresKeyOrder() {
        val p = pkg("sum")
        VScreenMap.saveSegment(p, "a", "tap OK")
        val json = KeptPack.build(listOf(KeptPack.Pick(p)), "9.9").json
        assertEquals(KeptPack.Problem.DAMAGED, bad(json.replace("tap OK", "tap NO")))
        val root = JSONObject(json)
        val reordered = JSONObject().put("sha256", root.getString("sha256")).put("apps", root.getJSONArray("apps"))
            .put("version", 1).put("format", KeptPack.FORMAT)
        ok(reordered.toString())
        // Hand-written packs carry no checksum.
        root.remove("sha256"); ok(root.toString())
    }

    @Test fun refusesWhatIsNotAPackOrTooNew() {
        assertEquals(KeptPack.Problem.NOT_A_PACK, bad("hello"))
        assertEquals(KeptPack.Problem.NOT_A_PACK, bad("""{"format":"other","version":1,"apps":[]}"""))
        assertEquals(KeptPack.Problem.NEWER, bad("""{"format":"agent-vscreen.pack","version":99,"apps":[]}"""))
        assertEquals(KeptPack.Problem.EMPTY, bad("""{"format":"agent-vscreen.pack","version":1,"apps":[]}"""))
    }

    @Test fun badItemsAreDroppedOneByOne() {
        val json = """{"format":"agent-vscreen.pack","version":1,"apps":[
            {"package":"not a package","segments":[{"name":"x","steps":"tap A"}]},
            {"package":"com.ok.app","segments":[{"name":"good","steps":"tap A"},{"name":"","steps":"tap A"},{"name":"bad","steps":""}],
             "notes":[{"text":"fine"}],"habits":{"before":"tap A","orientation":"portrait","human":"maybe"}}]}"""
        val pack = ok(json)
        assertEquals(listOf("good"), pack.apps.single().segments.map { it.name })
        assertEquals(1, pack.notes)
        assertEquals(mapOf("before" to "tap A"), pack.apps.single().habits)
        assertEquals(5, pack.dropped)
    }

    @Test fun secretsAreHiddenAndCounted() {
        val p = pkg("sec")
        VScreenMap.saveSegment(p, "login", "type avs_ab12_ABCDEFGHIJKLMNOPQRSTUV; type me@example.com; tap 登录")
        VScreenMap.addNote(p, "server is 203.0.113.9 or my.tunnel.example")
        val b = KeptPack.build(listOf(KeptPack.Pick(p)), "9.9", userHosts = listOf("my.tunnel.example"))
        assertFalse(b.json.contains("avs_ab12")); assertFalse(b.json.contains("me@example.com"))
        assertFalse(b.json.contains("203.0.113.9")); assertFalse(b.json.contains("my.tunnel.example"))
        assertTrue(b.json.contains("tap 登录"))
        assertEquals(4, b.hidden)
    }

    @Test fun conflictsFollowThePolicy() {
        val p = pkg("cf")
        VScreenMap.saveSegment(p, "same", "tap A")
        VScreenMap.saveSegment(p, "clash", "tap B")
        val incoming = """{"format":"agent-vscreen.pack","version":1,"apps":[{"package":"$p","segments":[
            {"name":"same","steps":"tap  A"},{"name":"clash","steps":"tap C"},{"name":"new","steps":"tap D","taught":true}]}]}"""
        val pack = ok(incoming)
        val pv = KeptPack.preview(pack)
        assertEquals(1, pv.fresh); assertEquals(1, pv.same); assertEquals(listOf("clash"), pv.conflicts)

        val r = KeptPack.apply(pack, KeptPack.Policy.KEEP_BOTH)
        assertEquals(1, r.added); assertEquals(1, r.renamed); assertEquals(1, r.same)
        assertEquals("tap B", VScreenMap.segment(p, "clash")!!.steps)
        assertEquals("tap C", VScreenMap.segment(p, "clash (2)")!!.steps)
        val imported = VScreenMap.segment(p, "new")!!
        assertTrue(imported.imported); assertTrue(imported.taught)

        KeptPack.apply(pack, KeptPack.Policy.REPLACE)
        assertEquals("tap C", VScreenMap.segment(p, "clash")!!.steps)
    }

    @Test fun importNeverPushesOutWhatIsThere() {
        val p = pkg("full")
        repeat(VScreenMap.MAX_SEGMENTS) { VScreenMap.saveSegment(p, "s$it", "tap $it") }
        val pack = ok("""{"format":"agent-vscreen.pack","version":1,"apps":[{"package":"$p","segments":[{"name":"extra","steps":"tap X"}]}]}""")
        val r = KeptPack.apply(pack, KeptPack.Policy.KEEP_BOTH)
        assertEquals(1, r.full)
        assertEquals(VScreenMap.MAX_SEGMENTS, VScreenMap.segments(p).size)
        assertTrue(VScreenMap.segments(p).any { it.name == "s0" })
    }

    @Test fun freeNameCountsUp() {
        val taken = setOf("a (2)", "a (3)")
        assertEquals("a (4)", KeptPack.freeName("a") { it in taken })
    }
}
