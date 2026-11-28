package lol.fucking.phone.shell

import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import java.io.BufferedInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.TimeUnit
import android.os.Process as OsProcess

/** One `HotwordDetectorKeyphraseTriggered` (atom 433) report from statsd. */
data class HotwordEvent(
    /** 1 = TRUSTED_DETECTOR_DSP, 2 = TRUSTED_DETECTOR_SOFTWARE, 0 = normal. */
    val detectorType: Int,
    /** See the RESULT_ constants. */
    val result: Int,
    /** Uid of the hotword detection service that reported it (Google's). */
    val uid: Int,
    /** statsd elapsed-realtime timestamp of the event, or -1 if the frame had none. */
    val elapsedNanos: Long,
) {
    companion object {
        const val RESULT_KEYPHRASE_TRIGGER = 0
        const val RESULT_DETECT_TIMEOUT = 2
        const val RESULT_DETECT_EXCEPTION = 3
        const val RESULT_SERVICE_CRASH = 4
        const val RESULT_DETECTED = 5
        const val RESULT_REJECTED = 6
    }
}

/**
 * Subscribes to statsd for pushed atom 433 and reports every event to [listener]. Runs entirely in
 * the shell-user process. Zero polling: one thread sleeps in read() until statsd writes a frame (a
 * heartbeat roughly once a second, nothing while the device is in deep sleep).
 *
 * Pipe ownership: on Android 14+ statsd's multi-client ShellSubscriber dups the command's stdout and
 * `cmd stats data-subscribe` exits within half a second (measured on the Pixel 10), while statsd keeps
 * writing into the dup. A plain ProcessBuilder pipe would then be closed by Java's process reaper
 * when `cmd` exits. So this class creates its own pipe, hands the write end to the subprocess as its
 * stdout (via `/proc/self/fd/N`, opened by ProcessBuilder in this process), closes its own copy of
 * the write end, and reads the read end. `cmd` exiting is expected and is NOT end of stream; real
 * end of stream on the pipe means statsd dropped the subscription (statsd restart, error), and the
 * subscription is then restarted with exponential backoff.
 *
 * Wire format, from packages/modules/StatsD/statsd/src/shell/ShellSubscriberClient.cpp:
 *  - stdin: `size_t` byte count (little-endian, 8 bytes on 64-bit), then a ShellSubscription proto.
 *  - stdout: repeated `size_t` byte count + ShellData proto; a count of 0 is a heartbeat.
 */
class StatsdHotwordWatcher(private val listener: Listener) {

    fun interface Listener {
        /** Called on the watcher thread, in order. Keep it quick; hand slow work to an executor. */
        fun onHotwordEvent(source: StatsdHotwordWatcher, event: HotwordEvent)
    }

    private val lock = Any()
    private var worker: Worker? = null

    @Volatile var restarts: Int = 0
        private set
    @Volatile var lastFrameUptime: Long = -1
        private set
    @Volatile var lastError: String? = null
        private set
    @Volatile var subscribed: Boolean = false
        private set
    /** How the subscriber's stdout is wired: "pipe" (our own pipe) or "sh" (fallback), or null. */
    @Volatile var mode: String? = null
        private set
    /** Exit code of the last `cmd stats data-subscribe`, or null while it runs / before the first. */
    @Volatile var lastCmdExit: Int? = null
        private set

    val isRunning: Boolean get() = synchronized(lock) { worker != null }

    fun start() {
        synchronized(lock) {
            if (worker != null) return
            worker = Worker().also { it.start() }
        }
    }

    fun stop() {
        val w = synchronized(lock) { worker.also { worker = null } } ?: return
        w.shutdown()
    }

