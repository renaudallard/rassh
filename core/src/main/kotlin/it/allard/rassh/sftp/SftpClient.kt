package it.allard.rassh.sftp

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/**
 * Attributes of a remote file, null for those the server left out. Owner,
 * group and access time are not kept: a large listing holds many.
 */
class SftpAttrs(
    val size: Long? = null,
    val permissions: Int? = null,
    val mtime: Long? = null,
) {
    val isDirectory: Boolean
        get() = permissions != null && permissions and S_IFMT == S_IFDIR

    val isLink: Boolean
        get() = permissions != null && permissions and S_IFMT == S_IFLNK

    /** A regular file, not a FIFO, socket or device, whose reading could wait forever. */
    val isFile: Boolean
        get() = permissions != null && permissions and S_IFMT == S_IFREG

    companion object {
        const val S_IFMT = 0xf000
        const val S_IFDIR = 0x4000
        const val S_IFLNK = 0xa000
        const val S_IFREG = 0x8000
        const val S_IFIFO = 0x1000
        const val S_IFCHR = 0x2000
        const val S_IFBLK = 0x6000
        const val S_IFSOCK = 0xc000
    }
}

class SftpEntry(val name: String, val attrs: SftpAttrs)

/** A request the server refused, status is one of the SSH_FX codes. */
class SftpException(val status: Int, message: String) : IOException(message) {
    companion object {
        const val EOF = 1
        const val NO_SUCH_FILE = 2
        const val PERMISSION_DENIED = 3
        const val FAILURE = 4
    }
}

/** A transfer stopped by its progress callback. */
class SftpCancelledException : IOException("cancelled")

/**
 * A client of SFTP version 3 (draft-ietf-secsh-filexfer-02), the version
 * OpenSSH's sftp-server speaks, over the standard input and output of
 * "ssh -s host sftp". The constructor does the version exchange. Calls
 * block and are serialized, transfers keep several requests in flight.
 */
class SftpClient(input: InputStream, output: OutputStream) : Closeable {
    private val input = DataInputStream(BufferedInputStream(input, BUFFER_SIZE))
    private val output = BufferedOutputStream(output, BUFFER_SIZE)
    private var nextId = 0

    /* Requests sent whose reply was not read yet, a reply to any other is out of step. */
    private val waiting = HashSet<Int>()

    /* Replies read while waiting for another one, by request id. */
    private val early = HashMap<Int, Reply>()

    /* Requests whose reply nobody waits for, dropped when it comes, see closeHandle(). */
    private val dropped = HashSet<Int>()

    /* Whether the server says failure of a missing file, as wolfSSH and OpenList do, see existing(). */
    private var failsForMissing = false

    /* What broke the connection, given again to whatever tries it after. */
    @Volatile
    private var broken: IOException? = null

    /**
     * The connection failed, or went out of step: nothing more goes
     * through it, unlike after an error the server reported. A transfer
     * cut short so may be resumed over a new one.
     */
    val isBroken: Boolean
        get() = broken != null

    private class Reply(val type: Int, val body: Reader)

    init {
        Writer(FXP_INIT).u32(VERSION).writeTo(output)
        output.flush()
        val r = readPacket()
        if (r.type != FXP_VERSION) throw IOException("not an SFTP server")
        val version = r.body.u32()
        if (version < VERSION) throw IOException("SFTP version $version is not supported")
    }

    /** The absolute, canonical form of path. */
    @Synchronized
    @Throws(IOException::class)
    fun realpath(path: String): String = nameOf(request(Writer(FXP_REALPATH).string(path)))

    private fun nameOf(r: Reply): String {
        expect(r, FXP_NAME)
        if (r.body.u32() < 1) throw IOException("empty reply")
        return r.body.name()
    }

    @Synchronized
    @Throws(IOException::class)
    fun stat(path: String): SftpAttrs = attrsOf(request(Writer(FXP_STAT).string(path)))

    @Synchronized
    @Throws(IOException::class)
    fun lstat(path: String): SftpAttrs = attrsOf(request(Writer(FXP_LSTAT).string(path)))

    private fun isMissing(e: SftpException) =
        e.status == SftpException.NO_SUCH_FILE || failsForMissing && e.status == SftpException.FAILURE

