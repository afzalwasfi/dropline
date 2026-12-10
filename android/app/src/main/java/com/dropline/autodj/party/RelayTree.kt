package com.dropline.autodj.party

/**
 * The host's relay tree — a line-by-line port of `PartyHost` in web/party.js (assign / detach /
 * drop / isDescendant / feedfail / children), plus `canRelay`: a listener that says
 * `{type:'hello', canRelay:false}` (native Android listeners) is never chosen as a parent.
 *
 * Pure logic: all I/O goes through [Out]. Not thread-safe — call from one thread.
 */
class RelayTree(
    private val out: Out,
    private val maxDirect: Int = PartyCodes.MAX_DIRECT,
    private val maxRelay: Int = PartyCodes.MAX_RELAY,
) {
    interface Out {
        /** Start a media call from the host to [id] (sending the mix). */
        fun callFromHost(id: String)
        /** Close the host's media call to [id] if there is one. */
        fun closeCall(id: String)
        /** Send a data message to [id] over its data connection with the host (if open). */
        fun send(id: String, msg: Map<String, Any?>)
        /** Listener count / tree changed. */
        fun changed() {}
    }

    class Node(val id: String) {
        var parent: String? = null      // "host" | relay id | null while unassigned
        var children = 0
        var depth = 0
        var ok = false                  // stream confirmed ('playing')
        var canRelay = true
        var call = false                // host has a media call open to it
        var reported: Int? = null       // children count the node reported
        override fun toString() = "$id<-${parent ?: "none"}(d$depth,c$children${if (!canRelay) ",norelay" else ""})"
    }

    val nodes = LinkedHashMap<String, Node>()
    var code: String = ""
    var meta: Map<String, Any?> = emptyMap()
        private set

    val count: Int get() = nodes.size

    // ------------------------------------------------------------- messages from listeners
    fun onMessage(id: String, msg: Map<String, Any?>) {
        when (msg["type"]) {
            "hello" -> hello(id, msg["canRelay"] != false)
            "playing" -> nodes[id]?.ok = true
            "feedfail" -> { val child = msg["child"] as? String ?: return; if (nodes.containsKey(child)) assign(child, avoid = id) }
            "children" -> nodes[id]?.reported = (msg["n"] as? Number)?.toInt()
        }
    }

    fun hello(id: String, canRelay: Boolean = true) {
        val n = nodes.getOrPut(id) { Node(id) }
        n.canRelay = canRelay
        assign(id)
    }

    fun isDescendant(nodeId: String, ofId: String): Boolean { // is nodeId inside ofId's subtree?
        var cur = nodes[nodeId]
        var guard = 0
        while (cur != null && cur.parent != HOST && guard++ < 64) {
            if (cur.parent == ofId) return true
            cur = cur.parent?.let { nodes[it] }
        }
        return false
    }

    private fun detach(n: Node) {
        val p = n.parent
        if (p != null && p != HOST) nodes[p]?.let { it.children = maxOf(0, it.children - 1) }
        if (n.call) { out.closeCall(n.id); n.call = false }
        n.parent = null; n.ok = false
    }

    fun assign(id: String, avoid: String? = null) {
        val n = nodes.getOrPut(id) { Node(id) }
        detach(n)
        val direct = nodes.values.count { it.parent == HOST }
        var parent = HOST
        if (direct >= maxDirect) {
            val relay = nodes.values
                .filter { it.id != id && it.id != avoid && it.ok && it.canRelay && it.children < maxRelay && it.parent != null && !isDescendant(it.id, id) }
                .sortedWith(compareBy<Node>({ it.depth }, { it.children }))
                .firstOrNull()
            if (relay != null) parent = relay.id
        }
        n.parent = parent
        if (parent == HOST) {
            n.depth = 1
            n.call = true
            out.callFromHost(id)
        } else {
            val r = nodes.getValue(parent)
            r.children++; n.depth = r.depth + 1
            out.send(r.id, mapOf("type" to "feed", "child" to id))
        }
        out.send(id, mapOf("type" to "assign", "parent" to parent, "code" to code))
        out.send(id, metaMessage())
        broadcastCount()
    }

    fun drop(id: String) {
        val n = nodes[id] ?: return
        detach(n)
        nodes.remove(id)
        // its children notice their stream closing and say hello again
        broadcastCount()
    }

    fun setMeta(m: Map<String, Any?>) {
        meta = m
        for (n in nodes.values.toList()) out.send(n.id, metaMessage())
    }

    fun metaMessage(): Map<String, Any?> = LinkedHashMap<String, Any?>().apply { put("type", "meta"); putAll(meta); put("listeners", count) }

    fun broadcastCount() {
        for (n in nodes.values.toList()) out.send(n.id, mapOf("type" to "count", "listeners" to count))
        out.changed()
    }

    /** Host ends the session: tell everyone. */
    fun end() {
        for (n in nodes.values.toList()) out.send(n.id, mapOf("type" to "end"))
        nodes.clear()
        out.changed()
    }

    companion object { const val HOST = "host" }
}
