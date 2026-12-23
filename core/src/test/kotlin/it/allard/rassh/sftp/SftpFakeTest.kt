package it.allard.rassh.sftp

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/*
 * Replies a real server does not easily give, from a scripted one. It
 * answers forever, a client that does not give up hangs: the timeout
 * makes that a failure, long enough for a busy machine.
 */
class SftpFakeTest {
    @Test(timeout = TIMEOUT)
    fun listReportsTheServerError() {
        val fake = FakeServer { type, id, _ ->
            when (type) {
                1 -> FakeServer.packet(2) { writeInt(3) }
                11 -> FakeServer.packet(102) { writeInt(id); with(FakeServer) { string("h") } }
                else -> FakeServer.packet(101) {
                    writeInt(id)
                    writeInt(if (type == 12) SftpException.PERMISSION_DENIED else 0)
                    with(FakeServer) {
                        string(if (type == 12) "denied" else "")
                        string("")
                    }
                }
            }
        }
        val client = SftpClient(fake.clientIn, fake.clientOut)
        val e = assertFailsWith<SftpException> { client.list("/d") }
        assertEquals(SftpException.PERMISSION_DENIED, e.status)
        assertEquals("denied", e.message)
        /* An error the server reports leaves the connection as it was. */
        assertTrue(!client.isBroken)
    }

    @Test(timeout = TIMEOUT)
    fun longErrorIsCut() {
        val fake = FakeServer { type, id, _ ->
            when (type) {
                1 -> FakeServer.packet(2) { writeInt(3) }
                else -> FakeServer.packet(101) {
                    writeInt(id)
                    writeInt(SftpException.PERMISSION_DENIED)
                    /* The pair of a character outside the BMP across the cut. */
                    with(FakeServer) { string("x".repeat(255) + "\uD83D\uDE00" + "y".repeat(200_000)) }
                }
            }
        }
        val e = assertFailsWith<SftpException> { SftpClient(fake.clientIn, fake.clientOut).stat("/f") }
        assertEquals("x".repeat(255), e.message)
    }

    @Test(timeout = TIMEOUT)
    fun connectionLostIsBroken() {
        /* The version, then nothing more: ssh gone. */
        val version = byteArrayOf(0, 0, 0, 5, 2, 0, 0, 0, 3)
        val client = SftpClient(java.io.ByteArrayInputStream(version), java.io.ByteArrayOutputStream())
        assertEquals("connection closed", assertFailsWith<java.io.IOException> { client.stat("/f") }.message)
        assertTrue(client.isBroken)
    }

    @Test(timeout = TIMEOUT)
    fun outOfStepStaysBroken() {
        /* The version and the handle of the directory, then text from the shell. */
        val input = byteArrayOf(0, 0, 0, 5, 2, 0, 0, 0, 3, 0, 0, 0, 10, 102, 0, 0, 0, 0, 0, 0, 0, 1, 'h'.code.toByte()) +
            "Welcome to the machine\n".toByteArray()
        val output = java.io.ByteArrayOutputStream()
        val client = SftpClient(java.io.ByteArrayInputStream(input), output)
        val e = assertFailsWith<java.io.IOException> { client.list("/d") }
        assertTrue(e.message!!.startsWith("bad packet length ${0x57656c63},"))
        assertTrue(client.isBroken)
        /* Nothing more is sent, nor read from the middle of the text. */
        val sent = output.size()
        assertEquals(e.message, assertFailsWith<java.io.IOException> { client.stat("/f") }.message)
        assertEquals(sent, output.size())
    }