    /** The size of the file path leads to, null when there is none or the server tells none. */
    @Synchronized
    @Throws(IOException::class)
    fun sizeOf(path: String): Long? =
        try {
            stat(path).size
        } catch (e: SftpException) {
            if (!isMissing(e)) throw e
            null
        }

    /**
     * Those of names the directory dir holds, links not followed, asked
     * about all at once. A failure may stand for a missing one or for
     * anything else, a disk error for one: dir is listed then to tell.
     */
    @Synchronized
    @Throws(IOException::class)
    fun existing(dir: String, names: List<String>): List<String> {
        /* Null for a failure. */
        val found = ArrayList<Boolean?>(names.size)
        val pending = ArrayDeque<Int>()
        try {
            while (found.size < names.size) {
                while (found.size + pending.size < names.size && pending.size < MAX_REQUESTS)
                    pending.addLast(send(Writer(FXP_LSTAT).string(path(dir, names[found.size + pending.size]))))
                val r = reply(pending.removeFirst())
                if (r.type == FXP_STATUS) {
                    val e = statusOf(r)
                    if (e.status != SftpException.NO_SUCH_FILE && e.status != SftpException.FAILURE) throw e
                    found.add(if (e.status == SftpException.FAILURE) null else false)
                } else {
                    attrsOf(r)
                    found.add(true)
                }
            }
        } finally {
            if (!isBroken) drain(pending)
        }
        if (null in found) {
            val listed = list(dir).mapTo(HashSet()) { it.name }
            for (i in found.indices) {
                if (found[i] != null) continue
                found[i] = names[i] in listed
                if (names[i] !in listed) failsForMissing = true
            }
        }
        return names.filterIndexed { i, _ -> found[i] == true }
    }

    /** The entries of the directory path, without "." and "..", nor a name no file has. */
    @Synchronized
    @Throws(IOException::class)
    fun list(path: String): List<SftpEntry> = entries(handleOf(request(Writer(FXP_OPENDIR).string(path))))

    /** Whether the directory path holds nothing, no more asked for once it has an entry. */
    @Synchronized
    @Throws(IOException::class)
    fun isEmpty(path: String): Boolean = entries(handleOf(request(Writer(FXP_OPENDIR).string(path))), 1).isEmpty()

    /**
     * The canonical form of path and its entries, as realpath() and then
     * list() of what it gave, asked for together: a round trip less.
     */
    @Synchronized
    @Throws(IOException::class)
    fun listCanonical(path: String): Pair<String, List<SftpEntry>> {
        /*
         * sftp-server's REALPATH drops "." and ".." as text, the kernel
         * checks each name before them for OPENDIR: the same folder only
         * without them, see sftp_realpath(). "" is the start folder to it.
         */
        if (path.isEmpty() || path.split('/').any { it == "." || it == ".." }) {
            val dir = realpath(path)
            return Pair(dir, list(dir))
        }
        val real = send(Writer(FXP_REALPATH).string(path))
        val open = send(Writer(FXP_OPENDIR).string(path))
        val dir = try {
            nameOf(reply(real))
        } catch (e: IOException) {
            /* The folder may have opened all the same. The first error is the one told. */
            if (!isBroken) {
                try {
                    val r = reply(open)
                    if (r.type == FXP_HANDLE) closeHandle(r.body.bytes())
                } catch (other: IOException) {
                    e.addSuppressed(other)
                }
            }
            throw e
        }
        return Pair(dir, entries(handleOf(reply(open))))
    }

