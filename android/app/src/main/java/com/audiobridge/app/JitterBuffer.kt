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
    private var nextSeq = 0L          // u32 sequence in unsigned-long space (wrap-safe)
    private var started = false
    private var armed = false

    var received = 0L; private set
    var lost = 0L; private set
    var played = 0L; private set

    val depth: Int get() = synchronized(map) { map.size }
    val isArmed: Boolean get() = synchronized(map) { armed }

    fun push(seq: Int, data: ByteArray) {
        synchronized(map) {
            val seqU = seq.toLong() and 0xFFFFFFFFL
            if (!started) { nextSeq = seqU; started = true }
            if (seqU < nextSeq) {
                // Far behind ⇒ sender restarted its sequence; resync.
                if (nextSeq - seqU > 1000L) { map.clear(); nextSeq = seqU }
                else return // late / duplicate
            }
            if (map.size > 250) { map.clear(); nextSeq = seqU } // overflow resync (matches Windows)
            map[seq] = data
            received++
            // Arm as soon as the pre-buffer depth is reached. The playout
            // thread waits on isArmed before ever calling pop(), so arming
            // must happen here — otherwise playback deadlocks (audit AB-02).
            if (!armed && map.size >= minDepth) armed = true
        }
    }

    /** Next in-order frame, or null if none ready (silence / still pre-buffering). */
    fun pop(): ByteArray? {
        synchronized(map) {
            if (!armed) {
                if (map.size < minDepth) return null
                armed = true
            }
            val expect = (nextSeq and 0xFFFFFFFFL).toInt()
            map.remove(expect)?.let {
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
            nextSeq = 0L
            received = 0; lost = 0; played = 0
        }
    }
}