    @Test(timeout = TIMEOUT)
    fun replyToNoRequestIsBroken() {
        /* The version, then the attributes of request 0 twice and of 7, never sent. */
        val attrs = { id: Byte -> byteArrayOf(0, 0, 0, 9, 105, 0, 0, 0, id, 0, 0, 0, 0) }
        val version = byteArrayOf(0, 0, 0, 5, 2, 0, 0, 0, 3)
        for (input in listOf(version + attrs(0) + attrs(0), version + attrs(7))) {
            val client = SftpClient(java.io.ByteArrayInputStream(input), java.io.ByteArrayOutputStream())
            if (input.size > version.size + 13) client.stat("/f")
            assertEquals("unexpected reply", assertFailsWith<java.io.IOException> { client.stat("/f") }.message)
            assertTrue(client.isBroken)
        }
    }

    @Test(timeout = TIMEOUT)
    fun emptyReadsEnd() {
        val fake = FakeServer { type, id, _ ->
            when (type) {
                1 -> FakeServer.packet(2) { writeInt(3) }
                3 -> FakeServer.packet(102) { writeInt(id); with(FakeServer) { string("h") } }
                5 -> FakeServer.packet(103) { writeInt(id); writeInt(0) }
                else -> FakeServer.packet(101) {
                    writeInt(id)
                    writeInt(0)
                    with(FakeServer) {
                        string("")
                        string("")
                    }
                }
            }
        }
        val client = SftpClient(fake.clientIn, fake.clientOut)
        val e = assertFailsWith<java.io.IOException> { client.download("/f", { java.io.ByteArrayOutputStream() }) }
        assertEquals("unexpected data", e.message)
    }

    /* A server answering every READDIR with count entries, never with the end. */
    private fun endless(count: Int, name: (Int) -> String) = FakeServer { type, id, _ ->
        when (type) {
            1 -> FakeServer.packet(2) { writeInt(3) }
            11 -> FakeServer.packet(102) { writeInt(id); with(FakeServer) { string("h") } }
            12 -> FakeServer.packet(104) {
                writeInt(id)
                writeInt(count)
                repeat(count) {
                    with(FakeServer) {
                        string(name(it))
                        string("")
                    }
                    writeInt(0)
                }
            }
            else -> FakeServer.packet(101) {
                writeInt(id)
                writeInt(0)
                with(FakeServer) {
                    string("")
                    string("")
                }
            }
        }
    }

    @Test(timeout = TIMEOUT)
    fun listEnds() {
        /* Names the listing skips must not keep it going either. */
        for (name in listOf<(Int) -> String>({ "f$it" }, { "" }, { "../f$it" })) {
            val fake = endless(1000, name)
            val client = SftpClient(fake.clientIn, fake.clientOut)
            assertEquals("too many files", assertFailsWith<java.io.IOException> { client.list("/d") }.message)
        }
        /* No entry at all is the end too, Erlang's server answers so for an empty folder. */
        val fake = endless(0) { "" }
        assertEquals(0, SftpClient(fake.clientIn, fake.clientOut).list("/d").size)
    }

    /* A status with its code alone, as Cisco's servers send it. */
    @Test(timeout = TIMEOUT)
    fun statusWithoutMessage() {
        var code = SftpException.EOF
        val fake = FakeServer { type, id, _ ->
            when (type) {
                1 -> FakeServer.packet(2) { writeInt(3) }
                11 -> FakeServer.packet(102) { writeInt(id); with(FakeServer) { string("h") } }
                else -> FakeServer.packet(101) { writeInt(id); writeInt(if (type == 12) code else 0) }
            }
        }
        val client = SftpClient(fake.clientIn, fake.clientOut)
        assertEquals(0, client.list("/d").size)
        client.mkdir("/d/new")
        code = SftpException.PERMISSION_DENIED
        val e = assertFailsWith<SftpException> { client.list("/d") }
        assertEquals("error 3", e.message)
        assertTrue(!client.isBroken)
    }

