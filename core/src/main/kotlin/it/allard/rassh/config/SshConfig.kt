package it.allard.rassh.config

/** s in lower case as ssh lowercases keywords and host names, A to Z only, see lowercase() in misc.c. */
fun lowerAscii(s: String): String {
    if (s.none { it in 'A'..'Z' }) return s
    val c = s.toCharArray()
    for (i in c.indices) c[i] = lowerAscii(c[i])
    return String(c)
}

private fun lowerAscii(c: Char): Char = if (c in 'A'..'Z') c + ('a' - 'A') else c

/** Whether ssh takes a for b, comparing as strcasecmp() does in the C locale: A to Z only. */
fun equalsAscii(a: String?, b: String): Boolean {
    if (a == null || a.length != b.length) return false
    for (i in 0 until a.length)
        if (lowerAscii(a[i]) != lowerAscii(b[i])) return false
    return true
}

/* IdentityFile2 is an obsolete name ssh still reads as IdentityFile. */
private fun isIdentityFile(key: String?): Boolean = equalsAscii(key, "IdentityFile") || equalsAscii(key, "IdentityFile2")

/** A saved connection, stored as a Host block of ssh_config(5). */
data class Host(
    val name: String,
    val hostName: String = "",
    val user: String = "",
    val port: String = "",
    val identityFile: String = "",
    val localForwards: List<String> = emptyList(),
    val remoteForwards: List<String> = emptyList(),
    val dynamicForwards: List<String> = emptyList(),
    /** Any other line of the block, verbatim, without indentation unless ssh needs it, see SshConfig.trimOption(). */
    val other: List<String> = emptyList(),
) {
    companion object {
        /*
         * Whether ssh takes name as the host of a destination: it refuses a
         * leading - and these characters, see ssh_valid_hostname() in
         * readconf.c, a - would also make an option, and reads one with @
         * as user@host and one starting with ssh:// as a URI, before it
         * looks for the Host block.
         */
        fun isDestination(name: String): Boolean =
            name.isNotEmpty() && !name.startsWith("-") && !name.startsWith("ssh://") &&
                name.none { it.isWhitespace() || it.isISOControl() || it in "'`\"$\\;&<>|(){},*?[]@" }

        /**
         * A name usable as a single Host pattern without wildcards, and by
         * ssh as a destination. sftp and scp take the host out of [ ],
         * which a name thus cannot hold.
         */
        fun isValidName(name: String): Boolean = isDestination(name) && name.none { it in "!#=/" }

        /*
         * A HostName value: one word, without the characters ssh refuses
         * in a host name given on its command line, see ssh_valid_hostname()
         * in readconf.c, but * ? [ and ], which cannot start a command. ssh
         * takes one from the config as written, and %h hands it to the
         * shell of a ProxyCommand as it is.
         */
        fun isValidWord(value: String): Boolean =
            !value.startsWith("-") &&
                value.none { it.isWhitespace() || it.isISOControl() || it in "'`\"$\\;&<>|(){},#" }

        /** A ProxyJump value: hosts, users, ports and URIs, without what a shell or ssh -J reads otherwise. */
        fun isValidJump(value: String): Boolean =
            !value.startsWith("-") && value.none { it.isWhitespace() || it.isISOControl() || it in "'`\"$\\;&<>|(){}#*?~" }

        /*
         * A User value, without the characters ssh refuses in a user name
         * it expanded, see ssh_valid_ruser() in readconf.c, but those that
         * cannot start a command, * ? [ ] and a backslash: one taken from
         * the config as written is not checked, and %r hands it to the
         * shell of a ProxyCommand as it is. What ${NAME} gives ssh checks
         * itself. A Windows account such as CORP\jdoe, refused on ssh's
         * command line, can only be given here. Spaces are quoted when
         * saved.
         */
        fun isValidUser(value: String): Boolean {
            val literal = value.replace(ENVIRONMENT, "x")
            return !literal.startsWith("-") && " -" !in literal &&
                literal.none { it.isISOControl() || it in "'`\";&<>|(){}$" }
        }

        /* An environment variable as ssh expands it, see dollar_expand() and valid_env_name() in misc.c. */
        private val ENVIRONMENT = Regex("""\$\{[A-Za-z0-9_]+\}""")

        /** An option line that does not start a new block. */
        fun isValidOption(line: String): Boolean {
            val key = SshConfig.keyword(line)?.first ?: return true
            return !equalsAscii(key, "Host") && !equalsAscii(key, "Match")
        }

        /* A port number, leading zeros allowed as ssh reads it with strtonum(). */
        fun isValidPort(port: String): Boolean =
            port.isEmpty() || port.all { it in '0'..'9' } && port.trimStart('0').length <= 5 &&
                port.toInt() in 1..65535
    }
}