    private inner class Worker : Thread("statsd-atom433") {
        @Volatile private var active = true
        @Volatile private var process: Process? = null
        @Volatile private var readEnd: ParcelFileDescriptor? = null
        private var directFailed = false
        private var exitDetail: String? = null

        init {
            isDaemon = true
        }

        fun shutdown() {
            active = false
            // Closing our read end unblocks read() (libcore signals threads blocked on the fd) and
            // makes statsd's next write fail, so it drops this client.
            readEnd?.let { runCatching { it.close() } }
            process?.destroy()
            interrupt()
        }

        override fun run() {
            var backoff = MIN_BACKOFF_MS
            while (active) {
                val started = SystemClock.uptimeMillis()
                val reason = try {
                    subscribeOnce()
                } catch (e: IOException) {
                    "io: ${e.message}"
                } catch (e: SecurityException) {
                    "denied: ${e.message}"
                } catch (t: Throwable) {
                    Log.e(TAG, "watcher crashed", t)
                    "crash: ${t.javaClass.simpleName}"
                }
                if (!active) break
                lastError = listOfNotNull(reason, exitDetail).joinToString("; ")
                exitDetail = null
                restarts++
                if (SystemClock.uptimeMillis() - started > HEALTHY_RUN_MS) backoff = MIN_BACKOFF_MS
                Log.w(TAG, "statsd subscription ended ($lastError); restarting in ${backoff}ms")
                try {
                    Thread.sleep(backoff)
                } catch (ignored: InterruptedException) {
                    if (!active) break
                }
                backoff = (backoff * 2).coerceAtMost(MAX_BACKOFF_MS)
            }
            subscribed = false
        }

        /**
         * Starts the subscriber with its stdout on a pipe we own. Returns the process and the stream
         * to read frames from.
         */
        private fun startSubscriber(): Pair<Process, InputStream> {
            if (!directFailed) {
                val pipe = ParcelFileDescriptor.createPipe()
                val r = pipe[0]
                val w = pipe[1]
                try {
                    val p = ProcessBuilder(CMD, "stats", "data-subscribe")
                        .redirectOutput(File("/proc/self/fd/${w.fd}"))
                        .start()
                    // Only the child (and then statsd's dup) may hold the write end, so EOF is real.
                    w.close()
                    mode = "pipe"
                    readEnd = r
                    return p to ParcelFileDescriptor.AutoCloseInputStream(r)
                } catch (e: IOException) {
                    runCatching { w.close() }
                    runCatching { r.close() }
                    Log.w(TAG, "direct pipe redirect failed (${e.message}); using the sh fallback")
                    directFailed = true
                }
            }
            // Fallback: a fixed argv with no variable input. `cmd` gets the ProcessBuilder pipes; once
            // it returns, sh execs a long sleep with all three std fds moved off the pipes, so the
            // process stays alive (the reaper never closes our stream) and only statsd's dup holds
            // the write end (end of stream is still real).
            val p = ProcessBuilder(SH, "-c", SH_FALLBACK).start()
            mode = "sh"
            return p to p.inputStream
        }

        /** Runs one subscription until statsd drops it or we stop. Returns why it ended. */
        private fun subscribeOnce(): String {
            lastCmdExit = null
            val (p, raw) = startSubscriber()
            process = p
            if (!active) {
                p.destroy()
                runCatching { raw.close() }
                return "stopped"
            }
            val stderr = StreamTail(p.errorStream).apply { start() }
            try {
                // The whole config frame, then end of stdin: ShellSubscriberClient reads exactly
                // the size prefix and that many proto bytes.
                p.outputStream.use {
                    it.write(SUBSCRIPTION_FRAME)
                    it.flush()
                }
                // With the multi-client subscriber `cmd` returns right away; a non-zero exit means
                // statsd refused the subscription (and our pipe will hit end of stream shortly).
                if (mode == "pipe" && p.waitFor(CMD_EXIT_WAIT_MS, TimeUnit.MILLISECONDS)) {
                    val code = p.exitValue()
                    lastCmdExit = code
                    if (code != 0) {
                        stderr.join(200)
                        return "cmd exit $code ${stderr.text().take(120)}".trim()
                    }
                }
                subscribed = true
                Log.i(TAG, "subscribed to atom $ATOM_ID ($mode)")
                val input = BufferedInputStream(raw, 16 * 1024)
                val sizeBuf = ByteArray(SIZE_BYTES)
                var payload = ByteArray(512)
                while (active) {
                    if (!readFully(input, sizeBuf, SIZE_BYTES)) return if (active) "eof (statsd dropped us)" else "stopped"
                    lastFrameUptime = SystemClock.uptimeMillis()
                    val size = littleEndian(sizeBuf, SIZE_BYTES)
                    if (size == 0L) continue // heartbeat
                    if (size < 0 || size > MAX_FRAME_BYTES) return "desync (frame size $size)"
                    val n = size.toInt()
                    if (payload.size < n) payload = ByteArray(n)
                    if (!readFully(input, payload, n)) return if (active) "eof mid-frame" else "stopped"
                    val events = try {
                        ShellDataParser.parse(payload, n)
                    } catch (e: ProtoException) {
                        Log.w(TAG, "skipping malformed ShellData: ${e.message}")
                        continue
                    }
                    for (ev in events) {
                        // A worker that was stopped while blocked in read() must not act any more.
                        if (!active) return "stopped"
                        try {
                            listener.onHotwordEvent(this@StatsdHotwordWatcher, ev)
                        } catch (t: Throwable) {
                            Log.e(TAG, "hotword listener failed", t)
                        }
                    }
                }
                return "stopped"
            } catch (e: IOException) {
                // Closing our read end in shutdown() surfaces here as an IOException.
                if (!active) return "stopped"
                throw e
            } finally {
                subscribed = false
                readEnd = null
                runCatching { raw.close() }
                if (p.isAlive) {
                    p.destroy()
                    val gone = runCatching { p.waitFor(500, TimeUnit.MILLISECONDS) }.getOrDefault(false)
                    if (!gone) p.destroyForcibly()
                } else if (lastCmdExit == null) {
                    lastCmdExit = runCatching { p.exitValue() }.getOrNull()
                }
                process = null
                val err = stderr.text()
                if (active && err.isNotBlank()) Log.w(TAG, "cmd stats stderr: $err")
                val code = lastCmdExit
                exitDetail = if (active && code != null && code != 0) "exit $code ${err.take(120)}".trim() else null
            }
        }
    }