    /* A missing file told as a failure, as wolfSSH's and OpenList's servers do: known once its folder does not list it. */
    @Test(timeout = TIMEOUT)
    fun missingToldAsFailure() {
        val opened = mutableListOf<Int>()
        /* The folder holds a, told by every other request to read it. */
        var told = false
        val fake = FakeServer { type, id, packet ->
            val entry = type == 12 && !told
            told = entry
            when {
                type == 1 -> FakeServer.packet(2) { writeInt(3) }
                type == 3 || type == 11 -> FakeServer.packet(102) {
                    if (type == 3) opened.add(java.nio.ByteBuffer.wrap(packet, packet.size - 8, 4).getInt())
                    writeInt(id)
                    with(FakeServer) { string("h") }
                }
                entry -> FakeServer.packet(104) {
                    writeInt(id)
                    writeInt(1)
                    with(FakeServer) {
                        string("a")
                        string("")
                    }
                    writeInt(0)
                }
                else -> FakeServer.packet(101) {
                    writeInt(id)
                    writeInt(if (type == 7 || type == 17) SftpException.FAILURE else if (type == 12) SftpException.EOF else 0)
                    with(FakeServer) {
                        string("")
                        string("")
                    }
                }
            }
        }
        val client = SftpClient(fake.clientIn, fake.clientOut)
        val upload = { client.upload(ByteArray(10).inputStream(), "/d/b", false) }
        assertEquals(SftpException.FAILURE, assertFailsWith<SftpException> { upload() }.status)
        /* It fails for a file that is there, so may any other be. */
        assertEquals(listOf("a"), client.existing("/d", listOf("a")))
        assertFailsWith<SftpException> { upload() }
        assertFailsWith<SftpException> { client.sizeOf("/d/b") }
        assertEquals(listOf("a"), client.existing("/d", listOf("a", "b")))
        assertEquals(emptyList(), opened)
        assertEquals(null, client.sizeOf("/d/b"))
        upload()
        /* Write, create, truncate, and only if it is not there. */
        assertEquals(listOf(0x3a), opened)
    }

    /*
     * OpenList refuses the first write, not the open, when there is a file:
     * it stays, but for an empty one, which wolfSSH's open may have made.
     */
    @Test(timeout = TIMEOUT)
    fun refusedAtTheFirstWrite() {
        var missing = SftpException.FAILURE
        /* Null for a reply that is no status. */
        var written: Int? = SftpException.FAILURE
        var size = 27L
        val asked = mutableListOf<Int>()
        val fake = FakeServer { type, id, _ ->
            asked.add(type)
            when {
                type == 1 -> FakeServer.packet(2) { writeInt(3) }
                type == 3 || type == 11 -> FakeServer.packet(102) {
                    writeInt(id)
                    with(FakeServer) { string("h") }
                }
                type == 17 -> FakeServer.packet(105) {
                    writeInt(id)
                    writeInt(1)
                    writeLong(size)
                }
                type == 6 && written == null -> FakeServer.packet(103) { writeInt(id) }
                else -> FakeServer.packet(101) {
                    writeInt(id)
                    writeInt(when (type) {
                        6 -> written ?: 0
                        7 -> missing
                        12 -> SftpException.EOF
                        else -> 0
                    })
                    with(FakeServer) {
                        string("")
                        string("")
                    }
                }
            }
        }
        val client = SftpClient(fake.clientIn, fake.clientOut)
        assertEquals(emptyList(), client.existing("/d", listOf("b")))
        val removes = { stopped: Boolean ->
            asked.clear()
            val e = assertFailsWith<java.io.IOException> {
                client.upload(ByteArray(10).inputStream(), "/d/b", false) { !stopped || it == 0L }
            }
            assertEquals(stopped, e is SftpCancelledException)
            /* It is closed in any case. */
            assertTrue(4 in asked)
            13 in asked
        }
        assertFalse(removes(false))
        assertFalse(removes(true))
        written = null
        assertFalse(removes(true))
        written = SftpException.FAILURE
        /* This one told that there was none, the failure before was another. */
        missing = SftpException.NO_SUCH_FILE
        assertTrue(removes(false))
        missing = SftpException.FAILURE
        size = 0
        assertTrue(removes(false))
        size = 10
        written = 0
        assertTrue(removes(true))
    }