/**
 * A ssh_config file edited in place. Host blocks naming a single host
 * are exposed as Host entries, every other line is kept as is.
 */
class SshConfig private constructor(
    private var header: List<String>,
    private val blocks: MutableList<Block>,
    private val footer: List<String>,
) {
    /*
     * leading holds the comment lines right above the Host or Match line,
     * line that line as read, null for a block put() wrote.
     */
    private class Block(
        val leading: List<String>,
        val keyword: String,
        val value: String,
        val lines: List<String>,
        val line: String? = null,
    ) {
        /* The one host a Host line names, a comment after it allowed, or null. */
        val name: String? =
            if (!equalsAscii(keyword, "Host")) null
            else arguments(value)?.singleOrNull()?.takeIf { Host.isValidName(it) }

        val isHost: Boolean
            get() = name != null
    }

    /*
     * One entry per name, from its first block: ssh takes the first value
     * it finds, edits change that block and remove() takes them all.
     */
    val hosts: List<Host>
        get() = blocks.filter { it.isHost }.distinctBy { it.name }.map { toHost(it) }

    /** Every host name the Host lines list, alone or with others, patterns and negations left out. */
    val names: List<String>
        get() = blocks.filter { equalsAscii(it.keyword, "Host") }
            .flatMap { arguments(it.value).orEmpty() }.filter { Host.isValidName(it) }.distinct()

    /**
     * Every pattern the Host lines list, negations left out, each with
     * names it matches for ssh -G, which refuses wildcards. They become a
     * character no Host or Match line holds, so that other patterns match
     * the name by their wildcards only, and a * one or many of them, what
     * a ? matches or not. A pattern of names ssh never takes is left out.
     */
    val patterns: List<Pair<String, String>>
        get() {
            val fill = FILL.find { c -> blocks.none { it.value.contains(c, ignoreCase = true) } } ?: FILL.first()
            return blocks.filter { equalsAscii(it.keyword, "Host") }
                .flatMap { arguments(it.value).orEmpty() }
                .filter { !it.startsWith("!") && (it.contains('*') || it.contains('?')) }
                .flatMap { p -> listOf(1, 8).map { p to p.replace("*", "$fill".repeat(it)).replace('?', fill) } }
                .filter { (_, name) -> Host.isDestination(name) }.distinct()
        }

    fun find(name: String): Host? =
        blocks.find { it.name == name }?.let { toHost(it) }

    /**
     * Whether a Host line names name, alone or with others, in any case:
     * ssh matches Host patterns case-sensitively, but host names are not,
     * as in DNS, so Web and web cannot be two hosts. ssh takes the first
     * value it finds, a new block for name would change that host. The
     * blocks of except, the ones put() renames when renaming it, do not
     * count.
     */
    fun isUsed(name: String, except: String? = null): Boolean =
        blocks.any { b ->
            (except == null || b.name != except) && equalsAscii(b.keyword, "Host") &&
                arguments(b.value).orEmpty().any { it.equals(name, ignoreCase = true) }
        }

    /**
     * Replace the block named old by host, or add host when old is null.
     * New blocks go before wildcard Host and Match blocks so that their
     * options take precedence.
     */
    fun put(old: String?, host: Host) {
        val i = if (old == null) -1 else blocks.indexOfFirst { it.name == old }
        if (i >= 0) {
            /* The Host line stays as written while the name does, with its comment. */
            val line = if (host.name == old) blocks[i].line else renamed(blocks[i], host.name)
            blocks[i] = Block(blocks[i].leading, "Host", host.name, render(host), line)
            /* Later blocks of the old name are renamed too, as remove() takes them all. */
            if (host.name != old) {
                for (j in i + 1 until blocks.size) {
                    val b = blocks[j]
                    if (b.name == old) blocks[j] = Block(b.leading, b.keyword, host.name, b.lines, renamed(b, host.name))
                }
            }
        } else {
            val at = blocks.indexOfFirst { !it.isHost }.let { if (it < 0) blocks.size else it }
            headerApart(at)
            blocks.add(at, Block(emptyList(), "Host", host.name, render(host)))
        }
    }

    /*
     * A block added at k right below the header starts after a blank
     * line, a comment ending the header would be read back as its own.
     */
    private fun headerApart(k: Int) {
        if (k == 0 && header.lastOrNull()?.isBlank() == false) header = header + ""
    }

    /* The Host line of b naming name instead, what follows the old name, a comment, kept. */
    private fun renamed(b: Block, name: String): String {
        val line = b.line ?: return "${b.keyword} $name"
        val (keyword, value) = keyword(line) ?: return "${b.keyword} $name"
        val start = value.indexOfFirst { it != ' ' && it != '\t' }
        val rest = if (start < 0) "" else argument(value, start)?.let { value.substring(it.second) }.orEmpty()
        return line.takeWhile { it.isWhitespace() } + keyword + " " + name + rest
    }

    fun remove(name: String) {
        blocks.removeAll { it.name == name }
        if (footer.isNotEmpty() && blocks.isNotEmpty()) apart(blocks.lastIndex)
    }

    /*
     * End the block k with a blank line, which keeps it apart from the
     * next one, or the comments ending the file from it, see parse().
     */
    private fun apart(k: Int) {
        val b = blocks[k]
        if (b.lines.lastOrNull()?.isBlank() != true) blocks[k] = Block(b.leading, b.keyword, b.value, b.lines + "", b.line)
    }

    /**
     * Move the block of name, the one hosts lists, to position to of
     * hosts. ssh takes the first value it finds: the block only moves
     * past blocks of other single hosts, false is returned with nothing
     * changed when another block between could apply to it too, or when
     * it or one of them holds an IgnoreUnknown or Include line. ssh skips
     * an option it does not know only after an IgnoreUnknown line naming
     * it applied, the order of blocks then decides for the lines of the
     * others, read even where they do not apply. An included file may
     * hold one.
     */
    fun move(name: String, to: Int): Boolean {
        val firsts = blocks.indices.filter { blocks[it].isHost }.distinctBy { blocks[it].name }
        val i = firsts.find { blocks[it].name == name } ?: return true
        val j = firsts[to.coerceIn(firsts.indices)]
        val between = if (i < j) i + 1..j else j until i
        fun ordered(b: Block) = b.lines.any { line ->
            keyword(line)?.first.let { equalsAscii(it, "IgnoreUnknown") || equalsAscii(it, "Include") }
        }
        if (ordered(blocks[i]) ||
            between.any { k -> blocks[k].name.let { it == null || it.equals(name, ignoreCase = true) } || ordered(blocks[k]) })
            return false
        /* The last block may end without a blank line. */
        val last = blocks.last()
        blocks.add(j, blocks.removeAt(i))
        val k = blocks.lastIndexOf(last)
        if (k != blocks.lastIndex) apart(k)
        if (footer.isNotEmpty()) apart(blocks.lastIndex)
        return true
    }

    /**
     * Add the Host blocks of other whose names are not used here, as they
     * are written, like put() does. Its other lines and blocks are left
     * out, they could change the hosts already here, and so are the
     * blocks named in reached, the names ssh reaches these hosts by, in
     * any case as ssh lowercases them, and those holding an Include: ssh
     * reads the file it names for every host, its Match exec lines run.
     * Nor one whose values ssh puts in a Match exec command here hold what
     * the host editor refuses, a shell character for one, see expandable(),
     * or whose name, %n, and %h or %k without them, is not plain(). The
     * other blocks of its name are left out with it, the host would come in
     * cut short. Returns the names added.
     */
    fun addMissing(other: SshConfig, reached: Collection<String> = emptyList()): List<String> {
        val refused = other.blocks.filter { b ->
            b.name?.let { name ->
                !plain(name) || isUsed(name) || reached.any { it.equals(name, ignoreCase = true) } ||
                    b.lines.any { equalsAscii(keyword(it)?.first, "Include") || !expandable(it) }
            } == true
        }.map { it.name }.toSet()
        val added = other.blocks.filter { it.isHost && it.name !in refused }
        if (added.isEmpty()) return emptyList()
        val at = blocks.indexOfFirst { !it.isHost }.let { if (it < 0) blocks.size else it }
        headerApart(at)
        blocks.addAll(at, added)
        /* Apart from each other and from the blocks around them, as the comments ending the file. */
        for (k in maxOf(at - 1, 0) until at + added.size)
            if (k != blocks.lastIndex || footer.isNotEmpty()) apart(k)
        return added.mapNotNull { it.name }.distinct()
    }

    /*
     * Whether a line of an imported block may go into a %h, %r, %k or %j
     * of a Match exec or an Include here, as the HostName, User,
     * HostKeyAlias or ProxyJump it sets: what the host editor takes, and
     * plain(), with no bracket in a HostName or User, which have no use of
     * one. A ProxyJump hop keeps the slashes of an ssh:// URI, and its user
     * and host are no . or .. and start with no dash, all the hops being
     * %j. ssh takes the rest of a ProxyJump line past blanks and =
     * as it is, up to a # and without the blanks C takes as such ending it,
     * not its first word, see parse_jump() in readconf.c and rtrim() in
     * misc.c: a no-break space stays. It puts a User there as written: the
     * shell then expands a $ in it and takes a \ off, one starting it may
     * make an option, one ending it joins the word after, so what is left
     * must be plain too: .\. would be ..
     */
    private fun expandable(line: String): Boolean {
        val (key, value) = keyword(line) ?: return true
        val word = first(value)
        fun bare(s: String) = plain(s) && s.none { it == '[' || it == ']' }
        return when {
            equalsAscii(key, "HostName") -> Host.isValidWord(word) && bare(word)
            equalsAscii(key, "User") -> Host.isValidUser(word) && bare(word.replace("\\", "")) && '$' !in word &&
                !word.startsWith("\\") && !word.endsWith("\\")
            equalsAscii(key, "HostKeyAlias") -> Host.isValidWord(word) && plain(word)
            equalsAscii(key, "ProxyJump") -> {
                val raw = value.substringBefore('#').trimStart { it in WHITESPACE || it == '=' }.trimEnd { it in SPACE }
                Host.isValidJump(raw) && raw.split(',').all { hop ->
                    val s = if (hop.startsWith("ssh://")) hop.removePrefix("ssh://").removeSuffix("/") else hop
                    plain(s) && !OPTION.containsMatchIn(s) && !DOTS.containsMatchIn(s)
                }
            }
            else -> true
        }
    }

    /*
     * No blank, # or glob, which would change a Match exec command or the
     * files an Include names, ! and ^ making a bracket match any other
     * character, no ~ either, nor a slash or a . or .., which would reach
     * another file.
     */
    private fun plain(s: String) = s != "." && s != ".." && s.none { it.isWhitespace() || it in "/#*?!^~" }

    override fun toString(): String {
        val sb = StringBuilder()
        for (line in header) sb.append(line).append('\n')
        for (block in blocks) {
            for (line in block.leading) sb.append(line).append('\n')
            sb.append(block.line ?: "${block.keyword} ${block.value}").append('\n')
            for (line in block.lines) sb.append(line).append('\n')
        }
        for (line in footer) sb.append(line).append('\n')
        return sb.toString()
    }

    private fun toHost(block: Block): Host {
        var hostName: String? = null
        var user: String? = null
        var port: String? = null
        var identity: String? = null
        val local = mutableListOf<String>()
        val remote = mutableListOf<String>()
        val dynamic = mutableListOf<String>()
        val other = mutableListOf<String>()
        for (line in block.lines) {
            val (key, value) = keyword(line) ?: Pair("", "")
            when {
                equalsAscii(key, "HostName") && hostName == null -> hostName = first(value)
                equalsAscii(key, "User") && user == null -> user = first(value)
                equalsAscii(key, "Port") && port == null -> port = first(value)
                isIdentityFile(key) && identity == null -> identity = first(value)
                equalsAscii(key, "LocalForward") -> local.add(value)
                equalsAscii(key, "RemoteForward") -> remote.add(value)
                equalsAscii(key, "DynamicForward") -> dynamic.add(value)
                line.isNotBlank() -> other.add(trimOption(line))
            }
        }
        return Host(block.name.orEmpty(), hostName.orEmpty(), user.orEmpty(), port.orEmpty(),
            identity.orEmpty(), local, remote, dynamic, other)
    }

    private fun render(host: Host): List<String> {
        val lines = mutableListOf<String>()
        /* ssh takes one = after the keyword as a separator, a value starting with one needs another before it. */
        fun add(key: String, value: String) {
            if (value.isNotEmpty()) lines.add("$INDENT$key " + if (value.startsWith("=")) "= $value" else value)
        }
        add("HostName", quote(host.hostName))
        add("User", quote(host.user))
        add("Port", quote(host.port))
        add("IdentityFile", quote(host.identityFile))
        host.localForwards.forEach { add("LocalForward", it) }
        host.remoteForwards.forEach { add("RemoteForward", it) }
        host.dynamicForwards.forEach { add("DynamicForward", it) }
        /*
         * Indented as the others when ssh reads the line the same way, see
         * trimOption(), which leaves the blanks of a line that needs them.
         */
        for (line in host.other.map { trimOption(it) }.filter { it.isNotEmpty() })
            lines.add(if (line[0].isWhitespace() || keyword(INDENT + line) != keyword(line)) line else INDENT + line)
        lines.add("")
        return lines
    }

    companion object {
        private const val INDENT = "    "

        /* What may stand for a wildcard in a name, see patterns, the least used in host names first. */
        private const val FILL = "_+0123456789abcdefghijklmnopqrstuvwxyz"

        fun parse(text: String): SshConfig {
            val header = mutableListOf<String>()
            val blocks = mutableListOf<Block>()
            var leading = emptyList<String>()
            var keyword: String? = null
            var value = ""
            var first = ""
            var lines = mutableListOf<String>()
            val all = if (text.isEmpty()) emptyList() else text.removeSuffix("\n").split('\n')
            for (line in all) {
                val kv = keyword(line)
                if (kv != null && (equalsAscii(kv.first, "Host") || equalsAscii(kv.first, "Match"))) {
                    /*
                     * Comments right above a block describe it, not the one
                     * before, unless indented beyond its line, as the options
                     * of that one are. After a block, blank lines between
                     * them are taken too, from the first comment on: in the
                     * header, a comment so apart is about the whole file.
                     */
                    val above = if (keyword == null) header else lines
                    val comments = takeComments(above, line, keyword != null)
                    if (keyword != null) blocks.add(Block(leading, keyword, value, lines, first))
                    leading = comments
                    keyword = kv.first
                    value = kv.second
                    first = line
                    lines = mutableListOf()
                } else if (keyword == null) {
                    header.add(line)
                } else {
                    lines.add(line)
                }
            }
            /*
             * Comments ending the file, a blank line apart from the last
             * block, belong to no host. Right below its options, up to the
             * first blank line, they are options commented out.
             */
            var footer = emptyList<String>()
            if (keyword != null) {
                val comments = takeComments(lines, first, true)
                /* Blank lines after the last comment are no gap. */
                val gap = comments.subList(0, comments.indexOfLast { it.isNotBlank() } + 1).indexOfFirst { it.isBlank() }
                val cut = when {
                    lines.lastOrNull()?.isBlank() == true -> 0
                    gap >= 0 -> gap + 1
                    else -> comments.size
                }
                lines.addAll(comments.subList(0, cut))
                footer = comments.subList(cut, comments.size)
                blocks.add(Block(leading, keyword, value, lines, first))
            }
            return SshConfig(header, blocks, footer)
        }

        /*
         * Remove and return the comments ending above, not indented beyond
         * line, from the first one: blank lines may come between them when
         * apart is set.
         */
        private fun takeComments(above: MutableList<String>, line: String, apart: Boolean): List<String> {
            fun comment(l: String) = l.trim().startsWith("#") && line.startsWith(l.takeWhile { it.isWhitespace() })
            val run = above.takeLastWhile { apart && it.isBlank() || comment(it) }
            val start = run.indexOfFirst { it.isNotBlank() }
            val comments = if (start < 0) emptyList() else run.subList(start, run.size).toList()
            repeat(comments.size) { above.removeAt(above.size - 1) }
            return comments
        }

        /**
         * Rewrite the IdentityFile lines, and the CertificateFile ones with
         * certificates, naming a file of paths, given as written in the
         * file, to the path it maps to.
         */
        fun replaceIdentities(text: String, paths: Map<String, String>, certificates: Boolean = true): String {
            if (text.isEmpty()) return text
            val lines = text.removeSuffix("\n").split('\n').map { line ->
                val kv = keyword(line)
                val to = kv?.let { paths[first(it.second)] }
                if (kv == null || to == null || !isIdentityFile(kv.first) &&
                    !(certificates && equalsAscii(kv.first, "CertificateFile"))) {
                    line
                } else {
                    /* What follows the path, a comment for one, stays. */
                    val rest = argument(kv.second, 0)?.let { kv.second.substring(it.second) }.orEmpty()
                    line.takeWhile { it.isWhitespace() } + kv.first + " " + quote(to) + rest
                }
            }
            return lines.joinToString("\n") + if (text.endsWith("\n")) "\n" else ""
        }

        /**
         * line without the blanks around it, those ssh skips, unless it
         * would read it otherwise. ssh skips one empty word before the
         * keyword, the indentation or a leading "": an indented line
         * starting with "" is one ssh skips, which it would read once
         * trimmed.
         */
        fun trimOption(line: String): String {
            fun blank(c: Char) = c in WHITESPACE || c == '\u000c'
            val trimmed = line.trim(::blank)
            return if (keyword(trimmed) == keyword(line)) trimmed else line.trimEnd(::blank)
        }

        /**
         * The keyword of a line and its arguments, read like ssh does in
         * readconf.c, or null for a line ssh skips. "Host"*, =Match and
         * "" Host are blocks to ssh, they must be to the app as well.
         */
        fun keyword(line: String): Pair<String, String>? {
            val s = line.trimEnd { it in WHITESPACE || it == '\u000c' }
            if (s.isEmpty()) return null
            var t = strdelim(s) ?: return null
            if (t.first.isEmpty()) t = strdelim(t.second ?: return null) ?: return null
            val key = t.first
            if (key.isEmpty() || key[0] == '#') return null
            return Pair(key, t.second?.trimStart { it in WHITESPACE } ?: "")
        }

        /*
         * The first token of s and what follows, as strdelim() in misc.c
         * takes it, the rest null at the end of the line. A quote ends
         * the token at the next one, null when there is none. One '=' may
         * stand between the token and the rest.
         */
        private fun strdelim(s: String): Pair<String, String?>? {
            val i = s.indexOfFirst { it in WHITESPACE || it == '"' || it == '=' }
            if (i < 0) return Pair(s, null)
            if (s[i] == '"') {
                val end = s.indexOf('"', i + 1)
                if (end < 0) return null
                return Pair(s.substring(0, i) + s.substring(i + 1, end), skipSpace(s, end + 1))
            }
            var rest = skipSpace(s, i + 1)
            if (s[i] != '=' && rest.startsWith("=")) rest = skipSpace(rest, 1)
            return Pair(s.substring(0, i), rest)
        }

        private fun skipSpace(s: String, from: Int): String =
            s.substring(from).trimStart { it in WHITESPACE }

        private const val WHITESPACE = " \t\r\n"

        /* What isspace() takes in the C locale. */
        private const val SPACE = " \t\n\u000b\u000c\r"

        /* A user, host or port of a jump hop starting with a dash, see parse_user_host_port() in misc.c. */
        private val OPTION = Regex("""(^|[@\[:])-""")

        /* A user or host of a jump hop that is . or .. */
        private val DOTS = Regex("""(^|[@\[])\.\.?($|[@\]:])""")

        /**
         * The arguments of a line after its keyword, as argv_split() in
         * misc.c takes them: quotes, backslash escapes and a comment from
         * a # starting an argument. Null at an unmatched quote, which ssh
         * refuses.
         */
        fun arguments(s: String): List<String>? {
            val args = mutableListOf<String>()
            var i = 0
            while (true) {
                while (i < s.length && (s[i] == ' ' || s[i] == '\t')) i++
                if (i == s.length || s[i] == '#') return args
                val (arg, end) = argument(s, i) ?: return null
                args.add(arg)
                i = end
            }
        }

        /* The argument starting at s[from] and where it ends, null at an unmatched quote. */
        private fun argument(s: String, from: Int): Pair<String, Int>? {
            val arg = StringBuilder()
            var quote: Char? = null
            var i = from
            while (i < s.length) {
                val c = s[i]
                val next = s.getOrNull(i + 1)
                when {
                    c == '\\' && next != null && (next in "'\"\\" || quote == null && next == ' ') -> {
                        arg.append(next)
                        i++
                    }
                    quote == null && (c == ' ' || c == '\t') -> break
                    quote == null && (c == '"' || c == '\'') -> quote = c
                    quote != null && c == quote -> quote = null
                    else -> arg.append(c)
                }
                i++
            }
            return if (quote != null) null else Pair(arg.toString(), i)
        }

        /* The first argument, or the text as is when ssh would refuse it. */
        private fun first(s: String): String = arguments(s)?.let { it.firstOrNull().orEmpty() } ?: s

        /*
         * s written so that arguments() reads it back as one argument. A
         * leading = would be taken for the separator after the keyword.
         */
        private fun quote(s: String): String =
            if (!s.startsWith("=") && s.none { it.isWhitespace() || it in "\"'\\#" }) s
            else "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
    }
}
