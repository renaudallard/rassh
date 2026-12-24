package it.allard.rassh

import android.content.Context
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import it.allard.rassh.config.SshConfig
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

/** Where things live. $HOME is the app files directory. */
class Paths(context: Context) {
    val home: File = context.filesDir
    val sshDir = File(home, ".ssh")
    val config = File(sshDir, "config")
    /* $TMPDIR, private to the app, the agents of connections put their sockets there. */
    val tmp: File = context.cacheDir
    /* The start file of interactive shells, which find it in $ENV. */
    private val shellRc = File(home, ".mkshrc")
    private val assets = context.assets
    private val bin = File(home, "bin")
    private val lib = context.applicationInfo.nativeLibraryDir
    val ssh = program("ssh")
    val keygen = program("ssh-keygen")
    val agent = program("ssh-agent")
    val add = program("ssh-add")
    val scp = program("scp")
    val sftp = program("sftp")
    val env = listOf(
        "HOME=$home",
        "PATH=$bin:/system/bin",
        "TERM=xterm-256color",
        "LANG=C.UTF-8",
        "TMPDIR=$tmp",
        "ENV=$shellRc",
    )

    private fun program(name: String) = "$lib/lib$name.so"

    fun ensureSshDir() {
        if (!sshDir.isDirectory) sshDir.mkdirs()
        Os.chmod(sshDir.path, "700".toInt(8))
    }

    /*
     * ~/bin holds links named after the programs, ssh finds itself there
     * for ProxyJump, and so do scp, sftp and ProxyCommand lines. The
     * native library directory changes with each install.
     */
    fun linkPrograms() {
        if (!bin.isDirectory) bin.mkdirs()
        /*
         * Replaced by a rename, so that a running ssh always finds them.
         * Links already right stay: a full disk must not stop sessions.
         */
        for (name in PROGRAMS) {
            val link = File(bin, name)
            val current = try {
                Os.readlink(link.path)
            } catch (_: ErrnoException) {
                null
            }
            if (current == program(name)) continue
            val tmp = File(bin, "$name.tmp")
            tmp.delete()
            Os.symlink(program(name), tmp.path)
            Os.rename(tmp.path, link.path)
        }
    }

    /*
     * Write the start file of shells when there is none, not even a link:
     * once there it is the user's.
     */
    fun makeShellRc() {
        if (!isMissing(shellRc.toPath())) return
        try {
            writePrivate(shellRc, assets.open("mkshrc").use { it.readBytes() })
        } catch (_: IOException) {
            /* sh only has a plain prompt then: a full disk must not stop sessions. */
        }
    }

    /*
     * The text of file, empty when it is missing, for a file the app
     * writes back whole, see utf8().
     */
    @Throws(IOException::class)
    fun textOf(file: File): String = if (isThere(file)) utf8(bytesOf(file), file.name) else ""

    /*
     * Whether file, one of ~/.ssh, is there to read. After a chmod -R 600
     * in the local shell the folder lacks its x bit and every file in it
     * looks missing: its mode is put right first, or a save would replace
     * them and an export leave them out.
     */
    @Throws(IOException::class)
    fun isThere(file: File): Boolean {
        if (file.isFile) return true
        try {
            if (sshDir.isDirectory) ensureSshDir()
        } catch (_: ErrnoException) {
            /* What stays hidden is refused below. */
        }
        checkReachable(file)
        return file.isFile
    }

    /*
     * A file the app cannot look up is not a missing one. Nor is a link it
     * cannot follow, into a storage card removed or no longer allowed for
     * one: written, the link would become a file of its own, the one it
     * names left behind. One naming a file still to be made in a folder
     * there is taken, as ssh would make it, but not through another link,
     * which a write would replace instead. A file of a key does replace its
     * link, see destination(), but not one to a key the app cannot look up.
     */
    @Throws(IOException::class)
    private fun checkReachable(file: File) {
        val path = file.toPath()
        if (Files.exists(path)) return
        if (!Files.isSymbolicLink(path)) {
            if (isMissing(path)) return
            throw UnreachableException("no access to ${file.name}")
        }
        val target = linkTarget(file).toPath()
        if (!isMissing(target) || !Files.isDirectory(target.parent ?: return))
            throw UnreachableException("${file.name} is a link the app cannot follow")
    }

    /* Nothing has the name, not even a link, which is not said when the app has no access to its folder. */
    private fun isMissing(path: Path): Boolean = Files.notExists(path, LinkOption.NOFOLLOW_LINKS)

    /* The file a link names, followed once: a missing one has no canonical path. */
    private fun linkTarget(file: File): File =
        file.toPath().resolveSibling(Files.readSymbolicLink(file.toPath())).toFile()

    /* The config as shown, decoded leniently: textOf() is for one written back. */
    @Throws(IOException::class)
    fun readConfig(): SshConfig = SshConfig.parse(if (isThere(config)) bytesOf(config).toString(Charsets.UTF_8) else "")