    /* Not read any further, a listing without end does not matter. */
    @Test(timeout = TIMEOUT)
    fun isEmptyReadsTheFirstEntry() {
        val fake = endless(1000) { "f$it" }
        val client = SftpClient(fake.clientIn, fake.clientOut)
        assertTrue(!client.isEmpty("/d"))
        assertTrue(!client.isBroken)
    }

    /*
     * A server with one file, whose first held bytes are there, that opening
     * it to write empties: at once or, written apart, when it is closed, or
     * that it keeps. Without fstat it only tells the size by the path.
     */
    private fun emptying(file: ByteArray, held: Int, apart: Boolean, readable: Boolean = true,
        asked: MutableList<Int> = mutableListOf(), keeps: Boolean = false, fstat: Boolean = true): FakeServer {
        var size = held.toLong()
        var written = file
        fun status(id: Int, code: Int) = FakeServer.packet(101) {
            writeInt(id)
            writeInt(code)
            with(FakeServer) {
                string("")
                string("")
            }
        }
        return FakeServer { type, id, packet ->
            val fields = java.nio.ByteBuffer.wrap(packet)
            asked.add(type)
            when (type) {
                1 -> FakeServer.packet(2) { writeInt(3) }
                3 -> {
                    val read = fields.getInt(packet.size - 8) == 1
                    if (!read && apart) written = ByteArray(file.size)
                    if (!read && !apart && !keeps) size = 0
                    if (read && !readable) status(id, SftpException.PERMISSION_DENIED)
                    else FakeServer.packet(102) { writeInt(id); with(FakeServer) { string("h") } }
                }
                4 -> {
                    written.copyInto(file)
                    status(id, 0)
                }
                5 -> FakeServer.packet(103) {
                    writeInt(id)
                    writeInt(fields.getInt(18))
                    write(file, fields.getLong(10).toInt(), fields.getInt(18))
                }
                6 -> {
                    packet.copyInto(written, fields.getLong(10).toInt(), 22)
                    status(id, 0)
                }
                else -> if (type == 8 && !fstat) status(id, 8)
                    else FakeServer.packet(105) { writeInt(id); writeInt(1); writeLong(size) }
            }
        }
    }

    /* As the Pterodactyl game panel's: all of it is sent then, which is told. */
    @Test(timeout = TIMEOUT)
    fun resumeOverAServerEmptyingTheFile() {
        val data = ByteArray(5_000_000) { (it * 31).toByte() }
        val file = data.copyOf(4_000_000).copyOf(data.size)
        val fake = emptying(file, 4_000_000, false)
        val client = SftpClient(fake.clientIn, fake.clientOut)
        val told = mutableListOf<Long>()
        client.resumeUpload(data.inputStream(), data.size.toLong(), 4_100_000, -1, "/f") { told.add(it) }
        assertContentEquals(data, file)
        assertEquals(listOf(4_000_000 - SftpClient.IN_FLIGHT, 0, 32768), told.take(3))
        /*
         * Stopped when told so, it does not leave the file open: LSTAT,
         * STAT, OPEN, FSTAT, CLOSE. That one is not waited for, the STAT
         * after it is.
         */
        val asked = mutableListOf<Int>()
        val again = emptying(file, 4_000_000, false, asked = asked)
        val stopped = SftpClient(again.clientIn, again.clientOut)
        assertFailsWith<SftpCancelledException> {
            stopped.resumeUpload(data.inputStream(), data.size.toLong(), 4_100_000, -1, "/f") { it > 0 }
        }
        stopped.stat("/f")
        assertEquals(listOf(1, 7, 17, 3, 8, 4, 17), asked)
    }

