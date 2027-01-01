package com.sid_imp.leaf.fastboot

import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.Signature
import java.security.interfaces.RSAPublicKey
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import javax.crypto.Cipher

object AdbConstants {
    const val A_SYNC = 0x434e5953
    const val A_CNXN = 0x4e584e43
    const val A_OPEN = 0x4e45504f
    const val A_OKAY = 0x59414b4f
    const val A_CLSE = 0x45534c43
    const val A_WRTE = 0x45545257
    const val A_AUTH = 0x48545541

    const val AUTH_TOKEN = 1
    const val AUTH_SIGNATURE = 2
    const val AUTH_RSAPUBLICKEY = 3

    const val A_VERSION = 0x01000000
    const val MAX_PAYLOAD = 256 * 1024
    const val LEGACY_MAX_PAYLOAD = 4096
    const val SIDELOAD_BLOCK_SIZE = 65536
}

object AdbShellV2 {
    const val ID_STDIN: Byte = 0
    const val ID_STDOUT: Byte = 1
    const val ID_STDERR: Byte = 2
    const val ID_EXIT: Byte = 3
    const val ID_CLOSE_STDIN: Byte = 4
    const val ID_WINDOW_SIZE_CHANGE: Byte = 5

    fun encodeFrame(id: Byte, payload: ByteArray): ByteArray {
        val buf = ByteBuffer.allocate(5 + payload.size).order(ByteOrder.LITTLE_ENDIAN)
        buf.put(id)
        buf.putInt(payload.size)
        if (payload.isNotEmpty()) buf.put(payload)
        return buf.array()
    }
}

class AdbShellSession internal constructor(
    val isV2: Boolean,
    private val outbound: Channel<ByteArray>,
    @Volatile private var activeFlag: Boolean = true
) : Closeable {
    val isActive: Boolean get() = activeFlag

    fun write(bytes: ByteArray): Boolean {
        if (!activeFlag || bytes.isEmpty()) return false
        val frame = if (isV2) AdbShellV2.encodeFrame(AdbShellV2.ID_STDIN, bytes) else bytes
        return outbound.trySend(frame).isSuccess
    }

    fun writeText(text: String): Boolean = write(text.toByteArray(Charsets.UTF_8))

    fun resize(cols: Int, rows: Int): Boolean {
        if (!activeFlag || !isV2) return false
        val c = cols.coerceIn(10, 400)
        val r = rows.coerceIn(4, 200)
        val spec = "${r}x${c},0x0\u0000".toByteArray(Charsets.UTF_8)
        return outbound.trySend(AdbShellV2.encodeFrame(AdbShellV2.ID_WINDOW_SIZE_CHANGE, spec)).isSuccess
    }

    internal fun markClosed() {
        activeFlag = false
        outbound.close()
    }

    override fun close() {
        if (activeFlag) {
            activeFlag = false
            outbound.close()
        }
    }
}

object AdbSyncConstants {
    const val ID_STAT = 0x54415453 // "STAT"
    const val ID_LIST = 0x5453494C // "LIST"
    const val ID_SEND = 0x444E4553 // "SEND"
    const val ID_RECV = 0x56434552 // "RECV"
    const val ID_DATA = 0x41544144 // "DATA"
    const val ID_DONE = 0x454E4F44 // "DONE"
    const val ID_OKAY = 0x59414B4F // "OKAY"
    const val ID_FAIL = 0x4C494146 // "FAIL"
    const val ID_QUIT = 0x54495551 // "QUIT"
    const val ID_DENT = 0x544E4544 // "DENT"
    const val SYNC_DATA_MAX = 65536
    const val DEFAULT_FILE_MODE = 33188 // 0100644 (S_IFREG | 0644)
    const val S_IFMT = 0xF000
    const val S_IFDIR = 0x4000
    const val S_IFREG = 0x8000
    const val S_IFLNK = 0xA000
}

enum class AdbTransferDirection {
    PUSH,
    PULL
}

enum class AdbTransferState {
    IDLE,
    TRANSFERRING,
    COMPLETED,
    FAILED,
    CANCELLED
}

data class AdbTransferProgress(
    val direction: AdbTransferDirection = AdbTransferDirection.PUSH,
    val state: AdbTransferState = AdbTransferState.IDLE,
    val fileName: String = "",
    val remotePath: String = "",
    val percent: Int = 0,
    val bytesTransferred: Long = 0L,
    val totalBytes: Long = 0L,
    val speedMbPerSec: Double = 0.0,
    val statusMessage: String = "Ready"
)

data class AdbSyncStat(
    val exists: Boolean,
    val mode: Int,
    val size: Long,
    val mtime: Long
) {
    val isDirectory: Boolean get() = exists && (mode and AdbSyncConstants.S_IFMT) == AdbSyncConstants.S_IFDIR
    val isSymlink: Boolean get() = exists && (mode and AdbSyncConstants.S_IFMT) == AdbSyncConstants.S_IFLNK
}

data class AdbSyncEntry(
    val name: String,
    val fullPath: String,
    val mode: Int,
    val size: Long,
    val mtime: Long
) {
    val isDirectory: Boolean get() = (mode and AdbSyncConstants.S_IFMT) == AdbSyncConstants.S_IFDIR
    val isSymlink: Boolean get() = (mode and AdbSyncConstants.S_IFMT) == AdbSyncConstants.S_IFLNK
}

object AdbSyncCodec {
    fun encodeRequest(id: Int, argOrLength: Int, payload: ByteArray = ByteArray(0)): ByteArray {
        val buf = ByteBuffer.allocate(8 + payload.size).order(ByteOrder.LITTLE_ENDIAN)
        buf.putInt(id)
        buf.putInt(argOrLength)
        if (payload.isNotEmpty()) {
            buf.put(payload)
        }
        return buf.array()
    }

    fun encodePathRequest(id: Int, path: String): ByteArray {
        val pathBytes = path.toByteArray(Charsets.UTF_8)
        return encodeRequest(id, pathBytes.size, pathBytes)
    }

    fun encodeSendSpec(remotePath: String, mode: Int = AdbSyncConstants.DEFAULT_FILE_MODE): ByteArray {
        val spec = "$remotePath,$mode".toByteArray(Charsets.UTF_8)
        return encodeRequest(AdbSyncConstants.ID_SEND, spec.size, spec)
    }

    fun encodeDataHeader(chunkLength: Int): ByteArray {
        val buf = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
        buf.putInt(AdbSyncConstants.ID_DATA)
        buf.putInt(chunkLength)
        return buf.array()
    }

    fun encodeDone(mtimeSeconds: Int): ByteArray =
        encodeRequest(AdbSyncConstants.ID_DONE, mtimeSeconds)

    fun encodeQuit(): ByteArray =
        encodeRequest(AdbSyncConstants.ID_QUIT, 0)

    fun parseStatResponse(bytes: ByteArray): AdbSyncStat? {
        if (bytes.size < 16) return null
        val buf = ByteBuffer.wrap(bytes, 0, 16).order(ByteOrder.LITTLE_ENDIAN)
        val id = buf.int
        if (id != AdbSyncConstants.ID_STAT) return null
        val mode = buf.int
        val size = buf.int.toLong() and 0xFFFFFFFFL
        val mtime = buf.int.toLong() and 0xFFFFFFFFL
        val exists = mode != 0 || size != 0L || mtime != 0L
        return AdbSyncStat(exists = exists, mode = mode, size = size, mtime = mtime)
    }

    fun parseDentHeader(bytes: ByteArray): Pair<AdbSyncEntry, Int>? {
        if (bytes.size < 20) return null
        val buf = ByteBuffer.wrap(bytes, 0, 20).order(ByteOrder.LITTLE_ENDIAN)
        val id = buf.int
        if (id != AdbSyncConstants.ID_DENT) return null
        val mode = buf.int
        val size = buf.int.toLong() and 0xFFFFFFFFL
        val mtime = buf.int.toLong() and 0xFFFFFFFFL
        val nameLen = buf.int
        if (nameLen < 0 || nameLen > 4096) return null
        val entry = AdbSyncEntry(
            name = "",
            fullPath = "",
            mode = mode,
            size = size,
            mtime = mtime
        )
        return Pair(entry, nameLen)
    }
}

enum class AdbSideloadState {
    IDLE,
    SENDING,
    INSTALLING_ON_DEVICE,
    COMPLETED,
    FAILED,
    CANCELLED
}

data class AdbSideloadProgress(
    val state: AdbSideloadState = AdbSideloadState.IDLE,
    val fileName: String = "",
    val percent: Int = 0,
    val uniqueBytesSent: Long = 0L,
    val totalBytes: Long = 0L,
    val speedMbPerSec: Double = 0.0,
    val statusMessage: String = "Ready"
)

data class AdbBannerInfo(
    val mode: FastbootMode,
    val productName: String,
    val rawBanner: String
)

data class AdbMessage(
    val command: Int,
    val arg0: Int,
    val arg1: Int,
    val dataLength: Int,
    val dataCheck: Int,
    val magic: Int,
    val payload: ByteArray = ByteArray(0)
) {
    fun headerBytes(): ByteArray {
        val buffer = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
        buffer.putInt(command)
        buffer.putInt(arg0)
        buffer.putInt(arg1)
        buffer.putInt(dataLength)
        buffer.putInt(dataCheck)
        buffer.putInt(magic)
        return buffer.array()
    }

    fun toBytes(): ByteArray {
        val buffer = ByteBuffer.allocate(24 + payload.size).order(ByteOrder.LITTLE_ENDIAN)
        buffer.putInt(command)
        buffer.putInt(arg0)
        buffer.putInt(arg1)
        buffer.putInt(dataLength)
        buffer.putInt(dataCheck)
        buffer.putInt(magic)
        if (payload.isNotEmpty()) {
            buffer.put(payload)
        }
        return buffer.array()
    }

    companion object {
        fun computeChecksum(payload: ByteArray): Int {
            var sum = 0
            for (b in payload) {
                sum += (b.toInt() and 0xFF)
            }
            return sum
        }

        fun create(command: Int, arg0: Int, arg1: Int, payload: ByteArray = ByteArray(0)): AdbMessage {
            val magic = command xor -0x1
            return AdbMessage(
                command = command,
                arg0 = arg0,
                arg1 = arg1,
                dataLength = payload.size,
                dataCheck = computeChecksum(payload),
                magic = magic,
                payload = payload
            )
        }

        fun parseHeader(bytes: ByteArray): AdbMessage? {
            if (bytes.size < 24) return null
            val buffer = ByteBuffer.wrap(bytes, 0, 24).order(ByteOrder.LITTLE_ENDIAN)
            val command = buffer.int
            val arg0 = buffer.int
            val arg1 = buffer.int
            val dataLength = buffer.int
            val dataCheck = buffer.int
            val magic = buffer.int

            if (command xor -0x1 != magic || dataLength < 0 || dataLength > 16 * 1024 * 1024) return null
            return AdbMessage(command, arg0, arg1, dataLength, dataCheck, magic)
        }

        fun parseBanner(raw: String): AdbBannerInfo {
            val clean = raw.trimEnd('\u0000', '\r', '\n', ' ')
            val prefix = clean.substringBefore(':').lowercase()
            val mode = when (prefix) {
                "sideload" -> FastbootMode.ADB_SIDELOAD
                "recovery", "rescue" -> FastbootMode.ADB_RECOVERY
                else -> FastbootMode.ADB
            }
            val props = clean.substringAfter("::", "")
            var model: String? = null
            var name: String? = null
            var device: String? = null
            for (part in props.split(';')) {
                val kv = part.split('=', limit = 2)
                if (kv.size == 2) {
                    when (kv[0].trim()) {
                        "ro.product.model" -> model = kv[1].trim()
                        "ro.product.name" -> name = kv[1].trim()
                        "ro.product.device" -> device = kv[1].trim()
                    }
                }
            }
            val friendlyName = model?.takeIf { it.isNotBlank() }
                ?: device?.takeIf { it.isNotBlank() }
                ?: name?.takeIf { it.isNotBlank() }
                ?: when (mode) {
                    FastbootMode.ADB_SIDELOAD -> "Recovery Sideload"
                    FastbootMode.ADB_RECOVERY -> "ADB Recovery"
                    else -> "Android ADB"
                }
            return AdbBannerInfo(mode = mode, productName = friendlyName, rawBanner = clean)
        }
    }
}