    /* The entries of the directory open as handle, which is closed, no more asked for once there are enough. */
    private fun entries(handle: ByteArray, enough: Int = Int.MAX_VALUE): List<SftpEntry> {
        val entries = mutableListOf<SftpEntry>()
        var seen = 0
        var chars = 0L
        val pending = ArrayDeque<Int>()
        try {
            while (true) {
                /* A few in flight: sftp-server answers a hundred names at most each time. */
                while (pending.size < LIST_REQUESTS) pending.addLast(send(Writer(FXP_READDIR).bytes(handle)))
                val r = reply(pending.removeFirst())
                if (r.type == FXP_STATUS) {
                    val e = statusOf(r)
                    if (e.status != SftpException.EOF) throw e
                    /* Past the end, the replies to the requests still due are not waited for, nor kept if already read. */
                    for (id in pending) if (early.remove(id) == null) dropped.add(id)
                    pending.clear()
                    break
                }
                expect(r, FXP_NAME)
                val count = r.body.u32()
                /* The end comes as a status, but for Erlang's server in an empty folder. */
                if (count == 0) break
                if (count < 0) throw IOException("bad count")
                repeat(count) {
                    val name = r.body.name()
                    /* The ls -l line, not used. */
                    r.body.skip()
                    val attrs = r.body.attrs()
                    /* An empty name, or one with a slash, would name a file elsewhere: skipped, as OpenSSH's sftp does. */
                    if (name.isNotEmpty() && '/' !in name && name != "." && name != "..") entries.add(SftpEntry(name, attrs))
                    chars += name.length
                }
                seen += count
                /* Nor may a listing that never ends take all the memory, or go on when all of it is skipped. */
                if (seen > MAX_ENTRIES || chars > MAX_CHARS) throw IOException("too many files")
                if (entries.size >= enough) break
            }
        } finally {
            if (!isBroken) {
                drain(pending)
                closeHandle(handle)
            }
        }
        return entries
    }

    @Synchronized
    @Throws(IOException::class)
    fun mkdir(path: String) = ok(request(Writer(FXP_MKDIR).string(path).u32(0)))

    @Synchronized
    @Throws(IOException::class)
    fun rmdir(path: String) = ok(request(Writer(FXP_RMDIR).string(path)))

    @Synchronized
    @Throws(IOException::class)
    fun remove(path: String) = ok(request(Writer(FXP_REMOVE).string(path)))

    @Synchronized
    @Throws(IOException::class)
    fun rename(from: String, to: String) = ok(request(Writer(FXP_RENAME).string(from).string(to)))

    /**
     * Copy the file path to the stream open gives, called once the remote
     * file is open, so that failing to open it leaves the local one alone,
     * and closed afterwards. progress gets the bytes copied so far and
     * returns false to stop, which throws SftpCancelledException. From
     * offset on, to go on with a copy that stopped there, progress then
     * counting the bytes before it as well.
     */
    @Synchronized
    @Throws(IOException::class)
    fun download(path: String, open: () -> OutputStream, offset: Long = 0, progress: (Long) -> Boolean = { true }) {
        val handle = handleOf(request(Writer(FXP_OPEN).string(path).u32(FXF_READ).u32(0)))
        val pending = ArrayDeque<Read>()
        try {
            open().use { out -> copy(handle, out, pending, progress, offset) }
        } finally {
            if (!isBroken) {
                drain(pending.map { it.id })
                closeHandle(handle)
            }
        }
    }

    /* A READ in flight, of length bytes at offset. */
    private class Read(val id: Int, val offset: Long, val length: Int)

    private fun read(handle: ByteArray, offset: Long, length: Int) =
        Read(send(Writer(FXP_READ).bytes(handle).u64(offset).u32(length)), offset, length)

    private fun copy(handle: ByteArray, out: OutputStream, pending: ArrayDeque<Read>,
        progress: (Long) -> Boolean, start: Long) {
        var offset = start
        var done = start
        var eof = false
        while (true) {
            while (!eof && pending.size < MAX_REQUESTS) {
                pending.addLast(read(handle, offset, CHUNK))
                offset += CHUNK
            }
            val asked = pending.removeFirstOrNull() ?: break
            val r = reply(asked.id)
            /*
             * Past the end, the replies still due are dropped: a file
             * growing meanwhile answers with data beyond it, the copy
             * ends where the end was met.
             */
            if (eof) continue
            if (r.type == FXP_STATUS) {
                val e = statusOf(r)
                if (e.status != SftpException.EOF) throw e
                eof = true
                continue
            }
            expect(r, FXP_DATA)
            val n = r.body.stringLength()
            /* The end comes as a status, empty data would ask the same again forever. */
            if (asked.offset != done || n > asked.length || n == 0) throw IOException("unexpected data")
            r.body.writeTo(out, n)
            done += n
            /*
             * A short read, the rest of that range is asked first, the
             * requests after it still hold, as OpenSSH's sftp does: a
             * server answering less each time keeps its pipeline full.
             */
            if (n < asked.length) pending.addFirst(read(handle, done, asked.length - n))
            if (!progress(done)) throw SftpCancelledException()
        }
    }