    /* What such a server kept is not sent again, what it emptied is. */
    @Test(timeout = TIMEOUT)
    fun resumeOverAServerWithoutFstat() {
        val data = ByteArray(5_000_000) { (it * 31).toByte() }
        val start = 4_000_000 - SftpClient.IN_FLIGHT
        for ((keeps, first) in listOf(true to listOf(start, start + 32768), false to listOf(start, 0, 32768))) {
            val file = data.copyOf(4_000_000).copyOf(data.size)
            val fake = emptying(file, 4_000_000, false, keeps = keeps, fstat = false)
            val client = SftpClient(fake.clientIn, fake.clientOut)
            val told = mutableListOf<Long>()
            client.resumeUpload(data.inputStream(), data.size.toLong(), 4_100_000, -1, "/f") { told.add(it) }
            assertContentEquals(data, file)
            assertEquals(first, told.take(first.size))
        }
    }

    /*
     * As SeaweedFS before 4.49: only seen once closed, by the bytes that
     * are not zeros, and not with the right to write alone.
     */
    @Test(timeout = TIMEOUT)
    fun resumeOverAServerKeepingWhatIsWrittenLast() {
        for (zeros in listOf(4_000_000, 10_000, 0)) for (readable in listOf(true, false)) {
            val data = ByteArray(5_000_000) { if (it in zeros until 4_000_000) 0 else (it * 31).toByte() }
            val fake = emptying(data.copyOf(4_000_000).copyOf(data.size), 4_000_000, true, readable)
            val client = SftpClient(fake.clientIn, fake.clientOut)
            val resume = { client.resumeUpload(data.inputStream(), data.size.toLong(), 4_100_000, -1, "/f") }
            if (readable && zeros > 0) assertEquals("the server did not keep the start of the file, upload it again",
                assertFailsWith<java.io.IOException> { resume() }.message)
            else resume()
            assertTrue(!client.isBroken)
        }
    }

    @Test(timeout = TIMEOUT)
    fun listSkipsNamesNoFileHas() {
        val names = listOf(".", "..", "", "/", "../up", "a/b", "/etc/passwd", "f", "...", "a b", "-r")
        var listed = false
        val fake = FakeServer { type, id, _ ->
            when {
                type == 1 -> FakeServer.packet(2) { writeInt(3) }
                type == 11 -> FakeServer.packet(102) { writeInt(id); with(FakeServer) { string("h") } }
                type == 12 && !listed -> FakeServer.packet(104) {
                    listed = true
                    writeInt(id)
                    writeInt(names.size)
                    for (name in names) {
                        with(FakeServer) {
                            string(name)
                            string("")
                        }
                        writeInt(0)
                    }
                }
                else -> FakeServer.packet(101) {
                    writeInt(id)
                    writeInt(if (type == 12) SftpException.EOF else 0)
                    with(FakeServer) {
                        string("")
                        string("")
                    }
                }
            }
        }
        val client = SftpClient(fake.clientIn, fake.clientOut)
        assertEquals(listOf("f", "...", "a b", "-r"), client.list("/d").map { it.name })
    }

    @Test(timeout = TIMEOUT)
    fun repliesReadEarlyAreNotKept() {
        /* Eight READDIR are sent before the first reply is read: the end for the first one comes after the others. */
        var first = 0
        val fake = FakeServer { type, id, _ ->
            when (type) {
                1 -> FakeServer.packet(2) { writeInt(3) }
                11 -> {
                    first = id + 1
                    FakeServer.packet(102) { writeInt(id); with(FakeServer) { string("h") } }
                }
                else -> FakeServer.packet(101) {
                    writeInt(if (type == 12) first + (id - first + 1) % 8 else id)
                    writeInt(if (type == 12) SftpException.EOF else 0)
                    with(FakeServer) {
                        string("")
                        string("")
                    }
                }
            }
        }
        val client = SftpClient(fake.clientIn, fake.clientOut)
        repeat(3) { assertEquals(emptyList(), client.list("/d")) }
        val early = SftpClient::class.java.getDeclaredField("early")
        early.isAccessible = true
        assertEquals(emptyMap<Int, Any>(), early.get(client))
    }