object AdbRsaKeyManager {
    private const val RSA_KEY_WORDS = 64 // 2048-bit key = 64 x uint32
    private const val RSA_KEY_BYTES = RSA_KEY_WORDS * 4 // 256 bytes

    // ASN.1 DER DigestInfo prefix for SHA-1 (15 bytes) expected by AOSP RSA_verify(NID_sha1, token_20B, ...)
    val SHA1_DIGEST_INFO_PREFIX = byteArrayOf(
        0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2B, 0x0E,
        0x03, 0x02, 0x1A, 0x05, 0x00, 0x04, 0x14
    )

    private const val BASE64_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"

    fun loadOrCreateKeyPair(storageDir: File?): KeyPair {
        if (storageDir != null) {
            try {
                if (!storageDir.exists()) storageDir.mkdirs()
                val privFile = File(storageDir, "leaf_adb_private.pk8")
                val pubFile = File(storageDir, "leaf_adb_public.x509")
                if (privFile.exists() && pubFile.exists()) {
                    val kf = KeyFactory.getInstance("RSA")
                    val priv = kf.generatePrivate(PKCS8EncodedKeySpec(privFile.readBytes()))
                    val pub = kf.generatePublic(X509EncodedKeySpec(pubFile.readBytes()))
                    return KeyPair(pub, priv)
                }
            } catch (_: Exception) {}
        }

        val gen = KeyPairGenerator.getInstance("RSA")
        gen.initialize(2048)
        val kp = gen.generateKeyPair()

        if (storageDir != null) {
            try {
                if (!storageDir.exists()) storageDir.mkdirs()
                File(storageDir, "leaf_adb_private.pk8").writeBytes(kp.private.encoded)
                File(storageDir, "leaf_adb_public.x509").writeBytes(kp.public.encoded)
            } catch (_: Exception) {}
        }
        return kp
    }

    /**
     * Serializes a 2048-bit RSA public key into the AOSP 524-byte `RSAPublicKey` wire struct,
     * Base64-encoded with the host identifier comment and null terminator.
     */
    fun encodeAndroidPublicKeyPayload(
        publicKey: RSAPublicKey,
        comment: String = "sid_imp@leafflasher"
    ): ByteArray {
        val struct = encodeAndroidPublicKeyStruct(publicKey)
        val b64 = encodeBase64NoWrap(struct)
        return "$b64 $comment\u0000".toByteArray(Charsets.UTF_8)
    }

    fun encodeAndroidPublicKeyStruct(publicKey: RSAPublicKey): ByteArray {
        val modulus = publicKey.modulus
        val exponent = publicKey.publicExponent.toInt()
        val r32 = BigInteger.ONE.shiftLeft(32)
        val n0inv = r32.subtract(modulus.modInverse(r32)).toLong() and 0xFFFFFFFFL

        val r = BigInteger.ONE.shiftLeft(RSA_KEY_BYTES * 8) // 2^2048
        val rr = r.multiply(r).mod(modulus)

        val modLe = toLittleEndianWordsBytes(modulus, RSA_KEY_BYTES)
        val rrLe = toLittleEndianWordsBytes(rr, RSA_KEY_BYTES)

        val buf = ByteBuffer.allocate(4 + 4 + RSA_KEY_BYTES + RSA_KEY_BYTES + 4)
            .order(ByteOrder.LITTLE_ENDIAN)
        buf.putInt(RSA_KEY_WORDS)
        buf.putInt(n0inv.toInt())
        buf.put(modLe)
        buf.put(rrLe)
        buf.putInt(exponent)
        return buf.array()
    }

    fun signAuthToken(privateKey: PrivateKey, token: ByteArray): ByteArray {
        val digestInfo = ByteArray(SHA1_DIGEST_INFO_PREFIX.size + token.size)
        System.arraycopy(SHA1_DIGEST_INFO_PREFIX, 0, digestInfo, 0, SHA1_DIGEST_INFO_PREFIX.size)
        System.arraycopy(token, 0, digestInfo, SHA1_DIGEST_INFO_PREFIX.size, token.size)

        return try {
            val sig = Signature.getInstance("NONEwithRSA")
            sig.initSign(privateKey)
            sig.update(digestInfo)
            sig.sign()
        } catch (_: Exception) {
            val cipher = Cipher.getInstance("RSA/ECB/PKCS1Padding")
            cipher.init(Cipher.ENCRYPT_MODE, privateKey)
            cipher.doFinal(digestInfo)
        }
    }

    private fun toLittleEndianWordsBytes(value: BigInteger, targetLen: Int): ByteArray {
        val be = value.toByteArray()
        val fixedBe = ByteArray(targetLen)
        val srcStart = if (be.size > targetLen && be[0].toInt() == 0) be.size - targetLen else maxOf(0, be.size - targetLen)
        val copyLen = minOf(be.size - srcStart, targetLen)
        System.arraycopy(be, srcStart, fixedBe, targetLen - copyLen, copyLen)

        // Reversing full big-endian array converts MSW..LSW BE bytes into LSW..MSW LE uint32 words
        val le = ByteArray(targetLen)
        for (i in 0 until targetLen) {
            le[i] = fixedBe[targetLen - 1 - i]
        }
        return le
    }

    fun encodeBase64NoWrap(input: ByteArray): String {
        val out = StringBuilder(((input.size + 2) / 3) * 4)
        var i = 0
        while (i < input.size) {
            val b0 = input[i++].toInt() and 0xFF
            val hasB1 = i < input.size
            val b1 = if (hasB1) input[i++].toInt() and 0xFF else 0
            val hasB2 = i < input.size
            val b2 = if (hasB2) input[i++].toInt() and 0xFF else 0

            val triple = (b0 shl 16) or (b1 shl 8) or b2
            out.append(BASE64_ALPHABET[(triple ushr 18) and 0x3F])
            out.append(BASE64_ALPHABET[(triple ushr 12) and 0x3F])
            out.append(if (hasB1) BASE64_ALPHABET[(triple ushr 6) and 0x3F] else '=')
            out.append(if (hasB2) BASE64_ALPHABET[triple and 0x3F] else '=')
        }
        return out.toString()
    }
}