    /**
     * Copy input to the file path, created or truncated, in place like
     * OpenSSH's sftp: the file keeps its owner, group, permissions and
     * links. A stopped upload of a new file removes it, one replacing a
     * file leaves it cut short, as one through a link, even a dangling
     * one. Only a regular file is replaced: the server opening a FIFO
     * would wait for a reader and answer nothing more. Unless replace,
     * nothing is replaced, not even a file made since it was looked for.
     * progress works as in download().
     */
    @Synchronized
    @Throws(IOException::class)
    fun upload(input: InputStream, path: String, replace: Boolean = true, progress: (Long) -> Boolean = { true }) {
        put(input, path, progress, -1, -1, replace)
    }

    /**
     * Go on with an upload of input, length bytes long, to path, cut short
     * with its connection once sent bytes of input were read. What the
     * server has is kept, but for its last IN_FLIGHT bytes: the writes in
     * flight then may have landed in any order, a hole may be left among
     * them. Uploaded from the start when the file is gone, holds more than
     * was sent, which the upload did not write, or less than the writes
     * before those in flight, which it had: another file took its place. So
     * too when it is as long as the one replaced, replaced bytes, -1 for
     * none: some servers keep that one until the upload is complete.
     */
    @Synchronized
    @Throws(IOException::class)
    fun resumeUpload(input: InputStream, length: Long, sent: Long, replaced: Long, path: String,
        progress: (Long) -> Boolean = { true }) {
        put(input, path, progress, minOf(length, sent), replaced, true)
    }

    /* As upload(), resumed when known, the bytes of input the server may have, is not -1, see resumeUpload(). */
    private fun put(input: InputStream, path: String, progress: (Long) -> Boolean, known: Long, replaced: Long,
        replace: Boolean) {
        /* What the server said when it is not there, null when it is. */
        val missing = try {
            lstat(path)
            null
        } catch (e: SftpException) {
            if (!isMissing(e)) throw e
            e.status
        }
        val existed = missing == null
        if (existed && !replace) throw IOException(shownName(path.substringAfterLast('/')) + " exists already")
        var size: Long? = null
        if (existed) {
            val target = try {
                stat(path)
            } catch (e: SftpException) {
                if (!isMissing(e)) throw e
                null
            }
            if (target?.permissions != null && !target.isFile) throw IOException("not a regular file")
            size = target?.size
        }
        val offset = size?.takeIf { it != replaced && mayHold(it, known) }?.let { maxOf(0L, it - IN_FLIGHT) } ?: 0L
        /*
         * Stopped before it began, as between the files of an upload, it
         * must not truncate one: seen right before the open.
         */
        if (!progress(offset)) throw SftpCancelledException()
        val flags = FXF_WRITE or FXF_CREAT or (if (offset == 0L) FXF_TRUNC else 0) or (if (replace) 0 else FXF_EXCL)
        /* An open that fails made no file, one there now is another's. */
        val handle = handleOf(request(Writer(FXP_OPEN).string(path).u32(flags).u32(0)))
        var done = false
        /* Whether the server took any of it. */
        var taken = false
        try {
            val kept = write(input, handle, progress, offset, { taken = true }) { sizeOf(handle, path) == size }
            done = true
            /*
             * SeaweedFS before 4.49 writes to a file of its own and puts it
             * in place once closed, with zeros for what was there.
             */
            if (kept != null && !holds(path, kept.first, kept.second))
                throw IOException("the server did not keep the start of the file, upload it again")
        } finally {
            if (!done && !existed) {
                try {
                    /*
                     * OpenList opens even what is there, hidden or made
                     * meanwhile, and refuses the first write: that one stays.
                     */
                    if (taken || missing == SftpException.NO_SUCH_FILE || sizeOf(path) == 0L)
                        request(Writer(FXP_REMOVE).string(path))
                } catch (_: IOException) {
                }
            }
        }
    }