    @Test(timeout = TIMEOUT)
    fun fileGrowingAfterTheEnd() {
        var reads = 0
        val fake = FakeServer { type, id, _ ->
            when (type) {
                1 -> FakeServer.packet(2) { writeInt(3) }
                3 -> FakeServer.packet(102) { writeInt(id); with(FakeServer) { string("h") } }
                /* Data, then the end, then data again as the file grows. */
                5 -> if (++reads == 2) FakeServer.packet(101) {
                    writeInt(id)
                    writeInt(SftpException.EOF)
                    with(FakeServer) {
                        string("")
                        string("")
                    }
                } else FakeServer.packet(103) { writeInt(id); writeInt(32768); write(ByteArray(32768)) }
                else -> FakeServer.packet(101) {
                    writeInt(id)
                    writeInt(0)
                    with(FakeServer) {
                        string("")
                        string("")
                    }
                }
            }
        }
        val client = SftpClient(fake.clientIn, fake.clientOut)
        val out = java.io.ByteArrayOutputStream()
        client.download("/f", { out })
        assertEquals(32768, out.size())
    }

    @Test(timeout = TIMEOUT)
    fun cutInAPacket() {
        val toClient = java.io.PipedOutputStream()
        val input = java.io.PipedInputStream(toClient, 1 shl 16)
        val out = java.io.DataOutputStream(toClient)
        /* A VERSION packet announced as 9 bytes, of which 5 come. */
        out.writeInt(9)
        out.write(byteArrayOf(2, 0, 0, 0, 3))
        out.close()
        val e = assertFailsWith<java.io.IOException> { SftpClient(input, java.io.ByteArrayOutputStream()) }
        assertEquals("connection closed", e.message)
    }

    @Test(timeout = TIMEOUT)
    fun shortReadsKeepThePipeline() {
        val size = 100_000
        var reads = 0
        val fake = FakeServer { type, id, packet ->
            when (type) {
                1 -> FakeServer.packet(2) { writeInt(3) }
                3 -> FakeServer.packet(102) { writeInt(id); with(FakeServer) { string("h") } }
                5 -> {
                    /* type, id, handle "h", offset, length */
                    val buf = java.nio.ByteBuffer.wrap(packet, 10, 12)
                    val offset = buf.long
                    val length = buf.int
                    if (offset < size) reads++
                    /* A server answering at most 10000 bytes a read. */
                    val n = minOf(length, 10_000, size - offset.toInt())
                    if (n <= 0) FakeServer.packet(101) {
                        writeInt(id)
                        writeInt(SftpException.EOF)
                        with(FakeServer) {
                            string("")
                            string("")
                        }
                    } else FakeServer.packet(103) {
                        writeInt(id)
                        writeInt(n)
                        write(ByteArray(n) { ((offset + it) % 251).toByte() })
                    }
                }
                else -> FakeServer.packet(101) {
                    writeInt(id)
                    writeInt(0)
                    with(FakeServer) {
                        string("")
                        string("")
                    }
                }
            }
        }
        val client = SftpClient(fake.clientIn, fake.clientOut)
        val out = java.io.ByteArrayOutputStream()
        client.download("/f", { out })
        assertContentEquals(ByteArray(size) { (it % 251).toByte() }, out.toByteArray())
        /*
         * Each short read asks the rest only, the requests in flight are
         * not thrown away: 4 reads for each 32 KiB, and 1 for the end.
         */
        assertEquals(13, reads)
    }