    /* Replace a config or known_hosts with text, see checkText(). */
    @Throws(IOException::class)
    fun writeText(file: File, text: String) {
        checkText(file.name, text)
        writePrivate(file, text)
    }

    /*
     * Replace file with text, readable by the owner only. The data and
     * the rename reach the disk before returning, as callers may delete
     * the only other copy right after.
     */
    @Throws(IOException::class)
    fun writePrivate(file: File, text: String) {
        writePrivate(file, text.toByteArray())
    }

    /* Write what is cached of file, or of a directory, to the disk. */
    @Throws(IOException::class)
    fun sync(file: File) {
        try {
            val fd = Os.open(file.path, OsConstants.O_RDONLY, 0)
            try {
                Os.fsync(fd)
            } finally {
                Os.close(fd)
            }
        } catch (e: ErrnoException) {
            throw e.rethrowAsIOException()
        }
    }

    @Throws(IOException::class)
    fun writePrivate(file: File, data: ByteArray) = writeAll(listOf(file to data))

    /*
     * The file a write of file replaces: where it leads when it is a link,
     * made in the local shell for instance. But the link itself for a file
     * of a key: it may lead to that of another key, which an import writes
     * too, or removes. A known_hosts of another name is taken for one here,
     * knownHost() in HostKeys.kt gives it with its links followed.
     */
    private fun destination(file: File): File {
        if (Keys.isOfKey(file.name)) return File(file.parentFile?.canonicalFile, file.name)
        val missing = Files.isSymbolicLink(file.toPath()) && !Files.exists(file.toPath())
        return (if (missing) linkTarget(file) else file).canonicalFile
    }

    /*
     * Replace files, each with its data, as writePrivate() does, or none:
     * all are written beside those they replace, and only take their
     * places once first() is done too.
     */
    @Throws(IOException::class)
    fun writeAll(files: List<Pair<File, ByteArray>>, first: () -> Unit = {}) {
        /* By the file replaced, which two links may name: the last one stays, as if written in turn. */
        val written = linkedMapOf<File, File>()
        try {
            for ((file, data) in files) {
                checkReachable(file)
                val target = destination(file)
                /* A rename onto a folder only fails once first() is done, a link to one is left to the user. */
                if (target.isDirectory) throw IOException("${file.name} is a folder")
                val dir = target.parentFile ?: throw IOException("no directory for ${target.path}")
                /* Hidden, a key the user named x.tmp is not taken for one, see Keys.removeLeftovers(). */
                val tmp = File(dir, ".${target.name}.tmp")
                written[target] = tmp
                FileOutputStream(tmp).use {
                    it.write(data)
                    it.fd.sync()
                }
                Os.chmod(tmp.path, "600".toInt(8))
            }
            first()
            for ((target, tmp) in written)
                if (!tmp.renameTo(target)) throw IOException("rename ${tmp.path}")
            for (dir in written.keys.mapNotNull { it.parentFile }.distinct()) sync(dir)
        } catch (e: Exception) {
            /* A temporary file may hold a private key. */
            written.values.forEach { it.delete() }
            throw if (e is ErrnoException) e.rethrowAsIOException() else e
        }
    }

    companion object {
        private val PROGRAMS = listOf("ssh", "ssh-keygen", "ssh-agent", "ssh-add", "scp", "sftp")

        /*
         * The largest config or known_hosts read, its lines each made a
         * string: 8 MiB of short ones took all the memory of the app.
         */
        const val MAX_TEXT = 1 shl 20

        /* The largest other file of ~/.ssh read whole, a vault or a file to export, as an import takes at most. */
        const val MAX_FILE = 16 shl 20

        /* Refuse text for a config or known_hosts larger than the app reads back, see bytesOf(). */
        @Throws(IOException::class)
        fun checkText(name: String, text: String) {
            if (text.toByteArray().size > MAX_TEXT) throw IOException("$name is too large")
        }

        /*
         * The bytes of file, refused past max: one made huge in the local
         * shell would otherwise take all the memory, and end the app each
         * time it starts.
         */
        @Throws(IOException::class)
        fun bytesOf(file: File, max: Int = MAX_TEXT): ByteArray {
            val data = FileInputStream(file).use { it.readNBytes(max + 1) }
            if (data.size > max) throw IOException("${file.name} is too large")
            return data
        }

        /*
         * data as text, refused when it is not UTF-8: decoded leniently and
         * written back, lines the app never meant to change would.
         */
        @Throws(IOException::class)
        fun utf8(data: ByteArray, name: String): String = try {
            Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(data)).toString()
        } catch (_: CharacterCodingException) {
            throw NotUtf8Exception(name)
        }
    }

    /** A file the app cannot reach, see checkReachable(). */
    class UnreachableException(message: String) : IOException(message)

    class NotUtf8Exception(name: String) : IOException("$name is not in UTF-8")
}
