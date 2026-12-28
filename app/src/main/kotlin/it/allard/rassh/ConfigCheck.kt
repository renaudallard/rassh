package it.allard.rassh

import android.content.Context
import android.system.ErrnoException
import android.system.Os
import it.allard.rassh.config.SshConfig
import it.allard.rassh.config.lowerAscii
import java.io.File
import java.io.IOException

/*
 * A name no Host line lists, for the destinations of quick connect and
 * the blocks of patterns: .invalid never names a real host.
 */
private const val UNLISTED = "unlisted.invalid"

/* The names ssh must take config for, first ones first: those its Host lines list and one they do not. */
fun checkedNames(config: SshConfig, first: List<String>): List<String> =
    (first + config.names + UNLISTED).distinct()

/*
 * What to call every host ssh may take config for, with the name to give
 * ssh -G for it: checkedNames() as they are and the patterns, see
 * SshConfig.patterns.
 */
fun triedNames(config: SshConfig): List<Pair<String, String>> =
    checkedNames(config, emptyList()).map { it to it } + config.patterns

/* What to tell of a refusal from configRefusal(), message being the one for the config checked or here. */
fun Context.refusedMessage(refusal: Pair<String, String>, message: Int = R.string.config_refused): String {
    val name = if (refusal.first == UNLISTED) getString(R.string.config_unlisted) else refusal.first
    return getString(message, name, refusal.second)
}

/* use called with a file holding text, its own: a check left running by a recreated screen may still use another. */
@Throws(IOException::class)
private fun <T> withConfigFile(paths: Paths, text: String, use: (File) -> T): T {
    val file = File.createTempFile("config", ".check", paths.tmp)
    try {
        /* Deleted once ssh has read it, it need not reach the disk. */
        try {
            Os.chmod(file.path, "600".toInt(8))
        } catch (e: ErrnoException) {
            throw e.rethrowAsIOException()
        }
        file.writeBytes(text.toByteArray())
        return use(file)
    } finally {
        file.delete()
    }
}

/* The output of ssh -G for name with file as its config, and its exit status. */
@Throws(IOException::class)
private fun dump(paths: Paths, file: File, name: String): Pair<String, Int> {
    /* Not looking the name up: offline, a canonicalized name would fail the check. */
    val argv = listOf("ssh", "-G", "-F", file.path, "-o", "CanonicalizeHostname=no",
        "-o", "CanonicalizePermittedCNAMEs=none", name)
    val (out, status) = execute(paths.ssh, argv, paths.env, paths.home.path)
    return Pair(out.replace(file.path, "config"), status)
}

/* The same with text as the config. */
@Throws(IOException::class)
fun dumpConfig(paths: Paths, text: String, name: String): Pair<String, Int> =
    withConfigFile(paths, text) { dump(paths, it, name) }

/*
 * The first of names ssh refuses text as its configuration for, with
 * what it says, null when it takes it for all. One bad line makes ssh
 * refuse the whole file, every host would then fail, and HostName or
 * User expand % tokens. ssh reads the lines of every block, an option
 * it does not know passes only after an IgnoreUnknown line naming it
 * applied to the host: one host may take an option the others fail on.
 * A name refused in before, the config the change was made to, is not
 * the change's doing, unless among own, the names it adds or edits: a
 * line written in the local shell must not stop every other change.
 */
@Throws(IOException::class)
fun configRefusal(paths: Paths, text: String, names: List<String>, before: String,
    own: List<String>): Pair<String, String>? =
    withConfigFile(paths, text) { file ->
        names.firstNotNullOfOrNull { name ->
            val (out, status) = dump(paths, file, name)
            val refused = status != 0 && (name in own || dumpConfig(paths, before, name).second == 0)
            if (refused) Pair(name, out) else null
        }
    }

/*
 * The names ssh reaches the hosts of names by with text as its config:
 * their HostName, by which it reads the file again after a Match final
 * or canonicalization, and their ProxyJump hosts, whose own ssh reads it
 * for them. A block of one of those would change these hosts. Null when
 * a ProxyJump value may reach any name, see jumpNames(), or ssh refuses
 * text for one of names, which tells nothing of what it reaches.
 */