    @Test(timeout = TIMEOUT)
    fun cancelDuringLstatOpensNothing() {
        /* Cancel pressed while the server answers LSTAT, OPEN would truncate the file. */
        var cancelled = false
        var opened = false
        val fake = FakeServer { type, id, _ ->
            when (type) {
                1 -> FakeServer.packet(2) { writeInt(3) }
                7, 17 -> {
                    cancelled = true
                    FakeServer.packet(105) { writeInt(id); writeInt(0) }
                }
                3 -> {
                    opened = true
                    FakeServer.packet(102) { writeInt(id); with(FakeServer) { string("h") } }
                }
                else -> FakeServer.packet(101) {
                    writeInt(id)
                    writeInt(0)
                    with(FakeServer) {
                        string("")
                        string("")
                    }
                }
            }
        }
        val client = SftpClient(fake.clientIn, fake.clientOut)
        assertFailsWith<SftpCancelledException> {
            client.upload(java.io.ByteArrayInputStream(ByteArray(10)), "/f") { !cancelled }
        }
        assertTrue(!opened)
    }

    @Test(timeout = TIMEOUT)
    fun uploadOverAFifoRefused() {
        var opened = false
        val fake = FakeServer { type, id, _ ->
            when (type) {
                1 -> FakeServer.packet(2) { writeInt(3) }
                7, 17 -> FakeServer.packet(105) {
                    writeInt(id)
                    writeInt(4)
                    writeInt(if (type == 7) 0xa1ff else 0x11a4)
                }
                3 -> {
                    opened = true
                    FakeServer.packet(102) { writeInt(id); with(FakeServer) { string("h") } }
                }
                else -> FakeServer.packet(101) {
                    writeInt(id)
                    writeInt(0)
                    with(FakeServer) {
                        string("")
                        string("")
                    }
                }
            }
        }
        val client = SftpClient(fake.clientIn, fake.clientOut)
        val e = assertFailsWith<java.io.IOException> { client.upload(java.io.ByteArrayInputStream(ByteArray(10)), "/f") }
        assertEquals("not a regular file", e.message)
        assertTrue(!opened)
    }

    @Test(timeout = TIMEOUT)
    fun fileMadeMeanwhileKept() {
        /* Gone at the lstat, made by another before the open, which the exclusive open refuses. */
        var flags = 0
        var removed = false
        val fake = FakeServer { type, id, packet ->
            when (type) {
                1 -> FakeServer.packet(2) { writeInt(3) }
                3 -> {
                    val b = java.nio.ByteBuffer.wrap(packet, 5, packet.size - 5)
                    b.position(b.position() + 4 + b.getInt())
                    flags = b.getInt()
                    FakeServer.packet(101) { writeInt(id); writeInt(4); with(FakeServer) { string("Failure"); string("") } }
                }
                else -> FakeServer.packet(101) {
                    if (type == 13) removed = true
                    writeInt(id)
                    writeInt(if (type == 7) SftpException.NO_SUCH_FILE else 0)
                    with(FakeServer) {
                        string("")
                        string("")
                    }
                }
            }
        }
        val client = SftpClient(fake.clientIn, fake.clientOut)
        assertFailsWith<SftpException> { client.upload(java.io.ByteArrayInputStream(ByteArray(10)), "/f", false) }
        assertEquals(0x20, flags and 0x20)
        assertTrue(!removed)
    }

    @Test(timeout = TIMEOUT)
    fun longPathRefused() {
        val fake = FakeServer { type, id, _ ->
            when (type) {
                1 -> FakeServer.packet(2) { writeInt(3) }
                else -> FakeServer.packet(104) {
                    writeInt(id)
                    writeInt(1)
                    with(FakeServer) {
                        string("/" + "x".repeat(200_000))
                        string("")
                    }
                    writeInt(0)
                }
            }
        }
        val client = SftpClient(fake.clientIn, fake.clientOut)
        assertEquals("name too long", assertFailsWith<java.io.IOException> { client.realpath(".") }.message)
    }

    private companion object {
        const val TIMEOUT = 60_000L
    }
}
