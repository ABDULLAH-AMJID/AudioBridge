package com.audiobridge.app

import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.Context
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.io.IOException

/**
 * Bluetooth SPP (RFCOMM) control channel — newline-delimited JSON.
 * Both sides listen on the standard Serial Port UUID; either side may initiate.
 */
class BtControl(private val appContext: Context) {

    interface Listener {
        fun onBtConnected()
        fun onBtMessage(json: String)
        fun onBtDisconnected(reason: String)
    }

    var listener: Listener? = null

    private var serverSocket: BluetoothServerSocket? = null
    private var socket: BluetoothSocket? = null
    private var writer: BufferedWriter? = null
    @Volatile private var closed = false
    @Volatile private var listening = false

    val isConnected: Boolean get() = socket?.isConnected == true

    private val adapter get() =
        appContext.getSystemService(BluetoothManager::class.java)?.adapter

    fun startListening() {
        if (listening) return
        listening = true
        closed = false
        Thread {
            while (!closed) {
                val ad = adapter
                if (ad == null) {
                    listening = false
                    listener?.onBtDisconnected("Bluetooth not available on this device")
                    return@Thread
                }
                try {
                    val server = ad.listenUsingRfcommWithServiceRecord("AudioBridge", BridgeConst.SPP_UUID)
                    serverSocket = server
                    val s = server.accept()
                    if (closed) { s.close(); break }
                    if (isConnected) { s.close(); continue }   // one session at a time
                    attach(s)
                    while (isConnected && !closed) Thread.sleep(300)
                    try { server.close() } catch (e: Exception) {}
                } catch (e: IOException) {
                    if (closed) break
                    try { Thread.sleep(500) } catch (e2: Exception) { break }
                } catch (e: SecurityException) {
                    // Bluetooth permission not granted yet — retry until it is.
                    if (closed) break
                    try { Thread.sleep(750) } catch (e2: Exception) { break }
                } catch (e: InterruptedException) { break }
            }
        }.apply { isDaemon = true; name = "ab-bt-accept"; start() }
    }

    fun connect(device: BluetoothDevice) {
        Thread {
            if (isConnected || closed) return@Thread
            try {
                try {
                    appContext.getSystemService(BluetoothManager::class.java)
                        ?.adapter?.cancelDiscovery()
                } catch (e: Exception) {}
                val s = device.createRfcommSocketToServiceRecord(BridgeConst.SPP_UUID)
                s.connect()
                attach(s)
            } catch (e: Exception) {
                listener?.onBtDisconnected("Connect failed: ${e.message ?: e.javaClass.simpleName}")
            }
        }.apply { isDaemon = true; name = "ab-bt-connect"; start() }
    }

    private fun attach(s: BluetoothSocket) {
        synchronized(this) {
            // One session at a time — a competing connection is rejected.
            if (isConnected) {
                try { s.close() } catch (e: Exception) {}
                return
            }
            socket = s
            writer = BufferedWriter(OutputStreamWriter(s.outputStream, Charsets.UTF_8))
        }
        listener?.onBtConnected()
        Thread {
            try {
                val reader = BufferedReader(InputStreamReader(s.inputStream, Charsets.UTF_8))
                while (!closed) {
                    val line = reader.readLine() ?: break
                    listener?.onBtMessage(line)
                }
            } catch (e: Exception) { /* dropped */ }
            // Only clear state if this reader still owns the active session —
            // a newer connection must not be torn down by a stale reader.
            var owned = false
            synchronized(this@BtControl) {
                if (socket === s) {
                    socket = null
                    writer = null
                    owned = true
                }
            }
            if (owned && !closed) listener?.onBtDisconnected("Bluetooth connection closed")
        }.apply { isDaemon = true; name = "ab-bt-read"; start() }
    }

    fun send(json: String) {
        try {
            val w = writer ?: return
            synchronized(w) {
                w.write(json)
                w.newLine()
                w.flush()
            }
        } catch (e: Exception) { /* peer gone */ }
    }

    fun close() {
        closed = true
        listening = false
        try { socket?.close() } catch (e: Exception) {}
        try { serverSocket?.close() } catch (e: Exception) {}
        socket = null
        writer = null
    }
}
