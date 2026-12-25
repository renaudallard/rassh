package it.allard.rassh

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.text.format.Formatter
import android.view.ActionMode
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.WindowInsets
import android.webkit.MimeTypeMap
import android.widget.AbsListView
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.TextView
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import it.allard.rassh.sftp.path
import it.allard.rassh.sftp.SftpAttrs
import it.allard.rassh.sftp.SftpCancelledException
import it.allard.rassh.sftp.SftpClient
import it.allard.rassh.sftp.SftpEntry
import it.allard.rassh.sftp.shownName
import it.allard.rassh.sftp.SftpException
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.text.DateFormat
import java.util.Date
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * A file browser on a server, speaking SFTP to "ssh -s host sftp" through
 * the pipes of its session. ssh's messages and questions show in a small
 * terminal while connecting. Leaving the browser ends the session.
 */
class FilesActivity : Screen(), Session.Listener, SessionService.Listener {
    private val binding = ServiceBinding(this) { attach(it) }
    private lateinit var list: ListView
    private lateinit var pathView: TextView
    private lateinit var upView: TextView
    private lateinit var status: TextView
    private lateinit var terminal: TerminalView
    private val adapter by lazy { TwoLineAdapter(this) }
    private val worker = Executors.newSingleThreadExecutor()
    private var session: Session? = null
    /* Between onStart() and onStop(), see onStop(). */
    private var started = false
    /* The screen is going away, read by transfers, see transfer(). */
    @Volatile
    private var leaving = false
    /* The folder listed, and the entries shown of it. */
    private var listing: List<Listed> = emptyList()
    private var entries: List<SftpEntry> = emptyList()
    private val prefs by lazy { getSharedPreferences(PREFS, MODE_PRIVATE) }
    /* Whether a folder was listed, the status says connecting until then. */
    private var listed = false

    /* The directory shown and the one the server started in, absolute. */
    private var cwd: String? = null
    private var home: String? = null

    /* The remote file a download waits for its destination for. */
    private var downloading: String? = null

    /*
     * The remote files a download of several waits for its folder for.
     * Not saved with the screen, there may be too many: lost when the
     * process is, they are asked for again.
     */
    private var downloadingAll: List<String>? = null

    /* The directory an upload waits for its files for. */
    private var uploading: String? = null

    /* A picker result waiting for the connection, see onActivityResult(). */
    private var pendingResult: Pair<Int, Intent>? = null

    /* Whether a transfer cut short was offered, once a screen. */
    private var resumeOffered = false

    /* Whether the window is too low for more than a terminal, see TerminalLayout. */
    private var low = false

    /* The dialog of the transfer running, closed with the screen. */
    private var progressDialog: AlertDialog? = null