    /*
     * Whether the file path has bytes at offset, of which the server may
     * answer less. A file that may be written but not read passes.
     */
    private fun holds(path: String, offset: Long, bytes: ByteArray): Boolean {
        val handle = try {
            handleOf(request(Writer(FXP_OPEN).string(path).u32(FXF_READ).u32(0)))
        } catch (_: SftpException) {
            return true
        }
        try {
            val r = reply(read(handle, offset, bytes.size).id)
            if (r.type == FXP_STATUS) return statusOf(r).status != SftpException.EOF
            expect(r, FXP_DATA)
            val got = r.body.bytes()
            return got.isNotEmpty() && got.contentEquals(bytes.copyOf(got.size))
        } finally {
            if (!isBroken) closeHandle(handle)
        }
    }

    /*
     * The size of the file path open as handle, by its path when the server
     * refuses to tell it by the handle, null when it is not told.
     */
    private fun sizeOf(handle: ByteArray, path: String): Long? = try {
        attrsOf(request(Writer(FXP_FSTAT).bytes(handle))).size
    } catch (_: SftpException) {
        try {
            stat(path).size
        } catch (_: SftpException) {
            null
        }
    }

    /*
     * Copy input to the file open as handle, from start on if what comes
     * before is still intact there, and close it. The offset and the bytes
     * of the last piece left as it was, a CHUNK at most, but for the zeros
     * it starts with: a server that lost it has zeros there. Null for none.
     * taken is called when the server took a write, even if others fail.
     */
    private fun write(input: InputStream, handle: ByteArray, progress: (Long) -> Boolean, start: Long,
        taken: () -> Unit, intact: () -> Boolean): Pair<Long, ByteArray>? {
        val pending = ArrayDeque<Int>()
        val next = {
            ok(reply(pending.removeFirst()))
            taken()
        }
        var failed = true
        var closing = false
        try {
            /*
             * Some servers, the one of the Pterodactyl game panel, empty any
             * file they open to write: all of it is sent then, which progress
             * is told.
             */
            val from = if (start == 0L || intact()) start else 0L
            if (from < start && !progress(0)) throw SftpCancelledException()
            val buf = ByteArray(CHUNK)
            var kept: Pair<Long, ByteArray>? = null
            var offset = 0L
            while (offset < from) {
                val n = input.read(buf, 0, minOf(CHUNK.toLong(), from - offset).toInt())
                if (n < 0) throw IOException("file shorter than before")
                var i = 0
                while (i < n && buf[i] == 0.toByte()) i++
                if (i < n) kept = Pair(offset + i, buf.copyOfRange(i, n))
                offset += n
            }
            while (true) {
                val n = input.readNBytes(buf, 0, CHUNK)
                if (n <= 0) break
                pending.addLast(send(Writer(FXP_WRITE).bytes(handle).u64(offset).data(buf, n)))
                offset += n
                if (pending.size >= MAX_REQUESTS) next()
                if (!progress(offset)) throw SftpCancelledException()
            }
            /*
             * Closing reports errors of the last writes, they matter then.
             * Sent right behind them, it is answered after them: requests on
             * one handle act as if made one at a time, the write errors still
             * come first.
             */
            pending.addLast(send(Writer(FXP_CLOSE).bytes(handle)))
            closing = true
            while (pending.isNotEmpty()) next()
            failed = false
            return kept
        } finally {
            if (!isBroken) {
                /* The last one tells of the close, once closing. */
                val rest = if (closing) 1 else 0
                while (pending.size > rest) {
                    val r = reply(pending.removeFirst())
                    try {
                        ok(r)
                        taken()
                    } catch (_: IOException) {
                    }
                }
                drain(pending)
                if (failed && !closing) closeHandle(handle)
            }
        }
    }

    override fun close() {
        try {
            output.close()
        } finally {
            input.close()
        }
    }

    /* Read and drop the replies to the request ids, to keep the stream in step. */
    private fun drain(ids: Iterable<Int>) {
        for (id in ids) reply(id)
    }

    /*
     * Its status is not looked at: closing after reading, or after an
     * error, a refusal changes nothing. So its reply is not waited for,
     * the next request does not wait a round trip more.
     */
    private fun closeHandle(handle: ByteArray) {
        dropped.add(send(Writer(FXP_CLOSE).bytes(handle)))
    }

    private fun request(w: Writer): Reply = reply(send(w))