class AdbUsbDevice(
    val usbDevice: UsbDevice,
    private val connection: UsbDeviceConnection,
    private val usbInterface: UsbInterface,
    private val inEndpoint: UsbEndpoint,
    private val outEndpoint: UsbEndpoint,
    private val keyStorageDir: File? = null,
    private val isDevicePresent: () -> Boolean = { true }
) {
    private sealed class ReadOutcome {
        data class Packet(val message: AdbMessage) : ReadOutcome()
        object Timeout : ReadOutcome()
        object IoError : ReadOutcome()
    }

    private val ioMutex = Mutex()
    private val nextLocalStreamId = java.util.concurrent.atomic.AtomicInteger(1)

    @Volatile
    private var closed = false

    @Volatile
    var isAuthorized = false
        private set

    @Volatile
    var lastAuthRequestedByTarget = false
        private set

    @Volatile
    var detectedMode: FastbootMode = FastbootMode.ADB
        private set

    @Volatile
    var productName: String = "ADB Device"
        private set

    @Volatile
    var negotiatedMaxPayload: Int = AdbConstants.LEGACY_MAX_PAYLOAD
        private set

    @Volatile
    private var activeBulkOutChunk = 64 * 1024
    private var outScratch: ByteArray? = null
    private val rxChunkBuf = ByteArray(maxOf(inEndpoint.maxPacketSize, 64 * 1024))
    private val rxStash = ByteArray(64 * 1024)
    private var rxStashPos = 0
    private var rxStashLimit = 0

    val isConnected: Boolean
        get() = !closed

    private fun clearRxStash() {
        rxStashPos = 0
        rxStashLimit = 0
    }

    private fun appendToRxStash(src: ByteArray, offset: Int, len: Int) {
        if (len <= 0) return
        val availableTail = rxStash.size - rxStashLimit
        if (availableTail < len) {
            val remaining = rxStashLimit - rxStashPos
            if (rxStashPos > 0) {
                System.arraycopy(rxStash, rxStashPos, rxStash, 0, remaining)
                rxStashPos = 0
                rxStashLimit = remaining
            }
            if (rxStash.size - rxStashLimit < len) {
                // Overflow safety: reset stash rather than corrupting framing
                rxStashPos = 0
                rxStashLimit = 0
            }
        }
        val toCopy = minOf(len, rxStash.size - rxStashLimit)
        System.arraycopy(src, offset, rxStash, rxStashLimit, toCopy)
        rxStashLimit += toCopy
    }

    private fun drainStaleInPackets() {
        clearRxStash()
        repeat(4) {
            val n = try {
                connection.bulkTransfer(inEndpoint, rxChunkBuf, rxChunkBuf.size, 35)
            } catch (_: Exception) {
                -1
            }
            if (n <= 0) return
        }
    }

    private fun writeRawOut(bytes: ByteArray, length: Int, timeoutMs: Int): Boolean {
        var offset = 0
        while (offset < length && !closed) {
            val maxTransfer = activeBulkOutChunk
            val chunkLen = minOf(maxTransfer, length - offset)
            val written = if (offset == 0) {
                connection.bulkTransfer(outEndpoint, bytes, chunkLen, timeoutMs)
            } else {
                var scratch = outScratch
                if (scratch == null || scratch.size < chunkLen) {
                    scratch = ByteArray(maxTransfer)
                    outScratch = scratch
                }
                System.arraycopy(bytes, offset, scratch, 0, chunkLen)
                connection.bulkTransfer(outEndpoint, scratch, chunkLen, timeoutMs)
            }
            if (written <= 0) {
                if (offset == 0 && activeBulkOutChunk > 16 * 1024) {
                    activeBulkOutChunk = 16 * 1024
                    continue
                }
                return false
            }
            offset += written
        }
        return offset == length
    }

    /**
     * In AOSP ADB USB transport (`transport_usb.cpp`), header (24 bytes) and payload must be
     * submitted as distinct USB bulk transfers so FunctionFS gadgets never truncate payloads.
     */
    private fun sendPacket(msg: AdbMessage, timeoutMs: Int = 5000): Boolean {
        if (closed) return false
        val hdr = msg.headerBytes()
        if (!writeRawOut(hdr, hdr.size, timeoutMs)) return false
        if (msg.payload.isNotEmpty()) {
            if (!writeRawOut(msg.payload, msg.payload.size, timeoutMs)) return false
        }
        return true
    }

    private fun sendPacketSlice(
        command: Int,
        arg0: Int,
        arg1: Int,
        buffer: ByteArray,
        length: Int,
        timeoutMs: Int = 10000
    ): Boolean {
        if (closed) return false
        var sum = 0
        for (i in 0 until length) {
            sum += (buffer[i].toInt() and 0xFF)
        }
        val hdrBuf = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
        hdrBuf.putInt(command)
        hdrBuf.putInt(arg0)
        hdrBuf.putInt(arg1)
        hdrBuf.putInt(length)
        hdrBuf.putInt(sum)
        hdrBuf.putInt(command xor -0x1)
        if (!writeRawOut(hdrBuf.array(), 24, timeoutMs)) return false
        if (length > 0) {
            if (!writeRawOut(buffer, length, timeoutMs)) return false
        }
        return true
    }

    private fun readBytesExact(out: ByteArray, outOffset: Int, len: Int, timeoutMs: Int): ReadOutcome {
        var got = 0
        while (got < len && !closed) {
            val stashAvail = rxStashLimit - rxStashPos
            if (stashAvail > 0) {
                val take = minOf(len - got, stashAvail)
                System.arraycopy(rxStash, rxStashPos, out, outOffset + got, take)
                rxStashPos += take
                got += take
                if (rxStashPos == rxStashLimit) {
                    rxStashPos = 0
                    rxStashLimit = 0
                }
                continue
            }

            if (!isDevicePresent()) return ReadOutcome.IoError
            val startMs = System.currentTimeMillis()
            val n = try {
                connection.bulkTransfer(inEndpoint, rxChunkBuf, rxChunkBuf.size, timeoutMs)
            } catch (_: Exception) {
                -1
            }
            if (n < 0) {
                val elapsed = System.currentTimeMillis() - startMs
                return if (!isDevicePresent() || (timeoutMs >= 300 && elapsed < 90L)) {
                    ReadOutcome.IoError
                } else {
                    ReadOutcome.Timeout
                }
            }
            if (n == 0) continue

            val take = minOf(len - got, n)
            System.arraycopy(rxChunkBuf, 0, out, outOffset + got, take)
            got += take
            if (n > take) {
                appendToRxStash(rxChunkBuf, take, n - take)
            }
        }
        return if (got == len) ReadOutcome.Packet(AdbMessage.create(0, 0, 0)) else ReadOutcome.IoError
    }

    private fun readPacketOutcome(timeoutMs: Int = 1500): ReadOutcome {
        if (closed) return ReadOutcome.IoError
        val hdrBytes = ByteArray(24)
        when (readBytesExact(hdrBytes, 0, 24, timeoutMs)) {
            is ReadOutcome.Timeout -> return ReadOutcome.Timeout
            is ReadOutcome.IoError -> return ReadOutcome.IoError
            is ReadOutcome.Packet -> Unit
        }

        val header = AdbMessage.parseHeader(hdrBytes)
        if (header == null) {
            // Re-sync stash if corrupt/half header arrived across reconnect boundary
            clearRxStash()
            return ReadOutcome.IoError
        }
        val len = header.dataLength
        if (len == 0) return ReadOutcome.Packet(header)

        val payload = ByteArray(len)
        val payloadDeadline = System.currentTimeMillis() + maxOf(timeoutMs.toLong() * 3L, 4500L)
        var got = 0
        while (got < len && !closed) {
            val stashAvail = rxStashLimit - rxStashPos
            if (stashAvail > 0) {
                val take = minOf(len - got, stashAvail)
                System.arraycopy(rxStash, rxStashPos, payload, got, take)
                rxStashPos += take
                got += take
                if (rxStashPos == rxStashLimit) {
                    rxStashPos = 0
                    rxStashLimit = 0
                }
                continue
            }
            if (System.currentTimeMillis() >= payloadDeadline) return ReadOutcome.Timeout
            if (!isDevicePresent()) return ReadOutcome.IoError
            val startMs = System.currentTimeMillis()
            val n = try {
                connection.bulkTransfer(inEndpoint, rxChunkBuf, rxChunkBuf.size, timeoutMs)
            } catch (_: Exception) {
                -1
            }
            if (n < 0) {
                val elapsed = System.currentTimeMillis() - startMs
                if (!isDevicePresent() || (timeoutMs >= 300 && elapsed < 90L)) {
                    return ReadOutcome.IoError
                }
                continue
            }
            if (n == 0) continue
            val take = minOf(len - got, n)
            System.arraycopy(rxChunkBuf, 0, payload, got, take)
            got += take
            if (n > take) {
                appendToRxStash(rxChunkBuf, take, n - take)
            }
        }
        return if (got == len) ReadOutcome.Packet(header.copy(payload = payload)) else ReadOutcome.IoError
    }

    private fun readPacket(timeoutMs: Int = 1500): AdbMessage? {
        return when (val res = readPacketOutcome(timeoutMs)) {
            is ReadOutcome.Packet -> res.message
            else -> null
        }
    }

    private fun sendOkay(localId: Int, remoteId: Int) {
        sendPacket(AdbMessage.create(AdbConstants.A_OKAY, localId, remoteId), 3000)
    }

    private fun sendClose(localId: Int, remoteId: Int) {
        sendPacket(AdbMessage.create(AdbConstants.A_CLSE, localId, remoteId), 2000)
    }

    suspend fun connectHandshake(
        waitForUserAuthMs: Long = 8_000L,
        onWaitingForUserAuth: (Boolean) -> Unit = {}
    ): AdbBannerInfo? = withContext(Dispatchers.IO) {
        ioMutex.withLock {
            currentCoroutineContext().ensureActive()
            if (closed || !isDevicePresent()) return@withLock null
            lastAuthRequestedByTarget = false

            val keyPair = try {
                AdbRsaKeyManager.loadOrCreateKeyPair(keyStorageDir)
            } catch (_: Exception) {
                null
            }

            drainStaleInPackets()

            val primaryCnxn = AdbMessage.create(
                AdbConstants.A_CNXN,
                AdbConstants.A_VERSION,
                AdbConstants.MAX_PAYLOAD,
                "host::features=shell_v2,cmd\u0000".toByteArray(Charsets.UTF_8)
            )
            val compactCnxn = AdbMessage.create(
                AdbConstants.A_CNXN,
                AdbConstants.A_VERSION,
                AdbConstants.MAX_PAYLOAD,
                "host::\u0000".toByteArray(Charsets.UTF_8)
            )
            if (!sendPacket(primaryCnxn, 2000)) {
                if (!isDevicePresent() || closed) return@withLock null
                Thread.sleep(200)
                currentCoroutineContext().ensureActive()
                if (!sendPacket(primaryCnxn, 2000)) return@withLock null
            }

            var authStage = 0 // 0 = none sent, 1 = RSA signature sent, 2 = RSA public key sent
            var deadline = System.currentTimeMillis() + 3600L
            var cnxnRetryStage = 0
            var nextCnxnRetryAt = System.currentTimeMillis() + 1000L
            var connectedInfo: AdbBannerInfo? = null
            var consecIoErrors = 0

            while (System.currentTimeMillis() < deadline && !closed && isDevicePresent()) {
                currentCoroutineContext().ensureActive()
                if (authStage == 0 && cnxnRetryStage < 2 && System.currentTimeMillis() >= nextCnxnRetryAt) {
                    val pktToSend = if (cnxnRetryStage == 0) primaryCnxn else compactCnxn
                    cnxnRetryStage++
                    nextCnxnRetryAt = System.currentTimeMillis() + 1000L
                    if (!sendPacket(pktToSend, 1500)) break
                }

                when (val outcome = readPacketOutcome(550)) {
                    is ReadOutcome.Timeout -> {
                        consecIoErrors = 0
                        continue
                    }
                    is ReadOutcome.IoError -> {
                        consecIoErrors++
                        if (consecIoErrors >= 2 || authStage >= 1 || !isDevicePresent()) {
                            break
                        }
                        continue
                    }
                    is ReadOutcome.Packet -> {
                        consecIoErrors = 0
                        val pkt = outcome.message
                        when (pkt.command) {
                            AdbConstants.A_CNXN -> {
                                val remoteMax = if (pkt.arg1 > 0) pkt.arg1 else AdbConstants.LEGACY_MAX_PAYLOAD
                                negotiatedMaxPayload = minOf(remoteMax, AdbConstants.MAX_PAYLOAD).coerceAtLeast(4096)
                                val info = AdbMessage.parseBanner(String(pkt.payload, Charsets.UTF_8))
                                detectedMode = info.mode
                                productName = info.productName
                                isAuthorized = true
                                lastAuthRequestedByTarget = false
                                connectedInfo = info
                                break
                            }

                            AdbConstants.A_AUTH -> {
                                if (pkt.arg0 == AdbConstants.AUTH_TOKEN && keyPair != null) {
                                    when (authStage) {
                                        0 -> {
                                            authStage = 1
                                            val sig = AdbRsaKeyManager.signAuthToken(keyPair.private, pkt.payload)
                                            sendPacket(
                                                AdbMessage.create(AdbConstants.A_AUTH, AdbConstants.AUTH_SIGNATURE, 0, sig),
                                                2500
                                            )
                                            deadline = maxOf(deadline, System.currentTimeMillis() + 2500L)
                                        }
                                        1 -> {
                                            authStage = 2
                                            lastAuthRequestedByTarget = true
                                            val rsaPub = keyPair.public as? RSAPublicKey
                                            if (rsaPub != null) {
                                                val pubPayload = AdbRsaKeyManager.encodeAndroidPublicKeyPayload(rsaPub)
                                                sendPacket(
                                                    AdbMessage.create(AdbConstants.A_AUTH, AdbConstants.AUTH_RSAPUBLICKEY, 0, pubPayload),
                                                    2500
                                                )
                                                onWaitingForUserAuth(true)
                                                deadline = System.currentTimeMillis() + waitForUserAuthMs
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            onWaitingForUserAuth(false)
            connectedInfo
        }
    }

    suspend fun reboot(target: String): Boolean = withContext(Dispatchers.IO) {
        if (!isAuthorized) {
            connectHandshake() ?: return@withContext false
        }
        ioMutex.withLock {
            if (closed || !isAuthorized) return@withContext false
            val localId = nextLocalStreamId.getAndIncrement()
            val cleanTarget = when (target.lowercase().trim()) {
                "system", "" -> ""
                "fastbootd" -> "fastboot"
                else -> target.lowercase().trim()
            }
            val dest = "reboot:$cleanTarget\u0000".toByteArray(Charsets.UTF_8)
            val sent = sendPacket(AdbMessage.create(AdbConstants.A_OPEN, localId, 0, dest), 3000)
            if (!sent) {
                close()
                return@withLock false
            }

            // Wait briefly for OKAY or CLSE; USB drop here means kernel initiated reboot
            try {
                readPacket(800)
            } catch (_: Exception) {}
            true
        }
    }

    suspend fun rebootToBootloader(): Boolean = reboot("bootloader")
    suspend fun rebootToFastbootd(): Boolean = reboot("fastboot")
    suspend fun rebootToRecovery(): Boolean = reboot("recovery")
    suspend fun rebootToSideload(): Boolean = reboot("sideload")
    suspend fun rebootToSideloadAutoReboot(): Boolean = reboot("sideload-auto-reboot")

    suspend fun executeCommand(cmd: String, timeoutMs: Long = 8000L): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val clean = cmd.trim().removePrefix("adb").trim()
        if (clean.startsWith("reboot")) {
            val target = clean.removePrefix("reboot").trim()
            val ok = reboot(target)
            val label = target.ifBlank { "system" }
            return@withContext Pair(ok, if (ok) "Rebooting device to $label..." else "Reboot failed")
        }
        if (clean == "devices") {
            return@withContext Pair(true, "$productName\t${detectedMode.name}")
        }
        if (detectedMode == FastbootMode.ADB_SIDELOAD) {
            return@withContext Pair(false, "Device is in ADB Sideload mode — select a ZIP on the Sideload tab")
        }
        if (!isAuthorized) {
            connectHandshake() ?: return@withContext Pair(false, "ADB unauthorized — check target phone prompt")
        }

        ioMutex.withLock {
            if (closed || !isAuthorized) return@withLock Pair(false, "ADB device not connected")
            val localId = nextLocalStreamId.getAndIncrement()
            val service = when {
                clean.startsWith("shell:") -> clean
                clean.startsWith("shell ") -> "shell:" + clean.removePrefix("shell ").trim()
                clean == "shell" -> "shell:"
                else -> "shell:$clean"
            }
            val openMsg = AdbMessage.create(AdbConstants.A_OPEN, localId, 0, "$service\u0000".toByteArray(Charsets.UTF_8))
            if (!sendPacket(openMsg, 3000)) {
                close()
                return@withLock Pair(false, "Failed to send ADB command")
            }

            var remoteId = 0
            val out = StringBuilder()
            val deadline = System.currentTimeMillis() + timeoutMs.coerceAtLeast(1500L)

            while (System.currentTimeMillis() < deadline && !closed) {
                when (val outcome = readPacketOutcome(1500)) {
                    is ReadOutcome.Packet -> {
                        val pkt = outcome.message
                        when (pkt.command) {
                            AdbConstants.A_OKAY -> {
                                if (remoteId == 0) remoteId = pkt.arg0
                            }
                            AdbConstants.A_WRTE -> {
                                if (remoteId == 0) remoteId = pkt.arg0
                                if (pkt.payload.isNotEmpty()) {
                                    out.append(String(pkt.payload, Charsets.UTF_8))
                                }
                                if (remoteId != 0) sendOkay(localId, remoteId)
                            }
                            AdbConstants.A_CLSE -> {
                                if (remoteId != 0) sendClose(localId, remoteId)
                                return@withLock Pair(true, out.toString().trim().ifEmpty { "Command completed" })
                            }
                        }
                    }
                    is ReadOutcome.Timeout -> continue
                    is ReadOutcome.IoError -> break
                }
            }
            if (remoteId != 0 && !closed) {
                sendClose(localId, remoteId)
            }
            Pair(true, out.toString().trim().ifEmpty { "Command completed" })
        }
    }

    private fun shellEscape(path: String): String =
        "'" + path.replace("'", "'\"'\"'") + "'"

    /**
     * Runs a POSIX shell command via `adb shell` and captures the real exit code marker
     * so file operations (`cp`, `mv`, `rm`, `mkdir`, `touch`) report accurate pass/fail status.
     */
    suspend fun executeShellChecked(shellCmd: String, timeoutMs: Long = 15000L): Pair<Boolean, String> {
        val marker = "__LEAF_RC:"
        val wrapped = "($shellCmd) 2>&1; echo $marker$?"
        val (ok, output) = executeCommand(wrapped, timeoutMs = timeoutMs)
        if (!ok) return Pair(false, output)
        val idx = output.lastIndexOf(marker)
        if (idx < 0) return Pair(true, output)
        val rcStr = output.substring(idx + marker.length).trim().lineSequence().firstOrNull()?.trim() ?: ""
        val rc = rcStr.toIntOrNull()
        val body = output.substring(0, idx).trim()
        return if (rc == 0) {
            Pair(true, body.ifEmpty { "Done" })
        } else {
            Pair(false, body.ifEmpty { "Command exited with code ${rc ?: "?"}" })
        }
    }

    suspend fun shellCopy(srcPath: String, destDir: String): Pair<Boolean, String> {
        val s = shellEscape(srcPath)
        val d = shellEscape(destDir.trimEnd('/').ifEmpty { "/" })
        return executeShellChecked("cp -rf $s $d/", timeoutMs = 30000L)
    }

    suspend fun shellMove(srcPath: String, destDir: String): Pair<Boolean, String> {
        val s = shellEscape(srcPath)
        val d = shellEscape(destDir.trimEnd('/').ifEmpty { "/" })
        return executeShellChecked("mv -f $s $d/", timeoutMs = 30000L)
    }

    suspend fun shellRename(srcPath: String, newPath: String): Pair<Boolean, String> {
        return executeShellChecked("mv ${shellEscape(srcPath)} ${shellEscape(newPath)}")
    }

    suspend fun shellDelete(paths: List<String>): Pair<Boolean, String> {
        if (paths.isEmpty()) return Pair(true, "Nothing to delete")
        val args = paths.joinToString(" ") { shellEscape(it) }
        return executeShellChecked("rm -rf $args", timeoutMs = 20000L)
    }

    suspend fun shellCreateFolder(dirPath: String): Pair<Boolean, String> {
        return executeShellChecked("mkdir -p ${shellEscape(dirPath)}")
    }

    suspend fun shellCreateFile(filePath: String): Pair<Boolean, String> {
        return executeShellChecked("touch ${shellEscape(filePath)}")
    }

    /**
     * Lists directory contents over `adb shell` resolving directory symlinks (`ls -laL '<dir>/'`)
     * as a reliable fallback when `sync: LIST` returns empty or fails on FUSE/symlinked `/sdcard` paths.
     */
    suspend fun shellListDir(remoteDir: String): Pair<Boolean, List<AdbSyncEntry>> {
        val norm = if (remoteDir.isBlank() || remoteDir == "/") "/" else remoteDir.trimEnd('/')
        val dirArg = if (norm == "/") "/" else "$norm/"
        val q = shellEscape(dirArg)
        val (ok, raw) = executeShellChecked("ls -laL $q 2>/dev/null || ls -la $q", timeoutMs = 12000L)
        if (!ok && raw.isBlank()) return Pair(false, emptyList())
        val isoRegex = Regex("""^\S+\s+\d+\s+\S+\s+\S+\s+(\d+)\s+\d{4}-\d{2}-\d{2}\s+\d{2}:\d{2}(?::\d{2})?\s+(.+)$""")
        val unixRegex = Regex("""^\S+\s+\d+\s+\S+\s+\S+\s+(\d+)\s+[A-Za-z]{3}\s+\d{1,2}\s+(?:\d{2}:\d{2}|\d{4})\s+(.+)$""")
        val out = ArrayList<AdbSyncEntry>()
        for (line in raw.lineSequence()) {
            val s = line.trim()
            if (s.length < 10 || s.startsWith("total ") || s.startsWith("ls:")) continue
            val typeCh = s[0]
            if (typeCh !in charArrayOf('d', '-', 'l', 'c', 'b', 'p', 's')) continue
            val m = isoRegex.find(s) ?: unixRegex.find(s)
            val sizeVal: Long
            var entryName: String
            if (m != null) {
                sizeVal = m.groupValues[1].toLongOrNull() ?: 0L
                entryName = m.groupValues[2]
            } else {
                val toks = s.split(Regex("\\s+"), limit = 8)
                if (toks.size < 6) continue
                sizeVal = toks.subList(1, minOf(6, toks.size)).firstOrNull { it.toLongOrNull() != null }?.toLongOrNull() ?: 0L
                val colonIdx = toks.indexOfFirst { ":" in it && it.length <= 8 }
                entryName = if (colonIdx in 0 until toks.lastIndex) {
                    toks.subList(colonIdx + 1, toks.size).joinToString(" ")
                } else {
                    toks.last()
                }
            }
            if (typeCh == 'l' && " -> " in entryName) {
                entryName = entryName.substringBefore(" -> ").trim()
            }
            if (entryName.isBlank() || entryName == "." || entryName == "..") continue
            val fullPath = if (norm == "/") "/$entryName" else "$norm/$entryName"
            val modeVal = when (typeCh) {
                'd' -> AdbSyncConstants.S_IFDIR or 0x1ED
                'l' -> AdbSyncConstants.S_IFLNK or 0x1FF
                else -> AdbSyncConstants.S_IFREG or 0x1A4
            }
            out.add(AdbSyncEntry(name = entryName, fullPath = fullPath, mode = modeVal, size = if (typeCh == 'd' || typeCh == 'l') 0L else sizeVal, mtime = 0L))
        }
        val sorted = out.sortedWith(compareBy<AdbSyncEntry> { !(it.isDirectory || it.isSymlink) }.thenBy { it.name.lowercase() })
        return Pair(ok || sorted.isNotEmpty(), sorted)
    }

    /**
     * Executes AOSP ADB Sideload (`sideload-host:<size>:<block_size>` with fallback to legacy
     * `sideload:<size>`) over an active Recovery Sideload USB connection.
     */
    suspend fun sideloadZip(
        fileName: String,
        totalBytes: Long,
        openSeekableChannel: () -> Pair<Closeable?, FileChannel?>,
        isCancelled: () -> Boolean,
        onProgress: (AdbSideloadProgress) -> Unit
    ): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        if (totalBytes <= 0L) {
            return@withContext Pair(false, "Selected ZIP file is empty or unreadable")
        }
        if (!isAuthorized) {
            connectHandshake() ?: return@withContext Pair(false, "ADB Sideload handshake failed")
        }

        ioMutex.withLock {
            if (closed) return@withLock Pair(false, "USB device disconnected")

            var channelOwner: Closeable? = null
            var channel: FileChannel? = null

            try {
                val opened = openSeekableChannel()
                channelOwner = opened.first
                channel = opened.second
                if (channel == null) {
                    return@withLock Pair(false, "Cannot open seekable stream for $fileName")
                }

                onProgress(
                    AdbSideloadProgress(
                        state = AdbSideloadState.SENDING,
                        fileName = fileName,
                        percent = 0,
                        uniqueBytesSent = 0L,
                        totalBytes = totalBytes,
                        speedMbPerSec = 0.0,
                        statusMessage = "Connecting to ADB Sideload..."
                    )
                )

                val blockSize = AdbConstants.SIDELOAD_BLOCK_SIZE
                val localId = nextLocalStreamId.getAndIncrement()
                val hostService = "sideload-host:$totalBytes:$blockSize\u0000".toByteArray(Charsets.UTF_8)
                if (!sendPacket(AdbMessage.create(AdbConstants.A_OPEN, localId, 0, hostService), 5000)) {
                    return@withLock Pair(false, "Failed to start sideload-host service")
                }

                // Wait for OKAY or CLSE (CLSE means pre-5.0 recovery only supports legacy `sideload:<size>`)
                var remoteId = 0
                var needLegacyFallback = false
                val initDeadline = System.currentTimeMillis() + 8000L
                while (System.currentTimeMillis() < initDeadline && !closed && !isCancelled()) {
                    val pkt = when (val outcome = readPacketOutcome(1500)) {
                        is ReadOutcome.Packet -> outcome.message
                        is ReadOutcome.Timeout -> continue
                        is ReadOutcome.IoError -> {
                            close()
                            return@withLock Pair(false, "USB connection lost starting sideload")
                        }
                    }
                    when (pkt.command) {
                        AdbConstants.A_OKAY -> {
                            remoteId = pkt.arg0
                            break
                        }
                        AdbConstants.A_CLSE -> {
                            needLegacyFallback = true
                            break
                        }
                    }
                }

                if (isCancelled()) {
                    if (remoteId != 0) sendClose(localId, remoteId)
                    return@withLock Pair(false, "Sideload cancelled")
                }

                if (needLegacyFallback) {
                    return@withLock runLegacySequentialSideload(
                        fileName = fileName,
                        totalBytes = totalBytes,
                        channel = channel,
                        isCancelled = isCancelled,
                        onProgress = onProgress
                    )
                }

                if (remoteId == 0) {
                    return@withLock Pair(false, "Recovery did not acknowledge sideload-host")
                }

                val totalBlocks = ((totalBytes + blockSize - 1L) / blockSize).toInt().coerceAtLeast(1)
                val trackSeenBlocks = totalBlocks <= 262_144 // Up to 16 GB in 64 KB blocks
                val seenBlocks = if (trackSeenBlocks) BooleanArray(totalBlocks) else null
                var uniqueBytes = 0L
                var totalBytesTransferred = 0L

                val maxChunk = minOf(negotiatedMaxPayload, blockSize).coerceAtLeast(4096)
                val blockBuf = ByteArray(blockSize)
                val packetBuf = ByteArray(maxChunk)

                var speedWindowStart = System.currentTimeMillis()
                var speedWindowBytes = 0L
                var currentSpeedMb = 0.0
                var lastUiUpdateMs = 0L
                var allBlocksServed = false
                var lastActivityMs = System.currentTimeMillis()

                // Track overall idle window (up to 15 minutes during heavy GAPPS / OTA script installs)
                var sideloadIoErrors = 0
                while (!closed && !isCancelled() && isDevicePresent()) {
                    if (System.currentTimeMillis() - lastActivityMs > 900_000L) {
                        sendClose(localId, remoteId)
                        return@withLock Pair(false, "Sideload timed out waiting for recovery")
                    }

                    val pkt = when (val outcome = readPacketOutcome(1500)) {
                        is ReadOutcome.Packet -> {
                            sideloadIoErrors = 0
                            outcome.message
                        }
                        is ReadOutcome.Timeout -> {
                            sideloadIoErrors = 0
                            continue
                        }
                        is ReadOutcome.IoError -> {
                            sideloadIoErrors++
                            if (!isDevicePresent() || sideloadIoErrors >= 3) break
                            continue
                        }
                    }
                    lastActivityMs = System.currentTimeMillis()

                    when (pkt.command) {
                        AdbConstants.A_CLSE -> {
                            sendClose(localId, remoteId)
                            return@withLock if (allBlocksServed) {
                                onProgress(
                                    AdbSideloadProgress(
                                        state = AdbSideloadState.COMPLETED,
                                        fileName = fileName,
                                        percent = 100,
                                        uniqueBytesSent = totalBytes,
                                        totalBytes = totalBytes,
                                        speedMbPerSec = currentSpeedMb,
                                        statusMessage = "Sideload completed"
                                    )
                                )
                                Pair(true, "ADB Sideload completed")
                            } else {
                                Pair(false, "Recovery closed sideload connection")
                            }
                        }

                        AdbConstants.A_WRTE -> {
                            if (pkt.arg0 != 0) remoteId = pkt.arg0
                            sendOkay(localId, remoteId)

                            val cmdStr = String(pkt.payload, Charsets.US_ASCII).trim { it <= ' ' || it == '\u0000' }
                            if (cmdStr == "DONEDONE") {
                                sendClose(localId, remoteId)
                                onProgress(
                                    AdbSideloadProgress(
                                        state = AdbSideloadState.COMPLETED,
                                        fileName = fileName,
                                        percent = 100,
                                        uniqueBytesSent = totalBytes,
                                        totalBytes = totalBytes,
                                        speedMbPerSec = currentSpeedMb,
                                        statusMessage = "Sideload verified & installed"
                                    )
                                )
                                return@withLock Pair(true, "ADB Sideload completed")
                            }
                            if (cmdStr == "FAILFAIL") {
                                sendClose(localId, remoteId)
                                return@withLock Pair(false, "Recovery aborted sideload (FAILFAIL)")
                            }

                            val blockIdx = cmdStr.toLongOrNull() ?: continue
                            val offset = blockIdx * blockSize.toLong()
                            if (offset < 0L || offset >= totalBytes) {
                                sendClose(localId, remoteId)
                                return@withLock Pair(false, "Invalid block request ($blockIdx) from recovery")
                            }

                            val toRead = minOf(blockSize.toLong(), totalBytes - offset).toInt()
                            channel.position(offset)
                            val bb = ByteBuffer.wrap(blockBuf, 0, toRead)
                            while (bb.hasRemaining()) {
                                val r = channel.read(bb)
                                if (r <= 0) break
                            }
                            val actualRead = bb.position()
                            if (actualRead <= 0) {
                                sendClose(localId, remoteId)
                                return@withLock Pair(false, "Unexpected EOF reading ZIP block $blockIdx")
                            }

                            // Send block in chunked A_WRTE packets respecting flow control (A_OKAY per write)
                            var sentInBlock = 0
                            while (sentInBlock < actualRead && !closed && !isCancelled()) {
                                val sliceLen = minOf(maxChunk, actualRead - sentInBlock)
                                System.arraycopy(blockBuf, sentInBlock, packetBuf, 0, sliceLen)
                                if (!sendPacketSlice(AdbConstants.A_WRTE, localId, remoteId, packetBuf, sliceLen, 10_000)) {
                                    return@withLock Pair(false, "USB write error during sideload")
                                }

                                // Wait for A_OKAY before sending next slice
                                var gotAck = false
                                val ackDeadline = System.currentTimeMillis() + 15_000L
                                while (System.currentTimeMillis() < ackDeadline && !closed && !isCancelled()) {
                                    val ack = when (val ackOut = readPacketOutcome(1500)) {
                                        is ReadOutcome.Packet -> ackOut.message
                                        is ReadOutcome.Timeout -> continue
                                        is ReadOutcome.IoError -> {
                                            close()
                                            return@withLock Pair(false, "USB connection lost during sideload")
                                        }
                                    }
                                    if (ack.command == AdbConstants.A_OKAY) {
                                        gotAck = true
                                        break
                                    } else if (ack.command == AdbConstants.A_CLSE) {
                                        sendClose(localId, remoteId)
                                        return@withLock Pair(false, "Recovery closed sideload during transfer")
                                    }
                                }
                                if (!gotAck && !isCancelled()) {
                                    return@withLock Pair(false, "Timed out waiting for sideload ACK")
                                }
                                sentInBlock += sliceLen
                            }

                            if (seenBlocks != null) {
                                val bIdxInt = blockIdx.toInt()
                                if (bIdxInt in seenBlocks.indices && !seenBlocks[bIdxInt]) {
                                    seenBlocks[bIdxInt] = true
                                    uniqueBytes = minOf(totalBytes, uniqueBytes + actualRead)
                                }
                            } else {
                                uniqueBytes = minOf(totalBytes, uniqueBytes + actualRead)
                            }
                            totalBytesTransferred += actualRead
                            speedWindowBytes += actualRead
                            if (uniqueBytes >= totalBytes) {
                                allBlocksServed = true
                            }

                            val now = System.currentTimeMillis()
                            val elapsedSec = (now - speedWindowStart) / 1000.0
                            if (elapsedSec >= 0.4) {
                                currentSpeedMb = (speedWindowBytes / (1024.0 * 1024.0)) / elapsedSec
                                speedWindowStart = now
                                speedWindowBytes = 0L
                            }

                            val pct = ((uniqueBytes * 100) / totalBytes).toInt().coerceIn(0, 100)
                            if (pct >= 100 || now - lastUiUpdateMs >= 65L) {
                                lastUiUpdateMs = now
                                val state = if (allBlocksServed) AdbSideloadState.INSTALLING_ON_DEVICE else AdbSideloadState.SENDING
                                val msg = if (allBlocksServed) {
                                    "Installing $fileName on device..."
                                } else {
                                    "Sending $fileName..."
                                }
                                onProgress(
                                    AdbSideloadProgress(
                                        state = state,
                                        fileName = fileName,
                                        percent = pct,
                                        uniqueBytesSent = uniqueBytes,
                                        totalBytes = totalBytes,
                                        speedMbPerSec = currentSpeedMb,
                                        statusMessage = msg
                                    )
                                )
                            }
                        }
                    }
                }

                if (isCancelled()) {
                    sendClose(localId, remoteId)
                    return@withLock Pair(false, "Sideload cancelled by user")
                }
                Pair(false, "USB connection lost during sideload")
            } finally {
                try { channel?.close() } catch (_: Exception) {}
                try { channelOwner?.close() } catch (_: Exception) {}
            }
        }
    }

    private fun runLegacySequentialSideload(
        fileName: String,
        totalBytes: Long,
        channel: FileChannel,
        isCancelled: () -> Boolean,
        onProgress: (AdbSideloadProgress) -> Unit
    ): Pair<Boolean, String> {
        val localId = nextLocalStreamId.getAndIncrement()
        val legacySvc = "sideload:$totalBytes\u0000".toByteArray(Charsets.UTF_8)
        if (!sendPacket(AdbMessage.create(AdbConstants.A_OPEN, localId, 0, legacySvc), 5000)) {
            return Pair(false, "Failed to open legacy ADB sideload")
        }

        var remoteId = 0
        val openDeadline = System.currentTimeMillis() + 8000L
        while (System.currentTimeMillis() < openDeadline && !closed && !isCancelled()) {
            when (val outcome = readPacketOutcome(1500)) {
                is ReadOutcome.Timeout -> continue
                is ReadOutcome.IoError -> return Pair(false, "USB connection lost during sideload open")
                is ReadOutcome.Packet -> {
                    val pkt = outcome.message
                    if (pkt.command == AdbConstants.A_OKAY) {
                        remoteId = pkt.arg0
                        break
                    } else if (pkt.command == AdbConstants.A_CLSE) {
                        return Pair(false, "Recovery rejected sideload service")
                    }
                }
            }
        }
        if (remoteId == 0) return Pair(false, "Recovery timed out on sideload open")

        channel.position(0L)
        val maxChunk = minOf(negotiatedMaxPayload, AdbConstants.SIDELOAD_BLOCK_SIZE).coerceAtLeast(4096)
        val buf = ByteArray(maxChunk)
        val bb = ByteBuffer.wrap(buf)
        var sentTotal = 0L
        var lastUiMs = 0L
        var speedStart = System.currentTimeMillis()
        var speedBytes = 0L
        var speedMb = 0.0

        while (sentTotal < totalBytes && !closed && !isCancelled()) {
            bb.clear()
            val n = channel.read(bb)
            if (n <= 0) break
            if (!sendPacketSlice(AdbConstants.A_WRTE, localId, remoteId, buf, n, 10_000)) {
                return Pair(false, "USB write failed during sideload")
            }
            var gotAck = false
            val ackDeadline = System.currentTimeMillis() + 15_000L
            while (System.currentTimeMillis() < ackDeadline && !closed && !isCancelled()) {
                when (val outcome = readPacketOutcome(1500)) {
                    is ReadOutcome.Timeout -> continue
                    is ReadOutcome.IoError -> return Pair(false, "USB connection lost waiting for sideload ACK")
                    is ReadOutcome.Packet -> {
                        val ack = outcome.message
                        if (ack.command == AdbConstants.A_OKAY) {
                            gotAck = true
                            break
                        } else if (ack.command == AdbConstants.A_CLSE) {
                            return Pair(false, "Recovery aborted sideload")
                        }
                    }
                }
            }
            if (!gotAck) return Pair(false, "Sideload ACK timeout")

            sentTotal += n
            speedBytes += n
            val now = System.currentTimeMillis()
            val dt = (now - speedStart) / 1000.0
            if (dt >= 0.4) {
                speedMb = (speedBytes / (1024.0 * 1024.0)) / dt
                speedStart = now
                speedBytes = 0L
            }
            val pct = ((sentTotal * 100) / totalBytes).toInt().coerceIn(0, 100)
            if (pct >= 100 || now - lastUiMs >= 65L) {
                lastUiMs = now
                onProgress(
                    AdbSideloadProgress(
                        state = if (sentTotal >= totalBytes) AdbSideloadState.INSTALLING_ON_DEVICE else AdbSideloadState.SENDING,
                        fileName = fileName,
                        percent = pct,
                        uniqueBytesSent = sentTotal,
                        totalBytes = totalBytes,
                        speedMbPerSec = speedMb,
                        statusMessage = if (sentTotal >= totalBytes) "Installing $fileName on device..." else "Sending $fileName..."
                    )
                )
            }
        }

        sendClose(localId, remoteId)
        return if (sentTotal >= totalBytes) {
            onProgress(
                AdbSideloadProgress(
                    state = AdbSideloadState.COMPLETED,
                    fileName = fileName,
                    percent = 100,
                    uniqueBytesSent = totalBytes,
                    totalBytes = totalBytes,
                    speedMbPerSec = speedMb,
                    statusMessage = "Sideload sent to recovery"
                )
            )
            Pair(true, "ADB Sideload completed")
        } else {
            Pair(false, "Sideload stopped prematurely")
        }
    }

    private fun openSyncStream(): Pair<Int, Int>? {
        val localId = nextLocalStreamId.getAndIncrement()
        val openMsg = AdbMessage.create(
            AdbConstants.A_OPEN,
            localId,
            0,
            "sync:\u0000".toByteArray(Charsets.UTF_8)
        )
        if (!sendPacket(openMsg, 5000)) return null
        val deadline = System.currentTimeMillis() + 6000L
        while (System.currentTimeMillis() < deadline && !closed) {
            val pkt = when (val outcome = readPacketOutcome(1500)) {
                is ReadOutcome.Packet -> outcome.message
                is ReadOutcome.Timeout -> continue
                is ReadOutcome.IoError -> {
                    close()
                    return null
                }
            }
            when (pkt.command) {
                AdbConstants.A_OKAY -> return Pair(localId, pkt.arg0)
                AdbConstants.A_CLSE -> return null
            }
        }
        return null
    }

    private fun writeStreamChunked(
        localId: Int,
        remoteId: Int,
        data: ByteArray,
        offset: Int = 0,
        length: Int = data.size
    ): Boolean {
        val maxPayload = negotiatedMaxPayload.coerceIn(1024, AdbConstants.MAX_PAYLOAD)
        var pos = offset
        val end = offset + length
        while (pos < end && !closed) {
            val sliceLen = minOf(maxPayload, end - pos)
            val slice = if (pos == 0 && sliceLen == data.size) {
                data
            } else {
                data.copyOfRange(pos, pos + sliceLen)
            }
            if (!sendPacket(AdbMessage.create(AdbConstants.A_WRTE, localId, remoteId, slice), 10000)) {
                return false
            }
            var gotOkay = false
            val deadline = System.currentTimeMillis() + 10000L
            while (System.currentTimeMillis() < deadline && !closed) {
                val pkt = when (val outcome = readPacketOutcome(1500)) {
                    is ReadOutcome.Packet -> outcome.message
                    is ReadOutcome.Timeout -> continue
                    is ReadOutcome.IoError -> {
                        close()
                        return false
                    }
                }
                when (pkt.command) {
                    AdbConstants.A_OKAY -> {
                        gotOkay = true
                        break
                    }
                    AdbConstants.A_CLSE -> return false
                }
            }
            if (!gotOkay) return false
            pos += sliceLen
        }
        return true
    }

    private class SyncStreamReader(
        private val localId: Int,
        private val remoteId: Int,
        private val readNextPacket: (Int) -> ReadOutcome,
        private val ack: (Int, Int) -> Unit,
        private val isClosed: () -> Boolean
    ) {
        private var buf = ByteArray(128 * 1024)
        private var head = 0
        private var tail = 0
        var streamClosed = false
            private set

        private fun available(): Int = tail - head

        private fun compact() {
            if (head == 0) return
            val len = tail - head
            if (len > 0) {
                System.arraycopy(buf, head, buf, 0, len)
            }
            head = 0
            tail = len
        }

        private fun append(src: ByteArray) {
            if (src.isEmpty()) return
            if (tail + src.size > buf.size) {
                compact()
                if (tail + src.size > buf.size) {
                    val newCap = maxOf(buf.size * 2, tail + src.size)
                    buf = buf.copyOf(newCap)
                }
            }
            System.arraycopy(src, 0, buf, tail, src.size)
            tail += src.size
        }

        fun readExact(dest: ByteArray, length: Int, timeoutMs: Long = 12000L): Boolean {
            val deadline = System.currentTimeMillis() + timeoutMs
            while (available() < length) {
                if (isClosed() || streamClosed) return false
                if (System.currentTimeMillis() >= deadline) return false
                when (val outcome = readNextPacket(1500)) {
                    is ReadOutcome.Packet -> {
                        val pkt = outcome.message
                        when (pkt.command) {
                            AdbConstants.A_WRTE -> {
                                if (pkt.payload.isNotEmpty()) {
                                    append(pkt.payload)
                                }
                                ack(localId, remoteId)
                            }
                            AdbConstants.A_CLSE -> {
                                streamClosed = true
                            }
                        }
                    }
                    is ReadOutcome.Timeout -> continue
                    is ReadOutcome.IoError -> return false
                }
            }
            System.arraycopy(buf, head, dest, 0, length)
            head += length
            if (head == tail) {
                head = 0
                tail = 0
            }
            return true
        }

        fun readIntLe(): Int? {
            val b = ByteArray(4)
            if (!readExact(b, 4)) return null
            return ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN).int
        }
    }

    private fun closeSyncStream(localId: Int, remoteId: Int) {
        sendPacket(AdbMessage.create(AdbConstants.A_WRTE, localId, remoteId, AdbSyncCodec.encodeQuit()), 1500)
        sendClose(localId, remoteId)
    }

    suspend fun syncStat(remotePath: String): AdbSyncStat? = withContext(Dispatchers.IO) {
        if (detectedMode == FastbootMode.ADB_SIDELOAD) return@withContext null
        if (!isAuthorized) {
            connectHandshake() ?: return@withContext null
        }
        ioMutex.withLock {
            if (closed || !isAuthorized) return@withLock null
            val stream = openSyncStream() ?: return@withLock null
            val (localId, remoteId) = stream
            try {
                val req = AdbSyncCodec.encodePathRequest(AdbSyncConstants.ID_STAT, remotePath)
                if (!writeStreamChunked(localId, remoteId, req)) return@withLock null
                val reader = SyncStreamReader(
                    localId = localId,
                    remoteId = remoteId,
                    readNextPacket = { t -> readPacketOutcome(t) },
                    ack = { l, r -> sendOkay(l, r) },
                    isClosed = { closed }
                )
                val resp = ByteArray(16)
                if (!reader.readExact(resp, 16, 6000L)) return@withLock null
                AdbSyncCodec.parseStatResponse(resp)
            } finally {
                closeSyncStream(localId, remoteId)
            }
        }
    }

    suspend fun syncList(remoteDir: String): Pair<Boolean, List<AdbSyncEntry>> = withContext(Dispatchers.IO) {
        if (detectedMode == FastbootMode.ADB_SIDELOAD) {
            return@withContext Pair(false, emptyList())
        }
        if (!isAuthorized) {
            connectHandshake() ?: return@withContext Pair(false, emptyList())
        }
        ioMutex.withLock {
            if (closed || !isAuthorized) return@withContext Pair(false, emptyList())
            val stream = openSyncStream() ?: return@withContext Pair(false, emptyList())
            val (localId, remoteId) = stream
            try {
                val normalized = if (remoteDir == "/") "/" else remoteDir.trimEnd('/')
                val req = AdbSyncCodec.encodePathRequest(AdbSyncConstants.ID_LIST, normalized)
                if (!writeStreamChunked(localId, remoteId, req)) return@withContext Pair(false, emptyList())
                val reader = SyncStreamReader(
                    localId = localId,
                    remoteId = remoteId,
                    readNextPacket = { t -> readPacketOutcome(t) },
                    ack = { l, r -> sendOkay(l, r) },
                    isClosed = { closed }
                )
                val entries = mutableListOf<AdbSyncEntry>()
                val hdr4 = ByteArray(4)
                val dentRest = ByteArray(16)
                while (!closed) {
                    if (!reader.readExact(hdr4, 4, 8000L)) break
                    val id = ByteBuffer.wrap(hdr4).order(ByteOrder.LITTLE_ENDIAN).int
                    when (id) {
                        AdbSyncConstants.ID_DENT -> {
                            if (!reader.readExact(dentRest, 16, 8000L)) break
                            val fullHdr = ByteArray(20)
                            System.arraycopy(hdr4, 0, fullHdr, 0, 4)
                            System.arraycopy(dentRest, 0, fullHdr, 4, 16)
                            val parsed = AdbSyncCodec.parseDentHeader(fullHdr) ?: break
                            val (stub, nameLen) = parsed
                            val nameBytes = ByteArray(nameLen)
                            if (nameLen > 0 && !reader.readExact(nameBytes, nameLen, 8000L)) break
                            val name = String(nameBytes, Charsets.UTF_8)
                            if (name != "." && name != "..") {
                                val fullPath = if (normalized == "/") "/$name" else "$normalized/$name"
                                entries.add(stub.copy(name = name, fullPath = fullPath))
                            }
                        }
                        AdbSyncConstants.ID_DONE -> {
                            reader.readIntLe() // trailing 4-byte arg
                            return@withContext Pair(true, entries.sortedWith(compareBy<AdbSyncEntry> { !it.isDirectory }.thenBy { it.name.lowercase() }))
                        }
                        AdbSyncConstants.ID_FAIL -> {
                            val len = reader.readIntLe() ?: 0
                            if (len in 1..4096) {
                                reader.readExact(ByteArray(len), len, 4000L)
                            }
                            return@withContext Pair(false, emptyList())
                        }
                        else -> break
                    }
                }
                Pair(false, entries)
            } finally {
                closeSyncStream(localId, remoteId)
            }
        }
    }

    suspend fun syncPush(
        fileName: String,
        remotePath: String,
        totalBytes: Long,
        openInputStream: () -> InputStream?,
        isCancelled: () -> Boolean,
        onProgress: (AdbTransferProgress) -> Unit
    ): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        if (detectedMode == FastbootMode.ADB_SIDELOAD) {
            return@withContext Pair(false, "Device is in ADB Sideload mode — switch to Recovery ADB (or TWRP/OrangeFox) for file transfer")
        }
        if (!isAuthorized) {
            connectHandshake() ?: return@withContext Pair(false, "ADB unauthorized — check target phone prompt")
        }

        ioMutex.withLock {
            if (closed || !isAuthorized) return@withLock Pair(false, "ADB device not connected")
            val rawInput = openInputStream() ?: return@withLock Pair(false, "Cannot open source file: $fileName")
            val input = if (rawInput is java.io.BufferedInputStream) rawInput else java.io.BufferedInputStream(rawInput, 512 * 1024)
            val stream = openSyncStream()
            if (stream == null) {
                runCatching { input.close() }
                return@withLock Pair(false, "Failed to open ADB sync service")
            }
            val (localId, remoteId) = stream
            try {
                onProgress(
                    AdbTransferProgress(
                        direction = AdbTransferDirection.PUSH,
                        state = AdbTransferState.TRANSFERRING,
                        fileName = fileName,
                        remotePath = remotePath,
                        percent = 0,
                        bytesTransferred = 0L,
                        totalBytes = totalBytes,
                        speedMbPerSec = 0.0,
                        statusMessage = "Pushing $fileName..."
                    )
                )

                val sendSpec = AdbSyncCodec.encodeSendSpec(remotePath, AdbSyncConstants.DEFAULT_FILE_MODE)
                if (!writeStreamChunked(localId, remoteId, sendSpec)) {
                    return@withLock Pair(false, "Failed to initiate sync SEND")
                }

                val chunkBuf = ByteArray(AdbSyncConstants.SYNC_DATA_MAX)
                val packetBuf = ByteArray(8 + AdbSyncConstants.SYNC_DATA_MAX)
                var sentBytes = 0L
                val startNs = System.nanoTime()
                var lastUiUpdateMs = 0L

                while (!closed && !isCancelled()) {
                    val n = input.read(chunkBuf)
                    if (n < 0) break
                    if (n == 0) continue

                    val dataHdr = AdbSyncCodec.encodeDataHeader(n)
                    System.arraycopy(dataHdr, 0, packetBuf, 0, 8)
                    System.arraycopy(chunkBuf, 0, packetBuf, 8, n)
                    if (!writeStreamChunked(localId, remoteId, packetBuf, 0, 8 + n)) {
                        return@withLock Pair(false, "USB transfer interrupted while pushing $fileName")
                    }

                    sentBytes += n
                    val nowMs = System.currentTimeMillis()
                    if (nowMs - lastUiUpdateMs >= 120L || (totalBytes > 0L && sentBytes >= totalBytes)) {
                        lastUiUpdateMs = nowMs
                        val elapsedSec = ((System.nanoTime() - startNs) / 1_000_000_000.0).coerceAtLeast(0.05)
                        val speedMb = (sentBytes / (1024.0 * 1024.0)) / elapsedSec
                        val pct = if (totalBytes > 0L) ((sentBytes * 100L) / totalBytes).toInt().coerceIn(0, 99) else 0
                        onProgress(
                            AdbTransferProgress(
                                direction = AdbTransferDirection.PUSH,
                                state = AdbTransferState.TRANSFERRING,
                                fileName = fileName,
                                remotePath = remotePath,
                                percent = pct,
                                bytesTransferred = sentBytes,
                                totalBytes = totalBytes,
                                speedMbPerSec = speedMb,
                                statusMessage = "Pushing $fileName ($pct%)"
                            )
                        )
                    }
                }

                if (isCancelled()) {
                    return@withLock Pair(false, "Transfer cancelled")
                }

                val mtimeSec = (System.currentTimeMillis() / 1000L).toInt()
                if (!writeStreamChunked(localId, remoteId, AdbSyncCodec.encodeDone(mtimeSec))) {
                    return@withLock Pair(false, "Failed to finalize push")
                }

                val reader = SyncStreamReader(
                    localId = localId,
                    remoteId = remoteId,
                    readNextPacket = { t -> readPacketOutcome(t) },
                    ack = { l, r -> sendOkay(l, r) },
                    isClosed = { closed }
                )
                val statusId = reader.readIntLe() ?: return@withLock Pair(false, "No confirmation from device")
                val statusArg = reader.readIntLe() ?: 0
                if (statusId == AdbSyncConstants.ID_OKAY) {
                    val elapsedSec = ((System.nanoTime() - startNs) / 1_000_000_000.0).coerceAtLeast(0.05)
                    val speedMb = (sentBytes / (1024.0 * 1024.0)) / elapsedSec
                    onProgress(
                        AdbTransferProgress(
                            direction = AdbTransferDirection.PUSH,
                            state = AdbTransferState.COMPLETED,
                            fileName = fileName,
                            remotePath = remotePath,
                            percent = 100,
                            bytesTransferred = sentBytes,
                            totalBytes = if (totalBytes > 0L) totalBytes else sentBytes,
                            speedMbPerSec = speedMb,
                            statusMessage = "Pushed to $remotePath"
                        )
                    )
                    Pair(true, "Pushed $fileName to $remotePath")
                } else if (statusId == AdbSyncConstants.ID_FAIL) {
                    val msgLen = statusArg.coerceIn(0, 4096)
                    val msgBytes = ByteArray(msgLen)
                    val reason = if (msgLen > 0 && reader.readExact(msgBytes, msgLen, 4000L)) {
                        String(msgBytes, Charsets.UTF_8)
                    } else {
                        "Device rejected write to $remotePath"
                    }
                    Pair(false, "Push failed: $reason")
                } else {
                    Pair(false, "Unexpected sync response from device")
                }
            } finally {
                runCatching { input.close() }
                closeSyncStream(localId, remoteId)
            }
        }
    }

    suspend fun syncPull(
        remotePath: String,
        localFileName: String,
        expectedBytes: Long,
        openOutputStream: () -> OutputStream?,
        isCancelled: () -> Boolean,
        onProgress: (AdbTransferProgress) -> Unit
    ): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        if (detectedMode == FastbootMode.ADB_SIDELOAD) {
            return@withContext Pair(false, "Device is in ADB Sideload mode — switch to Recovery ADB (or TWRP/OrangeFox) for file transfer")
        }
        if (!isAuthorized) {
            connectHandshake() ?: return@withContext Pair(false, "ADB unauthorized — check target phone prompt")
        }

        ioMutex.withLock {
            if (closed || !isAuthorized) return@withLock Pair(false, "ADB device not connected")
            val rawOutput = openOutputStream() ?: return@withLock Pair(false, "Cannot open destination file: $localFileName")
            val output = if (rawOutput is java.io.BufferedOutputStream) rawOutput else java.io.BufferedOutputStream(rawOutput, 512 * 1024)
            val stream = openSyncStream()
            if (stream == null) {
                runCatching { output.close() }
                return@withLock Pair(false, "Failed to open ADB sync service")
            }
            val (localId, remoteId) = stream
            try {
                onProgress(
                    AdbTransferProgress(
                        direction = AdbTransferDirection.PULL,
                        state = AdbTransferState.TRANSFERRING,
                        fileName = localFileName,
                        remotePath = remotePath,
                        percent = 0,
                        bytesTransferred = 0L,
                        totalBytes = expectedBytes,
                        speedMbPerSec = 0.0,
                        statusMessage = "Pulling $remotePath..."
                    )
                )

                val req = AdbSyncCodec.encodePathRequest(AdbSyncConstants.ID_RECV, remotePath)
                if (!writeStreamChunked(localId, remoteId, req)) {
                    return@withLock Pair(false, "Failed to send sync RECV")
                }

                val reader = SyncStreamReader(
                    localId = localId,
                    remoteId = remoteId,
                    readNextPacket = { t -> readPacketOutcome(t) },
                    ack = { l, r -> sendOkay(l, r) },
                    isClosed = { closed }
                )

                var received = 0L
                val startNs = System.nanoTime()
                var lastUiUpdateMs = 0L
                var chunkBuf = ByteArray(AdbSyncConstants.SYNC_DATA_MAX)

                while (!closed && !isCancelled()) {
                    val id = reader.readIntLe() ?: return@withLock Pair(false, "USB connection lost while pulling $remotePath")
                    val arg = reader.readIntLe() ?: return@withLock Pair(false, "USB connection lost while pulling $remotePath")
                    when (id) {
                        AdbSyncConstants.ID_DATA -> {
                            if (arg < 0 || arg > 4 * 1024 * 1024) {
                                return@withLock Pair(false, "Invalid sync DATA chunk size: $arg")
                            }
                            if (arg > chunkBuf.size) {
                                chunkBuf = ByteArray(arg)
                            }
                            if (arg > 0 && !reader.readExact(chunkBuf, arg, 15000L)) {
                                return@withLock Pair(false, "Timed out reading data from device")
                            }
                            if (arg > 0) {
                                output.write(chunkBuf, 0, arg)
                                received += arg
                            }
                            val nowMs = System.currentTimeMillis()
                            if (nowMs - lastUiUpdateMs >= 120L) {
                                lastUiUpdateMs = nowMs
                                val elapsedSec = ((System.nanoTime() - startNs) / 1_000_000_000.0).coerceAtLeast(0.05)
                                val speedMb = (received / (1024.0 * 1024.0)) / elapsedSec
                                val pct = if (expectedBytes > 0L) ((received * 100L) / expectedBytes).toInt().coerceIn(0, 99) else 0
                                onProgress(
                                    AdbTransferProgress(
                                        direction = AdbTransferDirection.PULL,
                                        state = AdbTransferState.TRANSFERRING,
                                        fileName = localFileName,
                                        remotePath = remotePath,
                                        percent = pct,
                                        bytesTransferred = received,
                                        totalBytes = expectedBytes,
                                        speedMbPerSec = speedMb,
                                        statusMessage = "Pulling $localFileName ($pct%)"
                                    )
                                )
                            }
                        }
                        AdbSyncConstants.ID_DONE -> {
                            output.flush()
                            val elapsedSec = ((System.nanoTime() - startNs) / 1_000_000_000.0).coerceAtLeast(0.05)
                            val speedMb = (received / (1024.0 * 1024.0)) / elapsedSec
                            onProgress(
                                AdbTransferProgress(
                                    direction = AdbTransferDirection.PULL,
                                    state = AdbTransferState.COMPLETED,
                                    fileName = localFileName,
                                    remotePath = remotePath,
                                    percent = 100,
                                    bytesTransferred = received,
                                    totalBytes = if (expectedBytes > 0L) expectedBytes else received,
                                    speedMbPerSec = speedMb,
                                    statusMessage = "Saved $localFileName"
                                )
                            )
                            return@withContext Pair(true, "Pulled $remotePath ($received bytes)")
                        }
                        AdbSyncConstants.ID_FAIL -> {
                            val msgLen = arg.coerceIn(0, 4096)
                            val msgBytes = ByteArray(msgLen)
                            val reason = if (msgLen > 0 && reader.readExact(msgBytes, msgLen, 4000L)) {
                                String(msgBytes, Charsets.UTF_8)
                            } else {
                                "Cannot read $remotePath"
                            }
                            return@withContext Pair(false, "Pull failed: $reason")
                        }
                        else -> return@withContext Pair(false, "Unexpected sync packet from device")
                    }
                }

                if (isCancelled()) {
                    Pair(false, "Transfer cancelled")
                } else {
                    Pair(false, "Pull interrupted")
                }
            } finally {
                runCatching { output.close() }
                closeSyncStream(localId, remoteId)
            }
        }
    }

    /**
     * Runs a persistent bidirectional interactive shell session on the connected ADB device.
     * Prefers `shell,v2,TERM=xterm-256color,pty:` (Android 7+) with automatic fallback to legacy `shell:`.
     */
    suspend fun runInteractiveShell(
        initialCols: Int = 80,
        initialRows: Int = 24,
        onSessionReady: (AdbShellSession) -> Unit,
        onOutput: (ByteArray) -> Unit,
        onExit: (exitCode: Int?, message: String?) -> Unit
    ) = withContext(Dispatchers.IO) {
        if (detectedMode == FastbootMode.ADB_SIDELOAD) {
            onExit(null, "Device is in ADB Sideload mode")
            return@withContext
        }
        if (!isAuthorized) {
            connectHandshake() ?: run {
                onExit(null, "ADB unauthorized — check target phone prompt")
                return@withContext
            }
        }

        val tryServices = listOf(
            "shell,v2,TERM=xterm-256color,pty:" to true,
            "shell:" to false
        )

        ioMutex.withLock {
            if (closed || !isAuthorized) {
                onExit(null, "ADB device not connected")
                return@withLock
            }

            var openedLocalId = 0
            var openedRemoteId = 0
            var useV2 = false
            val earlyOutput = ArrayList<ByteArray>()

            for ((service, isV2Candidate) in tryServices) {
                val localId = nextLocalStreamId.getAndIncrement()
                val openMsg = AdbMessage.create(
                    AdbConstants.A_OPEN,
                    localId,
                    0,
                    "$service\u0000".toByteArray(Charsets.UTF_8)
                )
                if (!sendPacket(openMsg, 3000)) {
                    close()
                    onExit(null, "Failed to open ADB shell stream")
                    return@withLock
                }

                var remoteId = 0
                var failed = false
                earlyOutput.clear()
                val openDeadline = System.currentTimeMillis() + 3000L
                while (System.currentTimeMillis() < openDeadline && !closed) {
                    when (val outcome = readPacketOutcome(400)) {
                        is ReadOutcome.Packet -> {
                            val pkt = outcome.message
                            when (pkt.command) {
                                AdbConstants.A_OKAY -> {
                                    if (pkt.arg1 == localId) {
                                        remoteId = pkt.arg0
                                        break
                                    }
                                }
                                AdbConstants.A_WRTE -> {
                                    if (pkt.arg1 == localId) {
                                        if (remoteId == 0) remoteId = pkt.arg0
                                        if (pkt.payload.isNotEmpty()) earlyOutput.add(pkt.payload)
                                        if (remoteId != 0) sendOkay(localId, remoteId)
                                        break
                                    }
                                }
                                AdbConstants.A_CLSE -> {
                                    if (pkt.arg1 == localId || pkt.arg0 == 0) {
                                        failed = true
                                        break
                                    }
                                }
                            }
                        }
                        is ReadOutcome.Timeout -> continue
                        is ReadOutcome.IoError -> {
                            close()
                            onExit(null, "USB I/O error opening shell")
                            return@withLock
                        }
                    }
                }
                if (!failed && remoteId != 0) {
                    openedLocalId = localId
                    openedRemoteId = remoteId
                    useV2 = isV2Candidate
                    break
                }
            }

            if (openedRemoteId == 0) {
                onExit(null, "Device rejected interactive shell")
                return@withLock
            }

            val outbound = Channel<ByteArray>(capacity = Channel.UNLIMITED)
            val session = AdbShellSession(isV2 = useV2, outbound = outbound)
            var exitCode: Int? = null
            var exitReason: String? = null
            var waitingForOkay = false
            val v2Buf = ByteArrayOutputStream()

            fun handleInboundBytes(chunk: ByteArray) {
                if (!useV2) {
                    if (chunk.isNotEmpty()) onOutput(chunk)
                    return
                }
                v2Buf.write(chunk)
                val raw = v2Buf.toByteArray()
                var offset = 0
                while (raw.size - offset >= 5) {
                    val id = raw[offset]
                    val len = ByteBuffer.wrap(raw, offset + 1, 4).order(ByteOrder.LITTLE_ENDIAN).int
                    if (len < 0 || len > 16 * 1024 * 1024) {
                        // Desynced; flush raw bytes as fallback
                        onOutput(raw.copyOfRange(offset, raw.size))
                        offset = raw.size
                        break
                    }
                    if (raw.size - offset - 5 < len) break
                    val payload = if (len > 0) raw.copyOfRange(offset + 5, offset + 5 + len) else ByteArray(0)
                    offset += 5 + len
                    when (id) {
                        AdbShellV2.ID_STDOUT, AdbShellV2.ID_STDERR -> {
                            if (payload.isNotEmpty()) onOutput(payload)
                        }
                        AdbShellV2.ID_EXIT -> {
                            exitCode = if (payload.isNotEmpty()) payload[0].toInt() and 0xFF else 0
                        }
                    }
                }
                v2Buf.reset()
                if (offset < raw.size) {
                    v2Buf.write(raw, offset, raw.size - offset)
                }
            }

            onSessionReady(session)
            if (useV2) {
                session.resize(initialCols, initialRows)
            }
            for (chunk in earlyOutput) {
                handleInboundBytes(chunk)
            }

            val pendingOut = ArrayDeque<ByteArray>()
            try {
                while (!closed && session.isActive) {
                    currentCoroutineContext().ensureActive()

                    while (true) {
                        val next = outbound.tryReceive().getOrNull() ?: break
                        pendingOut.addLast(next)
                    }

                    if (!waitingForOkay && pendingOut.isNotEmpty()) {
                        val chunk = pendingOut.removeFirst()
                        val maxChunk = negotiatedMaxPayload.coerceAtLeast(1024)
                        if (chunk.size <= maxChunk) {
                            val wrte = AdbMessage.create(AdbConstants.A_WRTE, openedLocalId, openedRemoteId, chunk)
                            if (!sendPacket(wrte, 1500)) {
                                exitReason = "USB write failed"
                                break
                            }
                            waitingForOkay = true
                        } else {
                            pendingOut.addFirst(chunk.copyOfRange(maxChunk, chunk.size))
                            val wrte = AdbMessage.create(
                                AdbConstants.A_WRTE,
                                openedLocalId,
                                openedRemoteId,
                                chunk.copyOfRange(0, maxChunk)
                            )
                            if (!sendPacket(wrte, 1500)) {
                                exitReason = "USB write failed"
                                break
                            }
                            waitingForOkay = true
                        }
                    }

                    val timeout = if (waitingForOkay || pendingOut.isNotEmpty()) 25 else 50
                    when (val outcome = readPacketOutcome(timeout)) {
                        is ReadOutcome.Packet -> {
                            val pkt = outcome.message
                            if (pkt.arg1 != openedLocalId && pkt.command != AdbConstants.A_CLSE) continue
                            when (pkt.command) {
                                AdbConstants.A_OKAY -> {
                                    waitingForOkay = false
                                }
                                AdbConstants.A_WRTE -> {
                                    if (pkt.payload.isNotEmpty()) {
                                        handleInboundBytes(pkt.payload)
                                    }
                                    sendOkay(openedLocalId, openedRemoteId)
                                }
                                AdbConstants.A_CLSE -> {
                                    sendClose(openedLocalId, openedRemoteId)
                                    exitReason = "Session closed"
                                    break
                                }
                            }
                        }
                        is ReadOutcome.Timeout -> continue
                        is ReadOutcome.IoError -> {
                            exitReason = "USB disconnected"
                            close()
                            break
                        }
                    }
                }
            } finally {
                session.markClosed()
                if (!closed && openedRemoteId != 0) {
                    runCatching { sendClose(openedLocalId, openedRemoteId) }
                }
                onExit(exitCode, exitReason)
            }
        }
    }

    fun close() {
        if (!closed) {
            closed = true
            isAuthorized = false
            try {
                connection.releaseInterface(usbInterface)
                connection.close()
            } catch (_: Exception) {}
        }
    }
}