    /** Keeps the last few hundred bytes of a stream (stderr) for diagnostics. */
    private class StreamTail(private val stream: InputStream) : Thread("statsd-stderr") {
        private val buf = StringBuilder()

        init {
            isDaemon = true
        }

        override fun run() {
            try {
                val chunk = ByteArray(256)
                while (true) {
                    val n = stream.read(chunk)
                    if (n < 0) break
                    synchronized(buf) {
                        buf.append(String(chunk, 0, n, Charsets.UTF_8))
                        if (buf.length > 512) buf.delete(0, buf.length - 512)
                    }
                }
            } catch (ignored: IOException) {
                // Stream closed with the process.
            }
        }

        fun text(): String = synchronized(buf) { buf.toString().trim() }
    }

    companion object {
        private const val TAG = "StatsdHotword"
        private const val CMD = "/system/bin/cmd"
        private const val SH = "/system/bin/sh"
        /** Constant script, no variable input (see Worker.startSubscriber). */
        private const val SH_FALLBACK =
            "/system/bin/cmd stats data-subscribe; exec /system/bin/sleep 2147483647 </dev/null >/dev/null 2>&1"
        const val ATOM_ID = 433

        private const val CMD_EXIT_WAIT_MS = 2_000L

        private const val MIN_BACKOFF_MS = 500L
        private const val MAX_BACKOFF_MS = 30_000L
        private const val HEALTHY_RUN_MS = 30_000L
        private const val MAX_FRAME_BYTES = 1L shl 20

        /** sizeof(size_t) in statsd, which matches the platform's primary ABI. */
        private val SIZE_BYTES = if (OsProcess.is64Bit()) 8 else 4

        /** ShellSubscription { pushed: SimpleAtomMatcher { atom_id: 433 } } */
        private val SUBSCRIPTION_PROTO = byteArrayOf(0x0a, 0x03, 0x08, 0xb1.toByte(), 0x03)

        /** size_t little-endian length prefix + proto, exactly what ShellSubscriberClient::create reads. */
        private val SUBSCRIPTION_FRAME: ByteArray = ByteArray(SIZE_BYTES + SUBSCRIPTION_PROTO.size).also {
            var len = SUBSCRIPTION_PROTO.size.toLong()
            for (i in 0 until SIZE_BYTES) {
                it[i] = (len and 0xff).toByte()
                len = len ushr 8
            }
            SUBSCRIPTION_PROTO.copyInto(it, SIZE_BYTES)
        }

        /** Reads exactly [n] bytes; false on end of stream. */
        private fun readFully(input: InputStream, buf: ByteArray, n: Int): Boolean {
            var off = 0
            while (off < n) {
                val r = input.read(buf, off, n - off)
                if (r < 0) return false
                off += r
            }
            return true
        }

        private fun littleEndian(b: ByteArray, n: Int): Long {
            var v = 0L
            for (i in n - 1 downTo 0) v = (v shl 8) or (b[i].toLong() and 0xff)
            return v
        }
    }
}

internal class ProtoException(message: String) : IOException(message)