    private fun send(w: Writer): Int {
        broken?.let { throw IOException(it.message) }
        val id = nextId++
        w.id(id)
        waiting.add(id)
        try {
            w.writeTo(output)
            output.flush()
        } catch (e: IOException) {
            broken = e
            throw e
        }
        return id
    }

    private fun reply(id: Int): Reply {
        broken?.let { throw IOException(it.message) }
        early.remove(id)?.let { return it }
        try {
            while (true) {
                val r = readPacket()
                val got = r.body.u32()
                if (!waiting.remove(got)) throw IOException("unexpected reply")
                if (dropped.remove(got)) continue
                if (got == id) return r
                early[got] = r
            }
        } catch (e: IOException) {
            broken = e
            throw e
        }
    }

    private fun readPacket(): Reply {
        val length = try {
            input.readInt()
        } catch (_: EOFException) {
            throw IOException("connection closed")
        }
        /* Mostly text from the shell, as sftp tells, see get_msg_extended() in sftp-client.c. */
        if (length < 1 || length > MAX_PACKET)
            throw IOException("bad packet length $length, ensure the remote shell produces no output for non-interactive sessions")
        val packet = ByteArray(length)
        /* Cut in the middle as well, the end would otherwise show as "null". */
        try {
            input.readFully(packet)
        } catch (_: EOFException) {
            throw IOException("connection closed")
        }
        val body = Reader(packet, 1)
        return Reply(packet[0].toInt() and 0xff, body)
    }

    private fun expect(r: Reply, type: Int) {
        if (r.type == type) return
        if (r.type == FXP_STATUS) throw statusOf(r)
        throw IOException("unexpected reply type ${r.type}")
    }

    private fun ok(r: Reply) {
        expect(r, FXP_STATUS)
        val e = statusOf(r)
        if (e.status != FX_OK) throw e
    }

    private fun statusOf(r: Reply): SftpException {
        expect(r, FXP_STATUS)
        val code = r.body.u32()
        /*
         * Only shown, never sent back, see shownName(). Cut short: a whole
         * packet of it, for each file refused, would fill the memory.
         */
        /* Cisco's servers leave the message out. */
        var message = if (r.body.atEnd) "" else shownName(decodeName(r.body.bytes()))
        if (message.length > MAX_MESSAGE)
            message = message.take(if (message[MAX_MESSAGE - 1].isHighSurrogate()) MAX_MESSAGE - 1 else MAX_MESSAGE)
        return SftpException(code, message.ifEmpty { "error $code" })
    }

    private fun attrsOf(r: Reply): SftpAttrs {
        expect(r, FXP_ATTRS)
        return r.body.attrs()
    }

    private fun handleOf(r: Reply): ByteArray {
        expect(r, FXP_HANDLE)
        return r.body.bytes()
    }

    /* A packet being built, the request id inserted by send(). */
    private class Writer(private val type: Int) {
        private val buf = ByteArrayOutputStream()
        private val out = DataOutputStream(buf)
        private var id: Int? = null
        private var data: ByteArray? = null
        private var dataLength = 0

        fun id(id: Int) {
            this.id = id
        }

        fun u32(v: Int) = apply { out.writeInt(v) }

        fun u64(v: Long) = apply { out.writeLong(v) }

        /* sftp-server reads names as C strings and exits on a NUL in one. */
        fun string(s: String) = apply {
            if ('\u0000' in s) throw IOException("NUL in name")
            bytes(encodeName(s))
        }

        fun bytes(b: ByteArray, n: Int = b.size) = apply {
            out.writeInt(n)
            out.write(b, 0, n)
        }

        /* The last field, as bytes(), not copied: written from b by writeTo(), which must come first. */
        fun data(b: ByteArray, n: Int) = apply {
            data = b
            dataLength = n
        }

        /* INIT alone has no request id. */
        fun writeTo(o: OutputStream) {
            val head = if (id == null) 1 else 5
            val d = DataOutputStream(o)
            d.writeInt(head + buf.size() + (data?.let { 4 + dataLength } ?: 0))
            d.writeByte(type)
            id?.let { d.writeInt(it) }
            buf.writeTo(o)
            data?.let {
                d.writeInt(dataLength)
                o.write(it, 0, dataLength)
            }
        }
    }