    /* The selection of entries, ended whenever the list changes. */
    private var selection: ActionMode? = null
    /* Back ends a selection first, as it would otherwise go up a folder or leave, see back(). */
    private val endOnBack = OnBackInvokedCallback { selection?.finish() }

    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)
        keepTheme(base)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        hideOverlays()
        setContentView(R.layout.activity_files)
        val root = findViewById<TerminalLayout>(R.id.root)
        root.padForInsets()
        root.onLow = {
            low = it
            makeRoom()
        }
        setActionBar(findViewById(R.id.toolbar))
        list = findViewById(R.id.files)
        pathView = findViewById(R.id.path)
        pathView.setOnClickListener { goTo() }
        upView = findViewById(R.id.up)
        upView.setOnClickListener {
            /* A second tap would go up twice. */
            switched()
            up()
        }
        status = findViewById(R.id.status)
        terminal = findViewById(R.id.terminal)
        /* "press Enter to close" once ssh is gone, as in the terminal screen. */
        terminal.onCloseRequest = {
            switched()
            finish()
        }
        terminal.savesSize = false
        list.adapter = adapter
        list.emptyView = status
        list.setOnItemClickListener { _, _, position, _ -> open(entries[position]) }
        /* A long press starts a selection, a tap then adds to it or takes from it. */
        list.choiceMode = ListView.CHOICE_MODE_MULTIPLE_MODAL
        list.setMultiChoiceModeListener(selecting)
        /*
         * Nor kept in the saved state: the positions are those of a
         * listing a recreated browser does not have, and a large one
         * would not fit.
         */
        list.isSaveEnabled = false
        cwd = savedInstanceState?.getString(STATE_PATH)
        home = savedInstanceState?.getString(STATE_HOME)
        downloading = savedInstanceState?.getString(STATE_DOWNLOAD)
        uploading = savedInstanceState?.getString(STATE_UPLOAD)
        onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT) { back() }
        binding.bind()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_PATH, cwd)
        outState.putString(STATE_HOME, home)
        outState.putString(STATE_DOWNLOAD, downloading)
        outState.putString(STATE_UPLOAD, uploading)
    }

    /*
     * Shown again but not always resumed, a dialog of another app may
     * still be over it. A screen above that shows the session keeps it.
     */
    override fun onStart() {
        super.onStart()
        started = true
        session?.let { if (it.listener == null) it.listener = this }
        terminal.invalidate()
    }

    /* The terminal screen may have taken the session on the way. */
    override fun onResume() {
        super.onResume()
        session?.let {
            it.listener = this
            terminal.refit()
            terminal.invalidate()
        }
    }

    /* Out of sight, the session is not listened to: what it prints would still be drawn. */
    override fun onStop() {
        started = false
        session?.let { if (it.listener === this) it.listener = null }
        super.onStop()
    }

    override fun onDestroy() {
        progressDialog?.dismiss()
        /* Not when the session was closed first, from the terminal screen, which ends this one. */
        if (session?.isClosed != true) leaving = true
        session?.let {
            if (it.listener === this) it.listener = null
            if (isFinishing) binding.service?.remove(it)
        }
        binding.service?.removeListener(this)
        binding.unbind()
        worker.shutdown()
        super.onDestroy()
    }

    private fun attach(service: SessionService) {
        service.addListener(this)
        val s = service.find(intent.getIntExtra(EXTRA_SESSION, -1), intent.getLongExtra(EXTRA_OPENED, -1))
        /* Only a session made for the browser has its pipes. */
        if (s == null || s.dataInput == null) {
            /* Android ended the app behind the picker, and nothing comes of what was chosen there. */
            if (pendingResult != null) toast(getString(R.string.session_gone))
            dropPending()
            finish()
            return
        }
        session = s
        if (started) s.listener = this
        terminal.session = s
        actionBar?.title = s.name
        /* ssh may have given up before this screen listened, sessionsChanged() then never came. */
        if (s.isRunning) connect(s) else sessionsChanged()
    }

    /* Start SFTP once ssh is through, it may first ask in the terminal. */
    private fun connect(s: Session) {
        val c = s.sftp
        if (c != null) {
            showTerminal(false)
            load(cwd ?: home ?: ".")
            takePending()
            offerResume()
            return
        }
        status.setText(R.string.files_connecting)
        showTerminal(true)
        val input = s.dataInput ?: return
        val output = s.dataOutput ?: return
        /* Kept by the session, whatever becomes of this screen. */
        val first = !s.sftpStarted
        s.sftpStarted = true
        run({
            val client = if (first) {
                try {
                    SftpClient(input, output).also { s.sftp = it }
                } finally {
                    s.sftpReady.countDown()
                }
            } else {
                s.sftpReady.await()
                s.sftp ?: throw IOException(getString(R.string.files_not_connected))
            }
            client.realpath(".")
        }, { e ->
            /*
             * Said where it stays, as a toast cuts the advice of a bad packet
             * length short, and so is a server refusing REALPATH, which left
             * the browser connecting with nothing to do.
             */
            failed(e)
            if (e !is SftpCancelledException) status.text = getString(R.string.files_failed, e.reason)
        }) { start ->
            if (client() == null) return@run
            home = start
            /* Uploads still go there when it cannot be listed, a drop folder for one. */
            val first = cwd == null
            if (first) enter(start)
            showTerminal(false)
            /* The server just said where it starts, not asked again. */
            load(cwd ?: start, canonical = first)
            takePending()
            offerResume()
        }
    }

    /* Kept by the session once ssh is gone, its pipes closed. */
    private fun client() = session?.takeIf { it.isRunning }?.sftp

    /* The saved host browsed, given to ssh as "-s host sftp" by MainActivity. */
    private fun host(): String? {
        val target = session?.target ?: return null
        val i = target.lastIndexOf("-s")
        return if (i >= 0) target.getOrNull(i + 1) else null
    }

    /* A transfer to this host cut short with an earlier connection, offered once connected again. */
    private fun offerResume() {
        if (resumeOffered) return
        resumeOffered = true
        val host = host() ?: return
        /* Not while another browser of the host goes on with it. */
        if (isResuming(host)) return
        val r = resumable(host) ?: return
        val message = when (r) {
            is Resumable.Download -> getString(R.string.resume_download, shownName(r.remote.substringAfterLast('/')))
            is Resumable.Upload -> getString(R.string.resume_upload, r.names.drop(r.index).joinToString(", ") { shownName(it) })
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.resume_title)
            .setMessage(message)
            .setPositiveButton(R.string.resume) { _, _ ->
                when (r) {
                    is Resumable.Download -> saveTo(r.remote, r.uri, r)
                    is Resumable.Upload -> resumeUpload(r)
                }
            }
            .setNegativeButton(R.string.discard) { _, _ ->
                /* The part downloaded goes, the provider may be slow. What an upload left on the server stays. */
                worker.execute { dropResumable(host, r) }
            }
            .setNeutralButton(R.string.later, null)
            .open()
    }

    private fun takePending() {
        val (code, data) = pendingResult ?: return
        pendingResult = null
        handleResult(code, data)
    }

    /* Not connected, or ssh gone: the empty file the picker made for a download goes, as when it fails. */
    private fun dropPending() {
        val (code, data) = pendingResult ?: return
        pendingResult = null
        val uri = data.data ?: return
        if (code != REQUEST_DOWNLOAD) return
        /* Past this screen, which may close before that is done. */
        val kept = keepAccess(listOf(uri), true)
        /* On the worker, as the provider may be slow, which shutdown() lets finish. */
        worker.execute {
            if (isEmptyDocument(uri)) deleteDocument(uri)
            if (kept) doneWith(listOf(uri), true)
        }
    }

    /*
     * In a low window the terminal takes the place of the rest, for ssh's
     * questions to be seen. Not once connected: shown from the menu then,
     * it is also hidden from there.
     */
    private fun makeRoom() {
        val alone = low && terminal.visibility == View.VISIBLE && client() == null
        val rest = if (alone) View.GONE else View.VISIBLE
        for (id in intArrayOf(R.id.toolbar, R.id.path, R.id.folder)) findViewById<View>(id).visibility = rest
    }

    /* Hidden, it takes the keyboard it may have opened for a password along. */
    private fun showTerminal(show: Boolean) {
        terminal.visibility = if (show) View.VISIBLE else View.GONE
        makeRoom()
        if (show) {
            terminal.refit()
            if (hasWindowFocus()) terminal.requestFocus()
        } else {
            window.insetsController?.hide(WindowInsets.Type.ime())
        }
    }

    /*
     * The terminal has the focus while shown, for the keys of a physical
     * keyboard. Taken only once the window has it, or Android opens the
     * keyboard on the screen along with the browser, as it still does on
     * the way back from another app.
     */
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) terminal.post { terminal.requestFocus() }
    }

    /* An entry listed, with the lines of its row. */
    private class Listed(val entry: SftpEntry, val label: String, val about: String) {
        /* Made once, sorting a large folder would otherwise lowercase each name many times. */
        val key = entry.name.lowercase()
    }

    /* A folder listed, and what is shown of it, arranged as asked for then. */
    private class Folder(val dir: String, val found: List<Listed>, val shown: List<Listed>, val hidden: Boolean, val sort: Int)

    /*
     * List path, on the worker. The rows are made there too, a large folder
     * would hold the screen. canonical when path is what REALPATH gave.
     */
    private fun listFolder(c: SftpClient, path: String, canonical: Boolean = false): Folder {
        val (dir, inDir) = if (canonical) Pair(path, c.list(path)) else c.listCanonical(path)
        /* Made for each listing, a format keeps the time zone it was made in. */
        val date = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
        val found = inDir.map { Listed(it, label(it), describe(it.attrs, date)) }
        val hidden = prefs.getBoolean(PREF_HIDDEN, false)
        val sort = prefs.getInt(PREF_SORT, SORT_NAME)
        return Folder(dir, found, arrange(found, hidden, sort), hidden, sort)
    }

    /* dir is the directory shown now, .. leads out of it unless it is the top. */
    private fun enter(dir: String) {
        cwd = dir
        pathView.text = shownName(dir)
        upView.visibility = if (dir == "/") View.GONE else View.VISIBLE
    }

    private fun show(folder: Folder) {
        /* ssh went while the rows were made, see sessionsChanged(). */
        if (client() == null) return
        listed = true
        enter(folder.dir)
        listing = folder.found
        display(folder.shown)
        /* Changed while listing, with nothing listed yet to arrange again then. */
        if (folder.hidden != prefs.getBoolean(PREF_HIDDEN, false) || folder.sort != prefs.getInt(PREF_SORT, SORT_NAME)) rearrange()
    }

    /*
     * up for the parent folder, entered even when it cannot be listed, Back
     * and .. must not get stuck below it.
     */
    private fun load(path: String, up: Boolean = false, canonical: Boolean = false) {
        val c = client() ?: return
        run({ listFolder(c, path, canonical) }, { e ->
            failed(e)
            /* The folder shows empty with the reason, the status would otherwise stay on connecting. */
            if (client() != null && (!listed || up)) {
                endSelection()
                enter(path)
                listing = emptyList()
                entries = emptyList()
                status.text = getString(R.string.files_failed, e.reason)
                adapter.items = emptyList()
            }
        }) { show(it) }
    }

    /*
     * Change what dir holds and list it again, in one task of the worker: a
     * folder opened meanwhile is listed after that, and stays. So does one
     * opened before, dir is only shown when it still is.
     */
    private fun change(dir: String, task: (SftpClient) -> Unit) {
        val c = client() ?: return
        run({
            task(c)
            listFolder(c, dir)
        }) { if (cwd == dir) show(it) }
    }

    /*
     * The entries to show, hidden ones left out unless asked for, as
     * sftp's ls does, folders first, by name, by size, largest first, or
     * by time, newest first. What the server does not tell comes last.
     */
    private fun arrange(found: List<Listed>, hidden: Boolean, sort: Int): List<Listed> {
        val byName = compareBy<Listed> { it.key }
        val order = when (sort) {
            SORT_SIZE -> compareByDescending<Listed> { if (it.entry.attrs.isDirectory) -1L else it.entry.attrs.size ?: -1L }
                .then(byName)
            SORT_TIME -> compareByDescending<Listed> { it.entry.attrs.mtime ?: Long.MIN_VALUE }.then(byName)
            else -> byName
        }
        return (if (hidden) found else found.filter { !it.entry.name.startsWith(".") })
            .sortedWith(compareBy<Listed> { !it.entry.attrs.isDirectory }.then(order))
    }

    /*
     * Arranged again on the worker, the listing may be large. Nothing
     * listed leaves the status as it is, connecting or why it failed. A
     * listing coming meanwhile was arranged as asked before, it is again.
     */
    private fun rearrange() {
        val found = listing
        if (found.isEmpty()) return
        val hidden = prefs.getBoolean(PREF_HIDDEN, false)
        val sort = prefs.getInt(PREF_SORT, SORT_NAME)
        run({ arrange(found, hidden, sort) }) { if (listing === found) display(it) else rearrange() }
    }

    private fun chooseSort() {
        val names = arrayOf(getString(R.string.sort_name), getString(R.string.sort_size), getString(R.string.sort_time))
        AlertDialog.Builder(this)
            .setTitle(R.string.sort_by)
            .setSingleChoiceItems(names, prefs.getInt(PREF_SORT, SORT_NAME)) { dialog, which ->
                dialog.dismiss()
                prefs.edit().putInt(PREF_SORT, which).apply()
                rearrange()
            }
            .open()
    }

    /* The rows go, the positions selected would be those of other entries. */
    private fun endSelection() {
        selection?.finish()
        list.clearChoices()
    }

    private val selecting = object : AbsListView.MultiChoiceModeListener {
        /* Select all checks each entry, the title and menu change once after. */
        private var checkingAll = false

        override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean {
            selection = mode
            /* Right above the entries, a tap beside the first one would lose the selection. */
            upView.isEnabled = false
            /* The latest callback of a priority comes first. */
            onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, endOnBack)
            menu.add(Menu.NONE, SELECT_DOWNLOAD, 0, R.string.download)
            menu.add(Menu.NONE, SELECT_RENAME, 0, R.string.rename)
            menu.add(Menu.NONE, SELECT_DELETE, 1, R.string.delete)
            menu.add(Menu.NONE, SELECT_ALL, 2, R.string.select_all)
            return true
        }

        override fun onPrepareActionMode(mode: ActionMode, menu: Menu): Boolean {
            menu.findItem(SELECT_RENAME)?.isVisible = list.checkedItemCount == 1
            return true
        }

        override fun onItemCheckedStateChanged(mode: ActionMode, position: Int, id: Long, checked: Boolean) {
            if (!checkingAll) showChecked(mode, false)
            /* The selection ends with its last entry. */
            if (list.checkedItemCount == 0) switched()
        }

        /* Its menu only changes around one, unless many changed at once. */
        private fun showChecked(mode: ActionMode, many: Boolean) {
            val n = list.checkedItemCount
            mode.title = resources.getQuantityString(R.plurals.selected, n, n)
            if (many || n <= 2) mode.invalidate()
        }

        override fun onActionItemClicked(mode: ActionMode, item: MenuItem): Boolean {
            if (list.isSecondPick()) return true
            if (item.itemId == SELECT_ALL) {
                checkingAll = true
                try {
                    for (i in 0 until adapter.count) list.setItemChecked(i, true)
                } finally {
                    checkingAll = false
                }
                showChecked(mode, true)
                return true
            }
            val checked = list.checkedItemPositions
            val picked = entries.filterIndexed { i, _ -> checked[i] }
            val dir = cwd
            mode.finish()
            switched()
            if (picked.isEmpty()) return true
            when (item.itemId) {
                SELECT_DOWNLOAD -> downloadAll(picked, dir ?: return true)
                SELECT_RENAME -> picked.singleOrNull()?.let { rename(it, dir ?: return true) }
                SELECT_DELETE -> deleteAll(picked, dir ?: return true)
            }
            return true
        }

        override fun onDestroyActionMode(mode: ActionMode) {
            onBackInvokedDispatcher.unregisterOnBackInvokedCallback(endOnBack)
            if (selection === mode) selection = null
            upView.isEnabled = true
        }
    }

    private fun display(shown: List<Listed>) {
        endSelection()
        entries = shown.map { it.entry }
        status.setText(if (shown.isEmpty() && listing.isNotEmpty()) R.string.files_only_hidden else R.string.files_empty)
        adapter.items = shown.map { Pair(it.label, it.about) }
        list.setSelection(0)
    }

    private fun label(e: SftpEntry): String = when {
        e.attrs.isDirectory -> shownName(e.name) + "/"
        e.attrs.isLink -> shownName(e.name) + "@"
        else -> shownName(e.name)
    }

    private fun describe(a: SftpAttrs, date: DateFormat): String {
        val parts = mutableListOf<String>()
        if (!a.isDirectory) a.size?.let { parts.add(Formatter.formatShortFileSize(this, it)) }
        a.mtime?.let { parts.add(date.format(Date(it * 1000))) }
        a.permissions?.let { parts.add(mode(it)) }
        return parts.joinToString("  ")
    }

    /*
     * A directory is entered, a link followed when it leads to one, else
     * the actions are offered. A link is looked up first, its target may
     * be a file to download. A dangling one is renamed or deleted from a
     * selection.
     */
    private fun open(e: SftpEntry) {
        val c = client() ?: return
        val dir = cwd ?: return
        val p = path(dir, e.name)
        /* A second tap would open what the folder shows there, or look the link up again. */
        switched()
        when {
            e.attrs.isDirectory -> load(p)
            /* Listed in the same task, see change(). */
            e.attrs.isLink -> run({
                val target = c.stat(p)
                Pair(target, if (target.isDirectory) listFolder(c, p) else null)
            }) { (target, folder) -> if (folder != null) show(folder) else actions(e, dir, target.isFile) }
            else -> actions(e, dir)
        }
    }

    /*
     * The entry is in dir, the directory listed when it was picked: the
     * listing may change before an action is confirmed.
     */
    private fun actions(e: SftpEntry, dir: String? = cwd, file: Boolean = e.attrs.isFile) {
        dir ?: return
        val items = mutableListOf<Pair<Int, () -> Unit>>()
        if (file) items.add(R.string.download to { download(e, dir) })
        items.add(R.string.rename to { rename(e, dir) })
        items.add(R.string.delete to { delete(e, dir) })
        AlertDialog.Builder(this)
            .setTitle(shownName(e.name))
            .setItems(items.map { getString(it.first) }.toTypedArray()) { _, which -> items[which].second() }
            .open()
    }

    private fun back() {
        if (cwd == null || cwd == home || cwd == "/" || session?.isRunning != true) finish() else up()
    }

    private fun up() {
        val dir = cwd ?: return
        /* Some servers end a folder with a slash, OpenSSH's on Windows a drive. */
        load(dir.trimEnd('/').substringBeforeLast('/').ifEmpty { "/" }, true)
    }

    private fun download(e: SftpEntry, dir: String) {
        client() ?: return
        downloading = path(dir, e.name)
        pick(
            Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType(mimeType(e.name))
                .putExtra(Intent.EXTRA_TITLE, shownName(e.name)),
            REQUEST_DOWNLOAD)
    }

    /*
     * One file goes as from its actions, and may be resumed. Several go
     * into a folder picked once, without a record to resume them: said
     * before, as the folders among them, which are skipped.
     */
    private fun downloadAll(picked: List<SftpEntry>, dir: String) {
        client() ?: return
        val one = picked.singleOrNull()
        if (one != null) {
            /*
             * At once, an answer of the server could come after another
             * download was asked for. What a link leads to, or a type left
             * out of the listing, is seen in saveTo().
             */
            val other = one.attrs.permissions != null && !one.attrs.isFile && !one.attrs.isLink
            if (other) toast(getString(R.string.not_a_file)) else download(one, dir)
            return
        }
        /* Not a plural: two entries or more come here, and Russian for one takes 21 as one. */
        AlertDialog.Builder(this)
            .setMessage(getString(R.string.download_many, picked.size))
            .setPositiveButton(R.string.choose_folder) { _, _ ->
                client() ?: return@setPositiveButton
                downloadingAll = picked.map { path(dir, it.name) }
                pick(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), REQUEST_DOWNLOAD_ALL)
            }
            .setNegativeButton(R.string.cancel, null)
            .open()
    }

    /*
     * The entries of a selection refused, one line each: the first ones
     * only, and how many more, a large selection must not keep them all.
     * Added to on the worker, read once it is done.
     */
    private class Refusals {
        val lines = mutableListOf<String>()
        var more = 0

        fun add(line: String) {
            if (lines.size < MAX_LISTED) lines.add(line) else more++
        }

        fun isEmpty(): Boolean = lines.isEmpty()
    }

    private fun listed(refused: Refusals): String {
        val more = refused.more
        return (refused.lines + if (more > 0) listOf(resources.getQuantityString(R.plurals.and_more, more, more))
            else emptyList()).joinToString("\n")
    }

    /* What the picker and the provider make of a file, from its extension. */
    private fun mimeType(name: String): String =
        MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase())
            ?: "application/octet-stream"

    private fun upload() {
        uploading = cwd ?: return
        pick(
            Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
                .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true),
            REQUEST_UPLOAD)
    }

    /*
     * A recreated browser gets the result of the picker before it is
     * connected again, it waits for SFTP then.
     */
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK || data == null || !onlyDocuments(data)) {
            if (requestCode == REQUEST_DOWNLOAD) downloading = null
            if (requestCode == REQUEST_DOWNLOAD_ALL) downloadingAll = null
            return
        }
        if (client() != null) {
            handleResult(requestCode, data)
        } else {
            pendingResult = Pair(requestCode, data)
            if (session?.isRunning == false) dropPending()
        }
    }

    private fun handleResult(requestCode: Int, data: Intent) {
        when (requestCode) {
            REQUEST_DOWNLOAD -> {
                val remote = downloading ?: return
                val uri = data.data ?: return
                downloading = null
                saveTo(remote, uri)
            }
            REQUEST_DOWNLOAD_ALL -> {
                val remotes = downloadingAll ?: return toast(getString(R.string.select_again))
                val tree = data.data ?: return
                downloadingAll = null
                saveAll(remotes, tree)
            }
            REQUEST_UPLOAD -> {
                val dir = uploading ?: return
                uploading = null
                val clip = data.clipData
                val uris = if (clip != null) (0 until clip.itemCount).map { clip.getItemAt(it).uri }
                    else listOfNotNull(data.data)
                if (uris.isNotEmpty()) confirmUpload(uris, dir)
            }
        }
    }

    /* Download remote into uri, or go on with resumed, a download cut short there. */
    private fun saveTo(remote: String, uri: Uri, resumed: Resumable.Download? = null) {
        val c = client() ?: return
        val host = host()
        if (!startResuming(host, resumed)) return
        val name = shownName(remote.substringAfterLast('/'))
        /* Kept past this screen, it may be resumed after connecting again. */
        val kept = host != null && keepAccess(listOf(uri), true)
        transfer(getString(R.string.downloading, name), { progress, stopped, sized ->
            /* Truncated only once the remote file opened, and only known so once that open returned. */
            var opened = false
            var started: Resumable.Download? = null
            var append: Pair<OutputStream, Long>? = null
            try {
                /* Changed on the phone since, it may be another file now: left alone, as deletePartial() does. */
                if (resumed != null && resumed.length >= 0 && wholeFile(uri) != Pair(resumed.length, resumed.modified))
                    throw IOException(getString(R.string.resume_changed))
                val attrs = c.stat(remote)
                /* What a link leads to is only known here, a folder for one. */
                if (attrs.permissions != null && !attrs.isFile) throw IOException(getString(R.string.not_a_file))
                sized(attrs.size ?: -1)
                started = Resumable.Download(remote, uri, attrs.size ?: -1, attrs.mtime)
                /* Changed on the server since, it is another file: downloaded again. */
                if (resumed != null && attrs.size == resumed.size && attrs.mtime == resumed.mtime)
                    append = openAppend(resumed)
                c.download(remote, {
                    /* Only once it writes, a download failing before leaves the file and its record as they were. */
                    forgetDownloadsInto(uri, resumed)
                    (append?.first ?: openDocument(uri, "wt").createOutputStream()).also { opened = true }
                }, append?.second ?: 0, progress)
                /* Forgotten while still claimed: a host edited meanwhile would drop the record and the file. */
                ended(host, resumed)
            } catch (e: Exception) {
                if (!isFileError(e)) throw e
                if (!opened) append?.first?.close()
                val cut = host != null && kept && c.isBroken && !stopped()
                if (cut && opened) {
                    /* Cut with the connection, what came is kept to go on from. */
                    keepResumable(host, withFile(started ?: throw e))
                } else if (!cut || resumed == null) {
                    /* Not to leave a partial or empty file behind. Cut again before going on, it stays as it was. */
                    if (opened || resumed == null && isEmptyDocument(uri)) deleteDocument(uri)
                    else if (resumed != null) deletePartial(resumed)
                    ended(host, resumed)
                } else if (isOrphaned(host, resumed)) {
                    /* Unless another browser of the host kept its own in its place meanwhile. */
                    deletePartial(resumed)
                }
                throw e
            } finally {
                /* Let go once forgotten or kept for later, see doneWith(). */
                if (kept) doneWith(listOf(uri), true)
                if (host != null && resumed != null) unclaimResumable(host)
            }
        }) { toast(getString(R.string.downloaded, name)) }
    }

    /*
     * Download remotes into the folder tree, each in a new file the
     * provider names, after the next free name. What is not a regular
     * file, a folder for one, is skipped, what the server refuses, a file
     * gone or unreadable, is said at the end. A failure removes the file
     * it was writing, those done before stay, and what was saved is said
     * as well when stopped or cut. The right to the folder is kept while
     * it runs, Android takes it back once the screen is gone.
     */
    private fun saveAll(remotes: List<String>, tree: Uri) {
        val c = client() ?: return
        val kept = keepAccess(listOf(tree), true)
        var saved = 0
        var skipped = 0
        val refused = Refusals()
        /* Why it ended before the last file, null when done or stopped. */
        var failure: String? = null
        transfer(getString(R.string.downloading_files), { progress, stopped, sized ->
            try {
                val folder = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
                for (remote in remotes) {
                    /* An empty file is copied without a progress call, which is where a stop is seen otherwise. */
                    if (stopped()) break
                    val name = shownName(remote.substringAfterLast('/'))
                    try {
                        val attrs = c.stat(remote)
                        if (!attrs.isFile) {
                            skipped++
                            continue
                        }
                        sized(attrs.size ?: -1)
                        val doc = createDocument(folder, mimeType(name), name)
                            ?: throw IOException(getString(R.string.error_cannot_open))
                        try {
                            c.download(remote, { openDocument(doc, "wt").createOutputStream() }, 0, progress)
                        } catch (e: Exception) {
                            if (!isFileError(e)) throw e
                            deleteDocument(doc)
                            throw e
                        }
                        saved++
                    } catch (e: SftpException) {
                        refused.add(name + ": " + e.reason)
                    }
                }
            } catch (e: Exception) {
                /* Stopped, or the connection or the folder failed. */
                if (!isFileError(e)) throw e
                if (e !is SftpCancelledException) failure = e.reason
            } finally {
                if (kept) doneWith(listOf(tree), true)
            }
        }) {
            var said = resources.getQuantityString(R.plurals.downloaded_many, saved, saved)
            if (skipped > 0) said = resources.getQuantityString(R.plurals.skipped, skipped, said, skipped)
            val more = listOfNotNull(
                if (refused.isEmpty()) null else getString(R.string.not_downloaded, listed(refused)),
                failure?.let { getString(R.string.files_failed, it) })
            if (more.isEmpty()) toast(said) else sayInFull((listOf(said) + more).joinToString("\n\n"))
        }
    }

    /*
     * d with the size and time of its file on the phone, to tell when it
     * is resumed whether another app changed the file since.
     */
    private fun withFile(d: Resumable.Download): Resumable.Download {
        val file = wholeFile(d.uri)
        return Resumable.Download(d.remote, d.uri, d.size, d.mtime, file?.first ?: -1, file?.second ?: 0)
    }

    /*
     * The file on the phone d was cut into opened to append to, with its
     * size, when it is a whole regular file of at most the size of the
     * remote one, left as it was when cut. What a pipe holds, or a
     * provider that cannot append would write to, is not known: null
     * then, the download starts again.
     */
    private fun openAppend(d: Resumable.Download): Pair<OutputStream, Long>? {
        if (d.length < 1 || d.length > d.size) return null
        val afd = try {
            openDocument(d.uri, "wa")
        } catch (e: Exception) {
            if (!isFileError(e)) throw e
            return null
        }
        /* At its end, a provider may not open it to append as asked, writing from its start. */
        val end = try {
            if (wholeFile(afd) == Pair(d.length, d.modified)) Os.lseek(afd.fileDescriptor, 0, OsConstants.SEEK_END) else -1L
        } catch (_: ErrnoException) {
            -1L
        }
        if (end != d.length) {
            afd.close()
            return null
        }
        return Pair(afd.createOutputStream(), d.length)
    }

    /*
     * Whether resumed, if any, may go on: once, as two browsers of the host
     * may have offered it, and while kept, as another may have dropped it
     * since, a download into its file for one.
     */
    private fun startResuming(host: String?, resumed: Resumable?): Boolean {
        if (host == null || resumed == null) return true
        if (claimResumable(host, resumed)) return true
        toast(getString(if (isResuming(host)) R.string.resume_elsewhere else R.string.resume_gone))
        return false
    }

    /*
     * Whether the file at uri starts with the bytes r, an upload cut
     * short, had read of it: they are hashed again, the file is read up
     * to there twice. A file changed but for its size and time is not
     * taken for the start of what the server has. progress shows the
     * bytes hashed and may stop it, as during a transfer.
     */
    private fun samePrefix(uri: Uri, r: Resumable.Upload, progress: (Long) -> Boolean): Boolean {
        val input = Hashing(openDocument(uri, "r").createInputStream())
        input.use {
            val buf = ByteArray(BUFFER_SIZE)
            while (it.count < r.sent) {
                if (it.read(buf, 0, minOf(buf.size.toLong(), r.sent - it.count).toInt()) < 0) return false
                if (!progress(it.count)) throw SftpCancelledException()
            }
        }
        return input.hex() == r.sha256
    }

    /* input, with the SHA-256 and the count of the bytes read from it, the start of it as nothing skips. */
    private class Hashing(input: InputStream) : FilterInputStream(input) {
        private val digest = MessageDigest.getInstance("SHA-256")
        var count = 0L
            private set

        override fun read(): Int {
            val c = super.read()
            if (c >= 0) {
                digest.update(c.toByte())
                count++
            }
            return c
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = super.read(b, off, len)
            if (n > 0) {
                digest.update(b, off, n)
                count += n
            }
            return n
        }

        fun hex(): String = digest.digest().joinToString("") { "%02x".format(it) }
    }

    /* A transfer done, stopped, or failed for good: the one it resumed is forgotten. */
    private fun ended(host: String?, resumed: Resumable?) {
        if (host != null && resumed != null) forgetResumable(host, resumed)
    }

    /* Names of the device files, made safe to use on the server. */
    private fun remoteName(uri: Uri): String {
        val name = documentColumn(uri, OpenableColumns.DISPLAY_NAME)
        /*
         * Controls as well, a NUL for one, on which sftp-server ends the
         * connection, and what breaks or reorders a line, the names are shown
         * one per line before the upload: one could hide or disguise another.
         */
        val safe = name?.map { if (it == '/' || it.isISOControl() || it in UNSHOWN) '_' else it }
            ?.joinToString("")?.trim()
        /* Over 255 bytes most file systems refuse it, and a long one makes a request sftp-server refuses. */
        return if (safe.isNullOrEmpty() || safe == "." || safe == ".." || safe.toByteArray().size > 255) "upload" else safe
    }

    /*
     * The names are shown before anything is sent, those that exist on
     * the server too: a provider may give another name than the one the
     * picker showed, that of a file a shell reads at login for one. The
     * server says what exists in dir, the listing shown may be another one.
     */
    private fun confirmUpload(uris: List<Uri>, dir: String) {
        val c = client() ?: return
        /* The names come from the providers, which may be slow, on the worker too. */
        run({
            val names = uris.map { remoteName(it) }
            /* They would replace each other without a word. */
            if (names.toSet().size != names.size) null else Pair(names, c.existing(dir, names))
        }) { found ->
            val (names, existing) = found ?: return@run toast(getString(R.string.upload_same_name))
            val shown = { list: List<String> -> list.joinToString("\n") { shownName(it) } }
            AlertDialog.Builder(this)
                .setTitle(R.string.upload)
                .setMessage(getString(R.string.upload_names, shownName(dir), shown(names)) +
                    if (existing.isEmpty()) "" else "\n\n" + getString(R.string.replace_named, shown(existing)))
                .setPositiveButton(if (existing.isEmpty()) R.string.upload else R.string.replace) { _, _ ->
                    uploadAll(uris, names, dir, existing.toSet())
                }
                .setNegativeButton(R.string.cancel, null)
                .open()
        }
    }

    /*
     * The file cut short may be another one now, which the upload would
     * start over, and the files after it may have come to exist since:
     * asked about as for a new upload. Not the one it was to replace.
     */
    private fun resumeUpload(r: Resumable.Upload) {
        val c = client() ?: return
        run({
            val cut = r.names.getOrNull(r.index)
            /* Without the length, cut before the first write or not from a regular file, only what was sent. */
            val known = if (r.length < 0) r.sent else minOf(r.length, r.sent)
            /* The file cut short and those after it. */
            val there = c.existing(r.dir, r.names.drop(r.index))
            Pair(there, there.any { name ->
                name != cut ||
                    c.sizeOf(path(r.dir, name))?.let { it == r.replaced || SftpClient.mayHold(it, known) } != true
            })
        }) { (there, clash) ->
            /* Only the file cut short is replaced, and only if seen there, unless agreed to. */
            val replace = if (clash) r.names.toSet() else there.toSet()
            replacing(clash) { uploadAll(r.uris, r.names, r.dir, replace, r) }
        }
    }

    /* Call go, once the user agreed to replace the files when some exist. */
    private fun replacing(clash: Boolean, go: () -> Unit) {
        if (!clash) return go()
        AlertDialog.Builder(this)
            .setMessage(R.string.replace_files)
            .setPositiveButton(R.string.replace) { _, _ -> go() }
            .setNegativeButton(R.string.cancel, null)
            .open()
    }

    /*
     * Upload uris as names into dir, replacing only those in replace, or go
     * on with resumed, an upload cut short there. Its file is sent as a new
     * one when it is not among them.
     */
    private fun uploadAll(uris: List<Uri>, names: List<String>, dir: String, replace: Set<String>,
        resumed: Resumable.Upload? = null) {
        val c = client() ?: return
        val host = host()
        if (!startResuming(host, resumed)) return
        val from = resumed?.index ?: 0
        /* Kept past this screen, it may be resumed after connecting again. */
        val kept = host != null && keepAccess(uris, false)
        transfer(getString(R.string.uploading, names.drop(from).joinToString(", ")), { progress, stopped, sized ->
            var index = from
            /* The file at index once the server opened it, to go on with if it is the same then. */
            var length = -1L
            var modified = 0L
            var hashing: Hashing? = null
            /* Whether the file at index is the one resumed, checked. */
            var verified = false
            /* Where it started, -1 before the upload chose, the server file untouched then. */
            var start = -1L
            /* The size of the file it replaces, -1 for none. */
            var replaced = -1L
            try {
                while (index < uris.size) {
                    val path = path(dir, names[index])
                    length = -1
                    verified = false
                    start = -1
                    /* Not those of the file before, should the connection end with the request. */
                    hashing = null
                    replaced = -1
                    if (names[index] in replace) replaced = c.sizeOf(path) ?: -1
                    val afd = openDocument(uris[index], "r")
                    /* The stream closes afd, whatever fails. */
                    Hashing(afd.createInputStream()).also { hashing = it }.use { input ->
                        val file = wholeFile(afd)
                        sized(file?.first ?: -1)
                        /* The same file as when cut short, its size and time first, then what it starts with. */
                        val same = resumed != null && index == resumed.index && names[index] in replace &&
                            file != null && file.first == resumed.length && file.second == resumed.modified &&
                            samePrefix(uris[index], resumed, progress)
                        verified = same
                        /*
                         * Called first before the server opens the file, with 0
                         * after it if all of it is sent after all, then after
                         * each write.
                         */
                        var calls = 0
                        val counted = { bytes: Long ->
                            if (++calls == 1 || bytes == 0L) start = bytes
                            if (calls == 2 && file != null) {
                                length = file.first
                                modified = file.second
                            }
                            progress(bytes)
                        }
                        if (resumed != null && file != null && same)
                            c.resumeUpload(input, file.first, resumed.sent, resumed.replaced, path, counted)
                        else
                            c.upload(input, path, names[index] in replace, counted)
                    }
                    index++
                }
                /* Forgotten while still claimed, see saveTo(). */
                ended(host, resumed)
            } catch (e: Exception) {
                if (!isFileError(e)) throw e
                if (host != null && kept && c.isBroken && !stopped()) {
                    /*
                     * Cut again before the server file was touched, or
                     * before reading past what was checked, as it starts
                     * below what the server has: the record it resumed
                     * still stands, the server holds no more. Not once
                     * started over from 0, the server then holds what was
                     * sent since.
                     */
                    val h = hashing
                    if (resumed != null && index == resumed.index &&
                        (start == -1L || verified && start != 0L && h != null && h.count < resumed.sent))
                        keepResumable(host, resumed)
                    else
                        /* Gone on with, the file there was the upload's own already. */
                        keepResumable(host, Resumable.Upload(dir, uris, names, index, length, modified,
                            h?.count ?: 0, h?.hex() ?: "", if (resumed != null && start > 0) resumed.replaced else replaced))
                } else
                    ended(host, resumed)
                throw e
            } finally {
                if (kept) doneWith(uris, false)
                if (host != null && resumed != null) unclaimResumable(host)
                /* Some files may be there even when a later one failed. */
                runOnUiThread { if (!isDestroyed) load(dir) }
            }
        }) {}
    }

    /* Dialogs take the client once confirmed, ssh may have exited meanwhile. */
    private fun rename(e: SftpEntry, dir: String) {
        client() ?: return
        val shown = shownName(e.name)
        val field = pathField(shown)
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.rename)
            .setView(dialogLayout(field))
            .setPositiveButton(R.string.rename, null)
            .setNegativeButton(R.string.cancel, null)
            .open()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            /* Unchanged as shown, before trimming: a name that is not UTF-8 would get U+FFFD for good. */
            if (field.text.toString() == shown) {
                dialog.dismiss()
                return@setOnClickListener
            }
            val to = field.text.toString().trim()
            if (to.isEmpty() || '/' in to || to == "." || to == "..") {
                field.error = getString(R.string.error_file_name)
                return@setOnClickListener
            }
            dialog.dismiss()
            change(dir) { c ->
                /*
                 * Some servers replace what has the name, sftp-server
                 * refuses. A server ignoring case finds the entry itself
                 * under a name changed in case only.
                 */
                if (!to.equals(e.name, true) && c.existing(dir, listOf(to)).isNotEmpty())
                    throw IOException(getString(R.string.exists_already, to))
                c.rename(path(dir, e.name), path(dir, to))
            }
        }
    }

    /* One at a time, what the server refuses is said once all were tried. */
    private fun deleteAll(picked: List<SftpEntry>, dir: String) {
        if (picked.size < 2) return picked.forEach { delete(it, dir) }
        client() ?: return
        AlertDialog.Builder(this)
            .setMessage(resources.getQuantityString(R.plurals.delete_many, picked.size, picked.size))
            .setPositiveButton(R.string.delete) { _, _ ->
                val c = client() ?: return@setPositiveButton
                val refused = Refusals()
                /* As a transfer: a round trip or three each, which may take long and should be seen and stopped. */
                transfer(getString(R.string.deleting), { progress, _, sized ->
                    sized(picked.size.toLong())
                    for ((i, e) in picked.withIndex()) {
                        if (!progress(i.toLong())) break
                        try {
                            remove(c, e, dir)
                        } catch (x: SftpException) {
                            refused.add(shownName(e.name) + ": " + x.reason)
                        }
                    }
                }, true) {
                    if (cwd == dir) load(dir)
                    if (!refused.isEmpty()) sayInFull(getString(R.string.not_deleted, listed(refused)))
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .open()
    }

    private fun delete(e: SftpEntry, dir: String) {
        client() ?: return
        AlertDialog.Builder(this)
            .setMessage(getString(if (e.attrs.isDirectory) R.string.delete_folder else R.string.delete_file,
                shownName(e.name)))
            .setPositiveButton(R.string.delete) { _, _ -> change(dir) { remove(it, e, dir) } }
            .setNegativeButton(R.string.cancel, null)
            .open()
    }

    /* A folder typed in, from the one shown, ~ being the one the server started in. */
    private fun goTo() {
        client() ?: return
        val dir = cwd ?: return
        val shown = shownName(dir)
        val field = pathField(shown)
        AlertDialog.Builder(this)
            .setTitle(R.string.go_to)
            .setView(dialogLayout(field))
            .setPositiveButton(R.string.go) { _, _ ->
                /*
                 * Unchanged as shown, or only added to: a name that is not
                 * UTF-8 would get U+FFFD for good, the folder shown is kept.
                 */
                val typed = field.text.toString()
                if (typed == shown) return@setPositiveButton
                val to = if (typed.startsWith(shown)) dir + typed.removePrefix(shown).trimEnd() else typed.trim()
                val start = home ?: dir
                when {
                    to.isBlank() -> {}
                    to == "~" -> load(start)
                    to.startsWith("~/") -> load(path(start, to.substring(2)))
                    to.startsWith("/") -> load(to)
                    else -> load(path(dir, to))
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .open()
    }

    /*
     * A folder only once seen empty, as the user was told: some servers,
     * the one of the Pterodactyl game panel, delete all it holds with it.
     */
    private fun remove(c: SftpClient, e: SftpEntry, dir: String) {
        val p = path(dir, e.name)
        if (!e.attrs.isDirectory) return c.remove(p)
        if (!c.isEmpty(p)) throw SftpException(SftpException.FAILURE, getString(R.string.folder_not_empty))
        c.rmdir(p)
    }

    private fun newFolder() {
        client() ?: return
        val dir = cwd ?: return
        val field = pathField("")
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.new_folder)
            .setView(dialogLayout(field))
            .setPositiveButton(R.string.create, null)
            .setNegativeButton(R.string.cancel, null)
            .open()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val name = field.text.toString().trim()
            if (name.isEmpty() || '/' in name || name == "." || name == "..") {
                field.error = getString(R.string.error_file_name)
                return@setOnClickListener
            }
            dialog.dismiss()
            change(dir) { c ->
                /* Said rather than the failure sftp-server tells for it. */
                if (c.existing(dir, listOf(name)).isNotEmpty())
                    throw IOException(getString(R.string.exists_already, name))
                c.mkdir(path(dir, name))
            }
        }
    }

    /*
     * Run task on the worker, then done with its result on the main
     * thread. Errors are shown, the browser stays on what it had.
     */
    private fun <T> run(task: () -> T, fail: (Throwable) -> Unit = ::failed, done: (T) -> Unit) {
        worker.execute {
            val result = try {
                Result.success(task())
            } catch (e: Exception) {
                if (!isFileError(e)) throw e
                Result.failure(e)
            }
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                result.fold(done, fail)
            }
        }
    }

    private fun failed(e: Throwable) {
        if (e is SftpCancelledException) return
        if (client() == null) {
            status.setText(R.string.files_not_connected)
            dropPending()
        }
        toast(getString(R.string.files_failed, e.reason))
    }

    /*
     * A transfer with a progress dialog that can stop it, which task tells
     * with stopped(). It gives the size of the file it copies with sized(),
     * -1 when not known, the bar then only shows that it goes on. Entries
     * are counted instead of bytes with counting.
     */
    private fun transfer(title: String,
        task: (progress: (Long) -> Boolean, stopped: () -> Boolean, sized: (Long) -> Unit) -> Unit,
        counting: Boolean = false, done: () -> Unit) {
        val bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal)
        bar.isIndeterminate = true
        bar.max = PROGRESS_STEPS
        val count = TextView(this)
        /* Its own, a transfer slow to see it must not take the next one's. */
        val cancelled = AtomicBoolean()
        val size = AtomicLong(-1)
        /*
         * Hung up from the terminal screen, Close session there, it is
         * stopped too, but not by this screen going away, swiped from the
         * recent apps for one: cut then, it may be resumed.
         */
        val s = session
        val dialog = AlertDialog.Builder(this)
            .setTitle(title)
            .setView(dialogLayout(bar, count))
            .setNegativeButton(R.string.cancel, null)
            .setCancelable(false)
            /*
             * Back while stopping hangs up a connection that may be
             * stalled. The browser stays: a download fails then, and can
             * still remove what it wrote, Android takes back the right
             * to the file once the screen is gone.
             */
            .setOnCancelListener { session?.close() }
            .open()
        dialog.setCanceledOnTouchOutside(false)
        /*
         * Shown until the transfer stops: the worker may wait on a stalled
         * connection, and what is asked next would queue behind it unseen.
         */
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener {
            cancelled.set(true)
            dialog.setTitle(R.string.stopping)
            it.isEnabled = false
            dialog.setCancelable(true)
        }
        progressDialog = dialog
        var shown = 0L
        run({
            task({ bytes ->
                val now = System.nanoTime()
                if (now - shown > PROGRESS_NANOS) {
                    shown = now
                    val total = size.get()
                    runOnUiThread { showProgress(bar, count, bytes, total, counting) }
                }
                !cancelled.get()
            }, { cancelled.get() || s?.isClosed == true && !leaving }, { size.set(it) })
        }) {
            dialog.dismiss()
            done()
        }
        /* An error or a cancel leaves the dialog to close here, if the screen is still there. */
        worker.execute {
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                if (dialog.isShowing) dialog.dismiss()
                if (progressDialog === dialog) progressDialog = null
            }
        }
    }

    /* A file growing meanwhile may send more than its size said. */
    private fun showProgress(bar: ProgressBar, count: TextView, bytes: Long, total: Long, counting: Boolean) {
        val shown = { n: Long -> if (counting) n.toString() else Formatter.formatShortFileSize(this, n) }
        if (total <= 0) {
            bar.isIndeterminate = true
            count.text = shown(bytes)
            return
        }
        bar.isIndeterminate = false
        bar.progress = (minOf(bytes, total) * PROGRESS_STEPS / total).toInt()
        count.text = getString(R.string.transferred, shown(bytes), shown(total))
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menu.add(Menu.NONE, MENU_UPLOAD, 0, R.string.upload)
            .setIcon(R.drawable.ic_upload)
            .setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM)
        menu.add(Menu.NONE, MENU_NEW_FOLDER, 1, R.string.new_folder)
            .setIcon(R.drawable.ic_new_folder)
            .setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM)
        menu.add(Menu.NONE, MENU_GO_TO, 2, R.string.go_to)
        menu.add(Menu.NONE, MENU_REFRESH, 2, R.string.refresh)
        menu.add(Menu.NONE, MENU_SORT, 2, R.string.sort_by)
        menu.add(Menu.NONE, MENU_HIDDEN, 2, R.string.show_hidden)
            .setCheckable(true)
            .setChecked(prefs.getBoolean(PREF_HIDDEN, false))
        menu.add(Menu.NONE, MENU_TERMINAL, 3, R.string.show_terminal)
        /* Back may only queue a listing a stalled or hostile server never answers. */
        menu.add(Menu.NONE, MENU_CLOSE, 4, R.string.close_session)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        when (item.itemId) {
            MENU_UPLOAD -> if (client() != null) upload()
            MENU_NEW_FOLDER -> newFolder()
            MENU_GO_TO -> goTo()
            /* Not to go back from a folder being opened. */
            MENU_REFRESH -> cwd?.let { change(it) {} }
            MENU_SORT -> chooseSort()
            MENU_HIDDEN -> {
                item.isChecked = !item.isChecked
                prefs.edit().putBoolean(PREF_HIDDEN, item.isChecked).apply()
                rearrange()
            }
            MENU_TERMINAL -> showTerminal(terminal.visibility != View.VISIBLE)
            MENU_CLOSE -> finish()
            else -> return super.onOptionsItemSelected(item)
        }
        return true
    }

    override fun onUpdate() {
        terminal.invalidate()
    }

    override fun onTitleChanged() {}

    /* ssh gone, the terminal tells why. */
    override fun sessionsChanged() {
        val s = session ?: return
        if (s !in (binding.service?.sessions ?: return)) {
            finish()
            return
        }
        if (!s.isRunning) {
            endSelection()
            status.setText(R.string.files_not_connected)
            upView.visibility = View.GONE
            listing = emptyList()
            entries = emptyList()
            adapter.items = emptyList()
            showTerminal(true)
            dropPending()
            offerNewHostKey(Paths(this), s)
        }
    }

    companion object {
        private const val STATE_PATH = "path"
        private const val STATE_HOME = "home"
        private const val STATE_DOWNLOAD = "download"
        private const val STATE_UPLOAD = "upload"
        private const val REQUEST_DOWNLOAD = 1
        private const val REQUEST_UPLOAD = 2
        private const val REQUEST_DOWNLOAD_ALL = 3
        private const val MENU_UPLOAD = 1
        private const val MENU_NEW_FOLDER = 2
        private const val MENU_REFRESH = 3
        private const val MENU_TERMINAL = 4
        private const val MENU_CLOSE = 5
        private const val MENU_GO_TO = 6
        private const val MENU_HIDDEN = 7
        private const val PREFS = "files"
        private const val PREF_HIDDEN = "hidden"
        private const val PREF_SORT = "sort"
        private const val MENU_SORT = 8
        private const val SELECT_RENAME = 1
        private const val SELECT_DELETE = 2
        private const val SELECT_ALL = 3
        private const val SELECT_DOWNLOAD = 4
        /* The places in the sort dialog, kept as they are stored. */
        private const val SORT_NAME = 0
        private const val SORT_SIZE = 1
        private const val SORT_TIME = 2
        private const val PROGRESS_NANOS = 200_000_000L
        private const val PROGRESS_STEPS = 1000
        private const val MAX_LISTED = 20
        private const val BUFFER_SIZE = 65536

        /* Line and paragraph separators, and the bidi controls. */
        private const val UNSHOWN = "\u2028\u2029\u061c\u200e\u200f" +
            "\u202a\u202b\u202c\u202d\u202e\u2066\u2067\u2068\u2069"

        /* Permissions as ls -l shows them, a FIFO, socket or device and the setuid, setgid and sticky bits too. */
        fun mode(p: Int): String {
            val type = when (p and SftpAttrs.S_IFMT) {
                SftpAttrs.S_IFREG -> '-'
                SftpAttrs.S_IFDIR -> 'd'
                SftpAttrs.S_IFLNK -> 'l'
                SftpAttrs.S_IFIFO -> 'p'
                SftpAttrs.S_IFCHR -> 'c'
                SftpAttrs.S_IFBLK -> 'b'
                SftpAttrs.S_IFSOCK -> 's'
                else -> '?'
            }
            val bits = CharArray(9) { if (p and (0x100 shr it) != 0) "rwx"[it % 3] else '-' }
            for ((i, bit, c) in listOf(Triple(2, 0x800, 's'), Triple(5, 0x400, 's'), Triple(8, 0x200, 't')))
                if (p and bit != 0) bits[i] = if (bits[i] == 'x') c else c.uppercaseChar()
            return type + String(bits)
        }
    }
}
