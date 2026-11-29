// Phone Transfer Pro — "Danh bạ qua Bluetooth" (like Honor's import from an old phone over Bluetooth).
// NOT TESTED ON DEVICES (see docs/BLUETOOTH_CONTACTS.md).
//
// The NEW phone (this app) pulls the phonebook from an OLD phone with the standard Bluetooth Phone Book Access
// Profile (PBAP), the same one car kits use. The old phone needs NO app: it only has to be paired and the user
// taps "Allow contact access" on it. Works with old Androids, many feature phones and (usually) iPhones.
//
// Transport: RFCOMM socket to the old phone's PBAP server (SDP UUID 0x112F), OBEX on top:
//   CONNECT(Target = PBAP) -> GET(Name "telecom/pb.vcf", Type "x-bt/phonebook", Format vCard 2.1) -> DISCONNECT.
// The vCards are written to this app's cache and handed to the system Contacts app (official import flow).
// Contact content is never logged.
package com.phonetransferpro.ptp_platform

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID

class PbapClient(private val context: Context) {
    private val adapter: BluetoothAdapter?
        get() = (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter

    @Volatile private var socket: BluetoothSocket? = null

    fun state(): Map<String, Any?> {
        val a = adapter ?: return mapOf("supported" to false, "enabled" to false)
        return mapOf("supported" to true, "enabled" to try { a.isEnabled } catch (_: SecurityException) { false })
    }

    /** Paired devices (name + address) — the user pairs the old phone in system Bluetooth settings first. */
    @SuppressLint("MissingPermission")
    fun bonded(): List<Map<String, Any?>> {
        val a = adapter ?: return emptyList()
        return a.bondedDevices.orEmpty()
            .map { mapOf("name" to (it.name ?: it.address), "address" to it.address, "kind" to it.bluetoothClass?.majorDeviceClass) }
            .sortedBy { (it["name"] as String).lowercase() }
    }

    /** Pulls the phone memory phonebook, then (best effort) SIM phonebooks. Returns {path, count, sources}. */
    @SuppressLint("MissingPermission")
    fun pull(address: String, outDir: File): Map<String, Any?> {
        val a = adapter ?: throw IOException("BT_UNSUPPORTED")
        if (!a.isEnabled) throw IOException("BT_OFF")
        val dev = a.getRemoteDevice(address)
        try { a.cancelDiscovery() } catch (_: Exception) {}
        val s = try {
            dev.createRfcommSocketToServiceRecord(PBAP_PSE_UUID).also { socket = it; it.connect() }
        } catch (e: IOException) {
            close()
            throw IOException("BT_CONNECT_FAILED") // not paired / out of range / no PBAP on the old phone
        }
        try {
            val obex = Obex(s.inputStream, s.outputStream)
            obex.connect(PBAP_TARGET)
            outDir.deleteRecursively()
            outDir.mkdirs()
            val out = File(outDir, "bluetooth-contacts.vcf")
            var count = 0
            val sources = mutableListOf<String>()
            out.outputStream().buffered().use { w ->
                for (book in BOOKS) {
                    val data = try {
                        obex.getPhonebook(book)
                    } catch (e: ObexRefused) {
                        if (book == BOOKS.first()) throw IOException(e.code) // user did not allow access
                        null // no SIM book: fine
                    } ?: continue
                    val n = countCards(data)
                    if (n == 0) continue
                    w.write(data)
                    if (!data.endsWith("\r\n".toByteArray())) w.write("\r\n".toByteArray())
                    count += n
                    sources.add(if (book.startsWith("SIM")) "sim" else "phone")
                }
            }
            try { obex.disconnect() } catch (_: Exception) {}
            if (count == 0) {
                out.delete()
                return mapOf("path" to null, "count" to 0, "sources" to sources)
            }
            return mapOf("path" to out.absolutePath, "count" to count, "sources" to sources)
        } finally {
            close()
        }
    }

    fun close() {
        try { socket?.close() } catch (_: Exception) {}
        socket = null
    }

    private fun countCards(b: ByteArray): Int {
        val s = String(b, Charsets.ISO_8859_1)
        return Regex("(?im)^BEGIN:VCARD").findAll(s).count()
    }

    private fun ByteArray.endsWith(suffix: ByteArray) =
        size >= suffix.size && suffix.indices.all { this[size - suffix.size + it] == suffix[it] }

    class ObexRefused(val code: String) : IOException(code)

    /** Minimal OBEX client (IrOBEX 1.5 over RFCOMM): CONNECT, multi-packet GET, DISCONNECT. */
    private class Obex(private val input: InputStream, private val output: OutputStream) {
        private val din = DataInputStream(input)
        private var connId: ByteArray? = null

        fun connect(target: ByteArray) {
            val hdr = header(0x46, target)
            val pkt = ByteArrayOutputStream().apply {
                write(0x80); write16(7 + hdr.size); write(0x10); write(0x00); write16(MAX_PACKET); write(hdr)
            }.toByteArray()
            output.write(pkt); output.flush()
            val code = din.readUnsignedByte()
            val len = din.readUnsignedShort()
            val rest = ByteArray(len - 3).also { din.readFully(it) }
            if (code != 0xA0) throw ObexRefused(if (code == 0xC1 || code == 0xC3) "BT_ACCESS_DENIED" else "BT_OBEX_${code.toString(16)}")
            parseHeaders(rest, 4) { id, v -> if (id == 0xCB) connId = v }
        }

        fun getPhonebook(name: String): ByteArray {
            val appParams = byteArrayOf(
                0x07, 1, 0x00, // Format: vCard 2.1 (understood by every phone and by Android's importer)
                0x04, 2, 0xFF.toByte(), 0xFF.toByte(), // MaxListCount: 65535
            )
            val first = ByteArrayOutputStream().apply {
                connId?.let { write(header(0xCB, it)) }
                write(unicodeHeader(0x01, name))
                write(asciiHeader(0x42, "x-bt/phonebook"))
                write(header(0x4C, appParams))
            }.toByteArray()
            val body = ByteArrayOutputStream()
            var headers = first
            while (true) {
                val pkt = ByteArrayOutputStream().apply { write(0x83); write16(3 + headers.size); write(headers) }.toByteArray()
                output.write(pkt); output.flush()
                val code = din.readUnsignedByte()
                val len = din.readUnsignedShort()
                val rest = ByteArray(len - 3).also { din.readFully(it) }
                parseHeaders(rest, 0) { id, v -> if (id == 0x48 || id == 0x49) body.write(v) }
                when (code) {
                    0x90 -> headers = connId?.let { header(0xCB, it) } ?: ByteArray(0) // Continue
                    0xA0 -> return body.toByteArray() // Success
                    0xC1, 0xC3 -> throw ObexRefused("BT_ACCESS_DENIED") // Unauthorized / Forbidden
                    0xC4 -> throw ObexRefused("BT_NOT_FOUND")
                    else -> throw ObexRefused("BT_OBEX_${code.toString(16)}")
                }
                if (body.size() > MAX_BOOK) throw IOException("BT_TOO_LARGE")
            }
        }

        fun disconnect() {
            val h = connId?.let { header(0xCB, it) } ?: ByteArray(0)
            output.write(ByteArrayOutputStream().apply { write(0x81); write16(3 + h.size); write(h) }.toByteArray())
            output.flush()
            val len = run { din.readUnsignedByte(); din.readUnsignedShort() }
            if (len > 3) din.skipBytes(len - 3)
        }

        private fun parseHeaders(b: ByteArray, start: Int, onHeader: (Int, ByteArray) -> Unit) {
            var i = start
            while (i < b.size) {
                val id = b[i].toInt() and 0xFF
                when (id shr 6) {
                    0, 1 -> { // unicode / byte sequence: 2-byte length including the 3-byte header
                        if (i + 3 > b.size) return
                        val l = ((b[i + 1].toInt() and 0xFF) shl 8) or (b[i + 2].toInt() and 0xFF)
                        if (l < 3 || i + l > b.size) return
                        onHeader(id, b.copyOfRange(i + 3, i + l)); i += l
                    }
                    2 -> { if (i + 2 > b.size) return; onHeader(id, byteArrayOf(b[i + 1])); i += 2 }
                    else -> { if (i + 5 > b.size) return; onHeader(id, b.copyOfRange(i + 1, i + 5)); i += 5 }
                }
            }
        }

        private fun header(id: Int, v: ByteArray): ByteArray =
            if ((id shr 6) == 3) byteArrayOf(id.toByte()) + v
            else ByteArrayOutputStream().apply { write(id); write16(3 + v.size); write(v) }.toByteArray()

        private fun unicodeHeader(id: Int, s: String) = header(id, (s + "\u0000").toByteArray(Charsets.UTF_16BE))
        private fun asciiHeader(id: Int, s: String) = header(id, (s + "\u0000").toByteArray(Charsets.US_ASCII))

        private fun ByteArrayOutputStream.write16(v: Int) { write((v shr 8) and 0xFF); write(v and 0xFF) }
    }

    companion object {
        /** PBAP Phonebook Server Equipment (the old phone's side). */
        val PBAP_PSE_UUID: UUID = UUID.fromString("0000112f-0000-1000-8000-00805f9b34fb")

        /** OBEX Target for PBAP: 796135f0-f0c5-11d8-0966-0800200c9a66. */
        val PBAP_TARGET = byteArrayOf(
            0x79, 0x61, 0x35, 0xf0.toByte(), 0xf0.toByte(), 0xc5.toByte(), 0x11, 0xd8.toByte(),
            0x09, 0x66, 0x08, 0x00, 0x20, 0x0c, 0x9a.toByte(), 0x66,
        )
        val BOOKS = listOf("telecom/pb.vcf", "SIM1/telecom/pb.vcf")
        const val MAX_PACKET = 0x2000
        const val MAX_BOOK = 64L * 1024 * 1024 // a phonebook is KBs-MBs; refuse absurd sizes
    }
}