/** Minimal bounds-checked protobuf reader over a slice of a byte array. */
internal class ProtoReader(private val buf: ByteArray, start: Int, private val end: Int) {
    private var pos = start

    val hasMore: Boolean get() = pos < end

    fun readVarint(): Long {
        var result = 0L
        var shift = 0
        while (shift < 64) {
            if (pos >= end) throw ProtoException("truncated varint")
            val b = buf[pos++].toInt()
            result = result or ((b and 0x7f).toLong() shl shift)
            if (b and 0x80 == 0) return result
            shift += 7
        }
        throw ProtoException("varint too long")
    }

    fun readTag(): Int {
        val t = readVarint()
        if (t <= 0 || t > Int.MAX_VALUE) throw ProtoException("bad tag $t")
        return t.toInt()
    }

    fun readMessage(): ProtoReader {
        val len = readLength()
        val sub = ProtoReader(buf, pos, pos + len)
        pos += len
        return sub
    }

    fun skip(wireType: Int) {
        when (wireType) {
            WIRE_VARINT -> readVarint()
            WIRE_FIXED64 -> advance(8)
            WIRE_LEN -> advance(readLength())
            WIRE_FIXED32 -> advance(4)
            else -> throw ProtoException("unsupported wire type $wireType")
        }
    }

    private fun readLength(): Int {
        val len = readVarint()
        if (len < 0 || len > end - pos) throw ProtoException("bad length $len")
        return len.toInt()
    }

    private fun advance(n: Int) {
        if (n > end - pos) throw ProtoException("truncated field")
        pos += n
    }

    companion object {
        const val WIRE_VARINT = 0
        const val WIRE_FIXED64 = 1
        const val WIRE_LEN = 2
        const val WIRE_FIXED32 = 5
    }
}

/**
 * ShellData { repeated Atom atom = 1; repeated int64 elapsed_timestamp_nanos = 2; repeated int32 logging_uid = 3; }
 * Atom field 433 = HotwordDetectorKeyphraseTriggered { detector_type = 1; result = 2; uid = 3; }
 */
internal object ShellDataParser {
    private const val FIELD_ATOM = 1
    private const val FIELD_TIMESTAMP = 2
    private const val ATOM_HOTWORD = 433

    private class Hit(val atomIndex: Int, val detectorType: Int, val result: Int, val uid: Int)

    fun parse(buf: ByteArray, len: Int): List<HotwordEvent> {
        val r = ProtoReader(buf, 0, len)
        val hits = ArrayList<Hit>(1)
        val stamps = ArrayList<Long>(4)
        var atomIndex = 0
        while (r.hasMore) {
            val tag = r.readTag()
            val field = tag ushr 3
            val wire = tag and 7
            when {
                field == FIELD_ATOM && wire == ProtoReader.WIRE_LEN -> {
                    parseAtom(r.readMessage(), atomIndex)?.let { hits.add(it) }
                    atomIndex++
                }
                field == FIELD_TIMESTAMP && wire == ProtoReader.WIRE_VARINT -> stamps.add(r.readVarint())
                field == FIELD_TIMESTAMP && wire == ProtoReader.WIRE_LEN -> {
                    val packed = r.readMessage()
                    while (packed.hasMore) stamps.add(packed.readVarint())
                }
                else -> r.skip(wire)
            }
        }
        if (hits.isEmpty()) return emptyList()
        return hits.map {
            HotwordEvent(it.detectorType, it.result, it.uid, stamps.getOrElse(it.atomIndex) { -1L })
        }
    }

    private fun parseAtom(atom: ProtoReader, index: Int): Hit? {
        var hit: Hit? = null
        while (atom.hasMore) {
            val tag = atom.readTag()
            val wire = tag and 7
            if (tag ushr 3 == ATOM_HOTWORD && wire == ProtoReader.WIRE_LEN) {
                val m = atom.readMessage()
                var detector = 0
                var result = 0
                var uid = -1
                while (m.hasMore) {
                    val t = m.readTag()
                    val w = t and 7
                    when {
                        w != ProtoReader.WIRE_VARINT -> m.skip(w)
                        t ushr 3 == 1 -> detector = m.readVarint().toInt()
                        t ushr 3 == 2 -> result = m.readVarint().toInt()
                        t ushr 3 == 3 -> uid = m.readVarint().toInt()
                        else -> m.readVarint()
                    }
                }
                hit = Hit(index, detector, result, uid)
            } else {
                atom.skip(wire)
            }
        }
        return hit
    }
}
