package com.audiobridge.app

/**
 * Ordered playout buffer. Frames are pushed with their sequence number and
 * popped in order, returning null on gaps (caller writes silence).
 * Mirrors the Windows JitterBuffer exactly, including:
 *  - initial pre-buffer: stays silent until [minDepth] frames accumulated,
 *  - loss counting when a later frame exists but the expected one is missing,
 *  - resync when the sender restarts its sequence (gap > 1000).
 */
class JitterBuffer(private val minDepth: Int) {

    private val map = LinkedHashMap<Int, ByteArray>()
    private var nextSeq = -1
    private var started = false
    private var armed = false

    var received = 0L; private set
    var lost = 0L; private set
    var played = 0L; private set

    val depth: Int get() = synchronized(map) { map.size }
    val isArmed: Boolean get() = synchronized(map) { armed }

    fun push(seq: Int, data: ByteArray) {
        synchronized(map) {
            if (!started) { nextSeq = seq; started = true }
            if (seq < nextSeq) {
                // Far behind ⇒ sender restarted its sequence; resync.
                if (nextSeq - seq > 1000) { map.clear(); nextSeq = seq }
                else return // late / duplicate
            }
            if (map.size > 500) { map.clear(); nextSeq = seq } // overflow resync
            map[seq] = data
            received++
        }
    }

    /** Next in-order frame, or null if none ready (silence / still pre-buffering). */
    fun pop(): ByteArray? {
        synchronized(map) {
            if (!armed) {
                if (map.size < minDepth) return null
                armed = true
            }
            map.remove(nextSeq)?.let {
                nextSeq++
                played++
                return it
            }
            if (map.isNotEmpty()) {
                lost++          // expected frame missing → skip a slot
                nextSeq++
            }
            return null        // silence
        }
    }

    fun reset() {
        synchronized(map) {
            map.clear(); started = false; armed = false
            received = 0; lost = 0; played = 0
        }
    }
}
