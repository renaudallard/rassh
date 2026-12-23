package it.allard.rassh

import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.view.Choreographer
import it.allard.rassh.sftp.SftpClient
import it.allard.rassh.terminal.Terminal
import it.allard.rassh.terminal.TerminalClient
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * A program running on a pseudo-terminal, feeding a Terminal.
 * Public members are used from the main thread. The terminal is
 * locked while it is fed by the reader thread.
 */
class Session(
    val id: Int,
    val name: String,
    /**
     * The server the session reaches, null for the file browser and the
     * programs of the Keys screen, empty for local shells.
     */
    val server: String?,
    /** The ssh arguments naming the destination, for ssh -G, or null. */
    val target: List<String>?,
    path: String,
    argv: List<String>,
    env: List<String>,
    cwd: String,
    fds: IntArray,
    columns: Int,
    rows: Int,
    private val exitMessage: (Int) -> String,
    private val exited: (Session) -> Unit,
    pipes: Boolean = false,
) : TerminalClient {
    interface Listener {
        fun onUpdate()

        fun onTitleChanged()
    }

    val terminal = Terminal(columns, rows, this)
    /* A screen showing the session draws it when it takes it. */
    @Volatile
    var listener: Listener? = null
    var title = name
        private set
    /** When the session started, in milliseconds since the epoch. */
    val opened = System.currentTimeMillis()
    var isRunning = true
        private set

    /** Whether the app hung it up, at the user's request: a transfer cut then was stopped. */
    @Volatile
    var isClosed = false
        private set

    private val child: Child
    private val pty: ParcelFileDescriptor
    /* A channel, an interrupt ends a write waiting for room in it, see read(). */
    private val output: FileChannel

    /* Writes and resizes are serialized here, the terminal is closed once it ended. */
    private val writer = Executors.newSingleThreadExecutor()
    private val handler = Handler(Looper.getMainLooper())
    private val updatePending = AtomicBoolean()
    /* The last title the program set, shown by one post however many come. */
    @Volatile
    private var newTitle = ""
    private val titlePending = AtomicBoolean()
    private val pending = AtomicInteger()
    private val readerDone = CountDownLatch(1)

    /*
     * With pipes, the standard input and output of the program, the
     * terminal only showing its messages and taking what it asks for.
     */
    val dataInput: InputStream?
    val dataOutput: OutputStream?

    /**
     * The file browser speaking SFTP over the pipes, kept across its
     * screens. Only one starts it, the version exchange must happen once,
     * the others wait for sftpReady.
     */
    @Volatile
    var sftp: SftpClient? = null
    var sftpStarted = false
    val sftpReady = CountDownLatch(1)

    /* The end of the output, to tell why the program exited. */
    private val tail = ByteArray(TAIL_SIZE)
    private var tailLength = 0

    /*
     * The host, as named in known_hosts, whose key ssh refused as not the
     * one known, or null. With a jump host it may be that one.
     */
    var changedHostKey: String? = null
        private set

    /** The user was offered to replace the key, once is enough. */
    var hostKeyOffered = false

    init {
        var toProgram: Array<ParcelFileDescriptor>? = null
        var fromProgram: Array<ParcelFileDescriptor>? = null
        val r = try {
            var stdio = IntArray(0)
            if (pipes) {
                val to = ParcelFileDescriptor.createPipe().also { toProgram = it }
                val from = ParcelFileDescriptor.createPipe().also { fromProgram = it }
                stdio = intArrayOf(to[0].fd, from[1].fd)
            }
            Pty.start(path, cStrings(argv), cStrings(env), cwd, fds, stdio, rows, columns)
        } catch (e: IOException) {
            toProgram?.get(1)?.close()
            fromProgram?.get(0)?.close()
            throw e
        } finally {
            /* The program has its own copies. */
            toProgram?.get(0)?.close()
            fromProgram?.get(1)?.close()
        }
        dataOutput = toProgram?.let { ParcelFileDescriptor.AutoCloseOutputStream(it[1]) }
        dataInput = fromProgram?.let { ParcelFileDescriptor.AutoCloseInputStream(it[0]) }
        pty = ParcelFileDescriptor.adoptFd(r[0])
        child = Child(r[1])
        output = FileOutputStream(pty.fileDescriptor).channel
        thread(name = "session-$id-read") { read() }
        thread(name = "session-$id-wait") {
            val status = try {
                child.waitFor()
            } catch (_: IOException) {
                -1
            }
            /*
             * Let the reader take what the program wrote last, then end
             * any sequence it left unfinished before writing ours, after
             * a soft reset of the line drawing, attributes and modes it
             * may have left set, on the main screen. A process left with
             * the terminal open keeps the reader going.
             */
            readerDone.await(DRAIN_MILLIS, TimeUnit.MILLISECONDS)
            val message = SOFT_RESET + "\r\n" + exitMessage(status) + "\r\n"
            synchronized(terminal) {
                terminal.resetParser()
                terminal.leaveAltScreen()
                terminal.feed(message.toByteArray())
            }
            handler.post { finished(status) }
            /* Not before: close() signals the group while the terminal is held. */
            readerDone.await()
            /*
             * A program started in the background as the terminal went
             * misses its hangup: a shell's child still has the handler of
             * the shell until it runs the program. The agent of
             * withAgent() would stay for good, the keys in its pipes.
             */
            child.signalGroup(SIGHUP)
            try {
                child.reap()
            } catch (_: IOException) {
            }
        }
    }

    /*
     * A program that stops reading would let the replies to a flood of
     * terminal queries queue up until memory runs out, so writes are
     * dropped beyond MAX_PENDING queued bytes.
     */
    override fun write(data: ByteArray) {
        offer(data)
    }

    /** Queue data for the program, false when dropped as too much is waiting, see write(). */
    fun offer(data: ByteArray): Boolean {
        if (pending.addAndGet(data.size) > MAX_PENDING) {
            pending.addAndGet(-data.size)
            return false
        }
        val queued = submit {
            try {
                val left = ByteBuffer.wrap(data)
                while (left.hasRemaining()) output.write(left)
            } catch (_: IOException) {
            } finally {
                pending.addAndGet(-data.size)
            }
        }
        /* Refused once the reader has ended, the task then never runs. */
        if (!queued) pending.addAndGet(-data.size)
        return true
    }

    fun resize(columns: Int, rows: Int) {
        synchronized(terminal) {
            if (terminal.columns == columns && terminal.rows == rows) return
            terminal.resize(columns, rows)
        }
        submit {
            try {
                Pty.setWindowSize(pty.fd, rows, columns)
            } catch (_: IOException) {
            }
        }
        update()
    }

    /*
     * Hang up the program and what it started on the terminal. When it
     * still runs after a while, or something still holds the terminal,
     * its process group is killed, the program leading it as well:
     * ignoring the hangup, it would keep the reader thread and the
     * terminal open or, off the terminal, go on outside any session. A
     * job in a group of its own, from a shell with job control, is not
     * reached. The child is reaped only once the terminal is released,
     * its group id cannot be reused until then.
     */
    fun close() {
        isClosed = true
        if (isRunning) child.signal(SIGHUP)
        if (readerDone.count > 0L) child.signalGroup(SIGHUP)
        handler.postDelayed({
            if (isRunning || readerDone.count > 0L) child.signalGroup(SIGKILL)
        }, CLOSE_MILLIS)
    }

    override fun titleChanged(title: String) {
        newTitle = title
        if (titlePending.compareAndSet(false, true)) {
            handler.post {
                titlePending.set(false)
                this.title = newTitle.ifEmpty { name }
                listener?.onTitleChanged()
            }
        }
    }

    private fun read() {
        val input = FileInputStream(pty.fileDescriptor)
        val buf = ByteArray(BUFFER_SIZE)
        try {
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                synchronized(terminal) {
                    terminal.feed(buf, 0, n)
                    keepTail(buf, n)
                }
                update()
            }
        } catch (_: IOException) {
            /* EIO once the program and its children closed the terminal. */
        }
        readerDone.countDown()
        /*
         * A write of more than the terminal holds waits for a program to
         * read it, also once the last one left, as long as this end is
         * open: interrupted, or it would keep the session for ever.
         */
        writer.shutdownNow()
        writer.awaitTermination(Long.MAX_VALUE, TimeUnit.NANOSECONDS)
        try {
            output.close()
            pty.close()
        } catch (_: IOException) {
        }
    }

    /* False when the writer is shut down. */
    private fun submit(task: Runnable): Boolean =
        try {
            writer.execute(task)
            true
        } catch (_: RejectedExecutionException) {
            false
        }

    /* Once a frame, however many reads come before it, and not for a session nobody shows. */
    private fun update() {
        if (listener == null) return
        if (updatePending.compareAndSet(false, true)) {
            handler.post {
                Choreographer.getInstance().postFrameCallback {
                    updatePending.set(false)
                    listener?.onUpdate()
                }
            }
        }
    }

    /* Called with the terminal locked. */
    private fun keepTail(buf: ByteArray, n: Int) {
        val keep = minOf(n, TAIL_SIZE)
        val drop = maxOf(0, tailLength + keep - TAIL_SIZE)
        System.arraycopy(tail, drop, tail, 0, tailLength - drop)
        tailLength -= drop
        System.arraycopy(buf, n - keep, tail, tailLength, keep)
        tailLength += keep
    }

    private fun finished(status: Int) {
        isRunning = false
        /* ssh gave up and these are its last lines, not output that went by. */
        if (status == SSH_FAILED)
            changedHostKey = synchronized(terminal) { HOST_KEY_CHANGED.find(String(tail, 0, tailLength))?.groupValues?.get(1) }
        try {
            dataOutput?.close()
            dataInput?.close()
        } catch (_: IOException) {
        }
        listener?.onUpdate()
        exited(this)
    }

    companion object {
        private const val BUFFER_SIZE = 8192
        private const val TAIL_SIZE = 4096
        /*
         * What ssh writes last when it refuses a changed key, see
         * check_host_key() in sshconnect.c and verify_host_key_callback()
         * in sshconnect2.c. sftp follows with its own two lines, from
         * sigchld_handler() in sftp.c and get_msg_extended() in
         * sftp-client.c, and the ssh of each jump host, hung up then, may
         * with one from client_loop() in clientloop.c. A server printing
         * them all itself on a terminal is not taken for ssh: "Connection
         * to host closed." comes after what it prints.
         */
        private val HOST_KEY_CHANGED = Regex(
            """Host key for (\S+) has changed and you have requested strict checking\.\r*\n""" +
                """Host key verification failed\.\r*\n(?:\r?(?:Connection closed\.? *|Killed by signal \d+\.|""" +
                """client_loop: send disconnect: Broken pipe)\r*\n)*$""")
        private const val SSH_FAILED = 255
        private const val SOFT_RESET = "\u001b[!p"
        private const val MAX_PENDING = 1 shl 20
        private const val DRAIN_MILLIS = 500L
        private const val CLOSE_MILLIS = 2000L
        private const val SIGHUP = 1
        private const val SIGKILL = 9
    }
}
