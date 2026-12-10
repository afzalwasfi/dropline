package com.dropline.autodj.party

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RelayTreeTest {
    private class Rec : RelayTree.Out {
        val calls = ArrayList<String>()
        val closed = ArrayList<String>()
        val sent = ArrayList<Pair<String, Map<String, Any?>>>()
        override fun callFromHost(id: String) { calls += id }
        override fun closeCall(id: String) { closed += id }
        override fun send(id: String, msg: Map<String, Any?>) { sent += id to msg }
        fun to(id: String, type: String) = sent.filter { it.first == id && it.second["type"] == type }.map { it.second }
    }

    private fun tree(): Pair<RelayTree, Rec> { val r = Rec(); return RelayTree(r).also { it.code = "ABC234" } to r }
    private fun RelayTree.join(id: String, canRelay: Boolean = true, playing: Boolean = true) {
        onMessage(id, if (canRelay) mapOf("type" to "hello") else mapOf("type" to "hello", "canRelay" to false))
        if (playing) onMessage(id, mapOf("type" to "playing"))
    }

    @Test fun firstFourAreFedByTheHost() {
        val (t, r) = tree()
        for (i in 1..4) t.join("L$i")
        assertEquals(listOf("L1", "L2", "L3", "L4"), r.calls)
        assertTrue(t.nodes.values.all { it.parent == RelayTree.HOST && it.depth == 1 })
        assertEquals(mapOf("type" to "assign", "parent" to "host", "code" to "ABC234"), r.to("L1", "assign").single())
        assertEquals(4, t.count)
        assertEquals(4L, r.to("L1", "count").last()["listeners"].let { (it as Int).toLong() })
    }

    @Test fun fifthIsRelayedByShallowestLeastLoadedPlayingNode() {
        val (t, r) = tree()
        for (i in 1..4) t.join("L$i")
        t.join("L5")
        assertEquals("L1", t.nodes["L5"]!!.parent)
        assertEquals(2, t.nodes["L5"]!!.depth)
        assertEquals(listOf(mapOf("type" to "feed", "child" to "L5")), r.to("L1", "feed"))
        assertEquals("L1", r.to("L5", "assign").single()["parent"])
        assertEquals(4, r.calls.size)               // no direct call for L5
        t.join("L6"); t.join("L7")
        assertEquals("L2", t.nodes["L6"]!!.parent)   // ties on depth -> fewest children
        assertEquals("L3", t.nodes["L7"]!!.parent)
    }

    @Test fun nonRelayNodesAreNeverParents() {
        val (t, r) = tree()
        t.join("N1", canRelay = false); t.join("N2", canRelay = false)
        t.join("L3"); t.join("L4")
        t.join("L5")
        assertEquals("L3", t.nodes["L5"]!!.parent)
        assertTrue(r.to("N1", "feed").isEmpty() && r.to("N2", "feed").isEmpty())
        // when only non-relay nodes are available the host feeds the newcomer itself (like the web host)
        val (t2, r2) = tree()
        for (i in 1..4) t2.join("N$i", canRelay = false)
        t2.join("X")
        assertEquals(RelayTree.HOST, t2.nodes["X"]!!.parent)
        assertEquals(5, r2.calls.size)
        assertFalse(t2.nodes.values.any { it.children > 0 })
    }

    @Test fun notPlayingNodesAreNotParents() {
        val (t, _) = tree()
        for (i in 1..4) t.join("L$i", playing = i == 3)
        t.join("L5")
        assertEquals("L3", t.nodes["L5"]!!.parent)
    }

    @Test fun feedfailReassignsAvoidingTheFailedRelay() {
        val (t, r) = tree()
        for (i in 1..4) t.join("L$i")
        t.join("L5")
        assertEquals("L1", t.nodes["L5"]!!.parent)
        t.onMessage("L1", mapOf("type" to "feedfail", "child" to "L5"))
        assertEquals("L2", t.nodes["L5"]!!.parent)
        assertEquals(0, t.nodes["L1"]!!.children)
        assertEquals(1, t.nodes["L2"]!!.children)
        assertEquals("L2", r.to("L5", "assign").last()["parent"])
    }

    @Test fun relayCapacityAndNoCycles() {
        val (t, _) = tree()
        for (i in 1..4) t.join("L$i")
        for (i in 5..16) t.join("L$i")             // 4 relays x 3 children
        assertTrue(t.nodes.values.all { it.children <= PartyCodes.MAX_RELAY })
        t.join("L17")
        val p = t.nodes["L17"]!!.parent!!
        assertEquals(3, t.nodes["L17"]!!.depth)
        assertTrue(t.nodes[p]!!.depth == 2)
        // a node re-saying hello can't be placed under its own subtree
        val l1child = t.nodes.values.first { it.parent == "L1" }.id
        t.join("L1")
        assertTrue(t.nodes["L1"]!!.parent != l1child)
        assertFalse(t.isDescendant("L1", "L1"))
    }

    @Test fun dropAndRejoin() {
        val (t, r) = tree()
        for (i in 1..5) t.join("L$i")
        t.drop("L1")                                 // L5's relay leaves
        assertEquals(4, t.count)
        assertTrue(r.closed.contains("L1"))
        t.join("L5")                                 // L5 says hello again
        assertEquals(RelayTree.HOST, t.nodes["L5"]!!.parent)
        t.drop("nobody")
    }

    @Test fun metaAndEnd() {
        val (t, r) = tree()
        t.join("L1")
        t.setMeta(linkedMapOf("title" to "Levels", "bpm" to 126.0))
        val meta = r.to("L1", "meta").last()
        assertEquals(listOf("type", "title", "bpm", "listeners"), meta.keys.toList())
        assertEquals(1, meta["listeners"])
        t.join("L2")
        assertEquals("Levels", r.to("L2", "meta").single()["title"])
        t.end()
        assertTrue(r.to("L1", "end").isNotEmpty() && r.to("L2", "end").isNotEmpty())
        assertEquals(0, t.count)
    }
}