    /* The fields of a received packet, bounds checked. */
    private class Reader(private val b: ByteArray, private var pos: Int) {
        val atEnd: Boolean
            get() = pos == b.size

        fun u32(): Int {
            need(4)
            val v = (b[pos].toInt() and 0xff shl 24) or (b[pos + 1].toInt() and 0xff shl 16) or
                (b[pos + 2].toInt() and 0xff shl 8) or (b[pos + 3].toInt() and 0xff)
            pos += 4
            return v
        }

        fun u64(): Long = (u32().toLong() and 0xffffffffL shl 32) or (u32().toLong() and 0xffffffffL)

        fun bytes(): ByteArray {
            val n = stringLength()
            return b.copyOfRange(pos, pos + n).also { pos += n }
        }

        /* The length of a string, its n bytes then taken by writeTo() without a copy. */
        fun stringLength(): Int {
            val n = u32()
            if (n < 0) throw IOException("bad string length")
            need(n)
            return n
        }

        fun skip() {
            val n = stringLength()
            pos += n
        }

        fun writeTo(out: OutputStream, n: Int) {
            out.write(b, pos, n)
            pos += n
        }

        /*
         * A name or path, refused beyond PATH_MAX: the browser keeps paths
         * in the state Android saves, which a server could make too large.
         */
        fun name(): String {
            val b = bytes()
            if (b.size > MAX_NAME) throw IOException("name too long")
            return decodeName(b)
        }

        fun attrs(): SftpAttrs {
            val flags = u32()
            val size = if (flags and ATTR_SIZE != 0) u64() else null
            if (flags and ATTR_UIDGID != 0) {
                u32()
                u32()
            }
            val permissions = if (flags and ATTR_PERMISSIONS != 0) u32() else null
            var mtime: Long? = null
            if (flags and ATTR_ACMODTIME != 0) {
                u32()
                mtime = u32().toLong() and 0xffffffffL
            }
            if (flags and ATTR_EXTENDED != 0) {
                repeat(u32()) {
                    bytes()
                    bytes()
                }
            }
            return SftpAttrs(size, permissions, mtime)
        }

        private fun need(n: Int) {
            if (n > b.size - pos) throw IOException("truncated packet")
        }
    }

    companion object {
        private const val VERSION = 3
        private const val BUFFER_SIZE = 65536
        /* Read and write size, that of OpenSSH's sftp when the server announces no limits@openssh.com. */
        private const val CHUNK = 32768
        /*
         * Requests in flight, as OpenSSH's sftp: 2 MiB, the channel window
         * of ssh, so that a link with a long round trip stays busy.
         */
        private const val MAX_REQUESTS = 64
        /* READDIR requests in flight. */
        private const val LIST_REQUESTS = 8

        /** The most bytes in flight, those a transfer cut short may have lost. */
        const val IN_FLIGHT = MAX_REQUESTS.toLong() * CHUNK

        /**
         * Whether a server file of size may be what an upload cut short
         * left, known the bytes it may have, -1 for none, see
         * resumeUpload(): no more, and at most the writes in flight less.
         */
        fun mayHold(size: Long, known: Long): Boolean = known >= 0 && size <= known && size >= known - IN_FLIGHT
        /* OpenSSH's limit, a READ reply of CHUNK fits easily. */
        private const val MAX_PACKET = 256 * 1024
        private const val MAX_MESSAGE = 256
        private const val MAX_ENTRIES = 200_000
        private const val MAX_NAME = 4096
        private const val MAX_CHARS = 16L * 1024 * 1024

        private const val FXP_INIT = 1
        private const val FXP_VERSION = 2
        private const val FXP_OPEN = 3
        private const val FXP_CLOSE = 4
        private const val FXP_READ = 5
        private const val FXP_WRITE = 6
        private const val FXP_LSTAT = 7
        private const val FXP_FSTAT = 8
        private const val FXP_OPENDIR = 11
        private const val FXP_READDIR = 12
        private const val FXP_REMOVE = 13
        private const val FXP_MKDIR = 14
        private const val FXP_RMDIR = 15
        private const val FXP_REALPATH = 16
        private const val FXP_STAT = 17
        private const val FXP_RENAME = 18
        private const val FXP_STATUS = 101
        private const val FXP_HANDLE = 102
        private const val FXP_DATA = 103
        private const val FXP_NAME = 104
        private const val FXP_ATTRS = 105

        private const val FX_OK = 0

        private const val FXF_READ = 1
        private const val FXF_WRITE = 2
        private const val FXF_CREAT = 8
        private const val FXF_TRUNC = 0x10
        private const val FXF_EXCL = 0x20

        private const val ATTR_SIZE = 1
        private const val ATTR_UIDGID = 2
        private const val ATTR_PERMISSIONS = 4
        private const val ATTR_ACMODTIME = 8
        private const val ATTR_EXTENDED = 0x80000000.toInt()
    }
}