@Throws(IOException::class)
fun reachedNames(paths: Paths, text: String, names: List<String>): Set<String>? =
    withConfigFile(paths, text) { file ->
        names.flatMap { name ->
            val (out, status) = dump(paths, file, name)
            if (status != 0) return@withConfigFile null
            /* Lines end in line feeds only, see HostKeys.knownHost(). */
            out.split('\n').flatMap { line ->
                val (key, value) = line.trim().split(' ', limit = 2).takeIf { it.size == 2 }
                    ?: return@flatMap emptyList()
                when (key) {
                    "hostname" -> listOf(value)
                    "proxyjump" -> jumpNames(value) ?: return@withConfigFile null
                    else -> emptyList()
                }
            }
        }.filter { it.isNotEmpty() && it != "none" }.toSet()
    }

/*
 * The hosts jumpingThrough() finds, and the first ssh refuses the config
 * for, with what it says: where that one jumps is not known.
 */
class Jumping(val hosts: List<String>, val refusal: Pair<String, String>?)

/*
 * The other hosts of text, as their names and patterns are, and one no
 * Host line names, whose ProxyJump may go through the host name: renamed
 * or deleted, ssh would take name for a host name there, without its
 * block. Its words count as jumpNames() takes them, the shell splitting
 * the value ssh -G prints, as typed or lowercased: ssh matches Host
 * lines lowercased again in a final pass, which Match final or
 * CanonicalizeHostname bring. One the shell would expand counts too.
 * now is what name is called in text, not another host once renamed.
 */
@Throws(IOException::class)
fun jumpingThrough(paths: Paths, text: String, name: String, now: String = name): Jumping =
    withConfigFile(paths, text) { file ->
        var refusal: Pair<String, String>? = null
        val others = triedNames(SshConfig.parse(text)).filter { it.first != name && it.first != now }
        val hosts = others.filter { (other, given) ->
            val (out, status) = dump(paths, file, given)
            if (status != 0 && refusal == null) refusal = Pair(other, out)
            out.split('\n').any { line ->
                val (key, value) = line.trim().split(' ', limit = 2).takeIf { it.size == 2 } ?: return@any false
                key == "proxyjump" &&
                    jumpNames(value).let { words -> words == null || words.any { it == name || lowerAscii(it) == name } }
            }
        }.map { it.first }.distinct()
        Jumping(hosts, refusal)
    }

/* Hosts as jumpingThrough() gives them, for a message. */
fun Context.shownHosts(names: List<String>): String =
    names.joinToString(", ") { if (it == UNLISTED) getString(R.string.config_unlisted) else it }

private val JUMP_SEPARATORS = Regex("""[\s,;&|<>()`$@:/\[\]]+""")
private val BRACKETED = Regex("""\[([^\]]*)]""")
private const val EXPANDED = "$`~*?{}"

/*
 * The names a ProxyJump value may reach. ssh puts the hops in the
 * ProxyCommand it makes of them, which a shell runs, dropping quotes and
 * backslashes and splitting words, after parsing the last one itself, a
 * URI losing a trailing dot. So every word of it is taken, also a user,
 * a port or a scheme, and what is in brackets, an IPv6 address for one,
 * with and without a trailing dot: a block may be skipped for nothing,
 * none taken that ssh reads for a jump host but through % escapes or
 * tokens. Null when the shell would expand a word, brackets aside as
 * they hold IPv6 addresses, or ssh take one for an option: any name may
 * then be reached.
 */
private fun jumpNames(value: String): List<String>? {
    val words = value.filter { it !in "\"'\\" }
    val split = words.split(JUMP_SEPARATORS)
    if (words.any { it in EXPANDED } || split.any { it.startsWith("-") }) return null
    return (split + BRACKETED.findAll(words).map { it.groupValues[1] }).flatMap { listOf(it, it.removeSuffix(".")) }
}