/*
 * Names are bytes to SFTP. Those that are not UTF-8 keep each stray byte
 * b as the lone surrogate U+DC00 + b, like Python's surrogateescape, so
 * that they go back to the server as they came.
 */
internal fun decodeName(b: ByteArray): String {
    val sb = StringBuilder(b.size)
    var i = 0
    while (i < b.size) {
        val n = sequence(b, i)
        if (n == 0) {
            sb.append((ESCAPE + (b[i].toInt() and 0xff)).toChar())
            i++
        } else if (n == 1) {
            sb.append(b[i].toInt().toChar())
            i++
        } else {
            sb.append(String(b, i, n, Charsets.UTF_8))
            i += n
        }
    }
    return sb.toString()
}

/*
 * The length of the well-formed UTF-8 sequence at b[i], 0 if there is
 * none, after table 3-7 of the Unicode standard. Checked here, decoders
 * differ on what they take, Android's from the JVM's.
 */
private fun sequence(b: ByteArray, i: Int): Int {
    val (n, low, high) = when (b[i].toInt() and 0xff) {
        in 0x00..0x7f -> return 1
        in 0xc2..0xdf -> Triple(2, 0x80, 0xbf)
        0xe0 -> Triple(3, 0xa0, 0xbf)
        0xed -> Triple(3, 0x80, 0x9f)
        in 0xe1..0xef -> Triple(3, 0x80, 0xbf)
        0xf0 -> Triple(4, 0x90, 0xbf)
        in 0xf1..0xf3 -> Triple(4, 0x80, 0xbf)
        0xf4 -> Triple(4, 0x80, 0x8f)
        else -> return 0
    }
    if (i + n > b.size) return 0
    for (k in 1 until n) {
        val c = b[i + k].toInt() and 0xff
        if (c !in (if (k == 1) low..high else 0x80..0xbf)) return 0
    }
    return n
}

/** The path of name in the directory dir. */
fun path(dir: String, name: String): String = if (dir == "/") "/$name" else "$dir/$name"

/**
 * name, or a path, as shown: lone surrogates make Android's accessibility
 * services fail, the bytes that are not UTF-8 show as U+FFFD instead.
 * Replaced here, Android's decoder may itself return lone surrogates.
 */
fun shownName(name: String): String {
    /* Most are, kept as they are rather than copied: a listing holds one for each entry. */
    if (name.none { it.isSurrogate() }) return name
    val sb = StringBuilder(name.length)
    var i = 0
    while (i < name.length) {
        val c = name[i]
        if (c.isHighSurrogate() && i + 1 < name.length && name[i + 1].isLowSurrogate()) {
            sb.append(c).append(name[i + 1])
            i += 2
        } else {
            sb.append(if (c.isSurrogate()) '\ufffd' else c)
            i++
        }
    }
    return sb.toString()
}

internal fun encodeName(s: String): ByteArray {
    val out = ByteArrayOutputStream(s.length)
    var start = 0
    for (i in s.indices) {
        val c = s[i].code
        /* Only bytes from 0x80 are escaped, a low surrogate after a high one is half of a pair. */
        if (c in ESCAPE + 0x80..ESCAPE + 0xff && (i == 0 || !s[i - 1].isHighSurrogate())) {
            out.write(s.substring(start, i).toByteArray())
            out.write(c - ESCAPE)
            start = i + 1
        }
    }
    out.write(s.substring(start).toByteArray())
    return out.toByteArray()
}

private const val ESCAPE = 0xdc00
