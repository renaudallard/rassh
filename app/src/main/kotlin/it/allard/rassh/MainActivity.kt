package it.allard.rassh

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.Environment
import android.os.SystemClock
import android.os.storage.StorageManager
import android.provider.Settings
import android.system.ErrnoException
import android.text.InputFilter
import android.view.KeyEvent
import android.view.Menu
import android.view.MenuItem
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.inputmethod.EditorInfo
import android.widget.AdapterView
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ListView
import android.widget.PopupMenu
import android.widget.TextView
import it.allard.rassh.config.Args
import it.allard.rassh.config.Host
import it.allard.rassh.config.SshConfig
import java.io.IOException
import java.lang.ref.WeakReference
import java.time.LocalDate
import javax.crypto.Cipher
import kotlin.concurrent.thread
import kotlin.math.abs

class MainActivity : KeyboardActivity(), SessionService.Listener {
    private lateinit var paths: Paths
    private lateinit var vault: Vault
    private var declined = emptySet<String>()
    private var toldConfig = false
    private var toldVault = false
    /* The vault names and config time useKeyNames() last went through. */
    private var keyNamesDone: Pair<List<String>, Long>? = null
    private var protecting = false
    /*
     * The prompt to protect keys was closed, with Back or by the system
     * as the screen went off: asked again once the screen is back.
     */
    private var protectClosed = false

    /* Each vault question is asked once while the vault is missing, see setUp(). */
    private var askedReset = false
    private var toldNoBiometric = false
    private var askedSetUp = false
    private lateinit var adapter: TwoLineAdapter
    private lateinit var quick: EditText
    /* What each row of the list shows, a host or, null, the local shell. */
    private var rows: List<Host?> = listOf(null)
    private lateinit var list: ListView
    private val prefs by lazy { getSharedPreferences(PREFS, MODE_PRIVATE) }

    /*
     * The host or local shell a long press holds: its row, the one it was
     * taken from, the menu of a host, whether it moves, the pointer of the
     * finger, where it went down and where it is.
     */
    private var held = -1
    /* Hosts changed while a row was held, read again once it is let go. */
    private var stale = false
    private var heldFrom = -1
    private var heldMenu: PopupMenu? = null
    private var moving = false
    private var finger = -1
    private var downY = 0f
    private var heldY = 0f
    private val binding = ServiceBinding(this) {
        it.addListener(this)
        sessionsChanged()
    }

    /* The touch listener of the list only watches, the list still takes clicks. */
    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        shown = WeakReference(this)
        hideOverlays()
        setContentView(R.layout.activity_main)
        findViewById<View>(R.id.root).padForInsets()
        setActionBar(findViewById(R.id.toolbar))
        paths = Paths(this)
        vault = Vault(paths)
        try {
            paths.ensureSshDir()
        } catch (e: ErrnoException) {
            toast(getString(R.string.ssh_dir_failed, e.reason))
        }
        Keys.removeLeftovers(paths.sshDir)

        quick = findViewById(R.id.quick)
        /* Its text goes into the saved state, see HostActivity's fields. */
        quick.filters = arrayOf(InputFilter.LengthFilter(MAX_QUICK))
        quick.setOnEditorActionListener { _, action, event ->
            if (action == EditorInfo.IME_ACTION_GO ||
                event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN) {
                quickConnect()
                true
            } else {
                false
            }
        }
        findViewById<Button>(R.id.connect).setOnClickListener { quickConnect() }

        adapter = TwoLineAdapter(this)
        list = findViewById(R.id.hosts)
        list.adapter = adapter
        list.setOnItemClickListener { _, _, position, _ ->
            val name = rows[position]?.name
            if (name == null) localShell()
            else launch(Launch(name, paths.ssh, SSH + name, paths.home.path, name))
        }
        list.setOnItemLongClickListener { _, view, position, _ ->
            held = position
            heldFrom = position
            moving = false
            /* The local shell is no host: it moves but has no menu. */
            heldMenu = rows[position]?.let { hostMenu(view, it.name) }
            true
        }
        list.setOnTouchListener { _, e ->
            drag(e)
            false
        }

        binding.bind()
        requestMissingPermissions()
    }

    /*
     * Hosts on the LAN need ACCESS_LOCAL_NETWORK from Android 17 on,
     * earlier versions grant it with INTERNET.
     */
    private fun requestMissingPermissions() {
        val wanted = mutableListOf(Manifest.permission.POST_NOTIFICATIONS)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.CINNAMON_BUN)
            wanted.add(Manifest.permission.ACCESS_LOCAL_NETWORK)
        val missing = wanted.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty()) return
        askedAt = SystemClock.uptimeMillis()
        requestPermissions(missing.toTypedArray(), 0)
    }

    /* When Android was last told to ask for permissions. */
    private var askedAt = 0L

    /*
     * A tap closed Android's question, the second one of a double tap is
     * not for the list. Once refused twice, Android asks no more and
     * answers at once.
     */
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, results: IntArray) {
        if (SystemClock.uptimeMillis() - askedAt > UNASKED) switched()
    }

    override fun onResume() {
        super.onResume()
        protectClosed = false
        loadHosts()
    }

    /*
     * Not from onResume(): a biometric prompt shown while the activity
     * is still starting is cancelled by the system.
     */
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) protect()
    }

    /*
     * Set the vault up when the screen shows, so that a fingerprint
     * enrolled since the app started is taken too. Each question is asked
     * once while the vault is missing. The screen gets the focus back when
     * one is answered, which leads to the next one.
     */
    private fun setUp() {
        val question = when {
            vault.exists -> ::askedReset
            !hasStrongBiometric() -> ::toldNoBiometric
            else -> ::askedSetUp
        }
        if (question.get()) return
        question.set(true)
        setUpVault(vault, { question.set(false) }) { protect() }
    }

    /*
     * Move keys left in clear into the vault, not asking twice for the
     * same ones, and name vault keys in IdentityFile lines, see useKeyNames().
     */
    private fun protect() {
        /* A vault it cannot read is said once too, see below. */
        val names = try {
            vault.names().also { toldVault = false }
        } catch (e: IOException) {
            if (!toldVault) vaultUnreadable(vault, e)
            toldVault = true
            emptyList()
        }
        /*
         * Only when the vault or the config changed, it reads the whole
         * config. The config it cannot rewrite is said once, not at every
         * focus.
         */
        try {
            if (keyNamesDone != Pair(names, paths.config.lastModified())) {
                useKeyNames(paths, names)
                keyNamesDone = Pair(names, paths.config.lastModified())
            }
        } catch (e: IOException) {
            if (!toldConfig) toast(getString(R.string.config_failed, e.reason))
            toldConfig = true
        } catch (e: ErrnoException) {
            if (!toldConfig) toast(getString(R.string.config_failed, e.reason))
            toldConfig = true
        }
        if (!vault.isSetUp) {
            /* Keys refused by a vault that is gone, or whose prompt was closed, are offered to the next one. */
            declined = emptySet()
            protectClosed = false
            setUp()
            return
        }
        /* A vault lost later, its key invalidated, gets its questions again. */
        askedReset = false
        toldNoBiometric = false
        askedSetUp = false
        /* Nothing goes into a vault it cannot read, protectKeys() would say so again. */
        if (protecting || toldVault || protectClosed || isPrompting) return
        val pending = Keys.plaintext(paths.sshDir).toSet()
        if (pending.isEmpty() || pending == declined) return
        protecting = true
        protectKeys(paths, vault, {
            protecting = false
            protectClosed = true
        }) { moved ->
            protecting = false
            /* The keys still in clear, some may have moved. */
            if (!moved) declined = Keys.plaintext(paths.sshDir).toSet()
        }
    }

    override fun onDestroy() {
        if (shown?.get() === this) shown = null
        binding.service?.removeListener(this)
        binding.unbind()
        super.onDestroy()
    }

    override fun sessionsChanged() {
        invalidateOptionsMenu()
        adapter.items = lines()
    }

    private fun loadHosts() {
        val hosts = try {
            paths.readConfig().hosts
        } catch (e: IOException) {
            toast(getString(R.string.config_read_failed, e.reason))
            emptyList()
        }
        /* The local shell comes last unless it was moved, or there are fewer hosts since. */
        val shell = prefs.getInt(PREF_SHELL, hosts.size).coerceIn(0, hosts.size)
        rows = hosts.take(shell) + null + hosts.drop(shell)
        held = -1
        stale = false
        adapter.held = -1
        adapter.items = lines()
        /* Not the list's own empty view, the local shell is always in the list. */
        findViewById<View>(R.id.empty).visibility = if (hosts.isEmpty()) View.VISIBLE else View.GONE
    }

    /*
     * Once a long press shows the menu of a host, moving the finger
     * closes it and takes the host along, its place in the config is
     * saved when the finger is lifted. The local shell moves the same way,
     * its row is kept by the app. The list scrolls while the finger is
     * near its top or bottom edge. The list long-presses the row of the
     * last finger down, or of the one it keeps when that one is lifted,
     * the drag follows the same finger only.
     */
    private fun drag(e: MotionEvent) {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                held = -1
                /* A long press from a keyboard or TalkBack ends without a lift. */
                if (stale) loadHosts()
                finger = e.getPointerId(0)
                downY = e.y
            }
            MotionEvent.ACTION_MOVE -> if (held >= 0) {
                val p = e.findPointerIndex(finger)
                if (p < 0) return
                heldY = e.getY(p)
                if (!moving && abs(heldY - downY) > ViewConfiguration.get(this).scaledTouchSlop) {
                    moving = true
                    heldMenu?.dismiss()
                    heldMenu = null
                    adapter.held = held
                }
                if (moving) {
                    follow()
                    list.removeCallbacks(scroll)
                    list.postOnAnimation(scroll)
                }
            }
            MotionEvent.ACTION_POINTER_DOWN -> if (held < 0) {
                finger = e.getPointerId(e.actionIndex)
                downY = e.getY(e.actionIndex)
            }
            MotionEvent.ACTION_POINTER_UP -> if (e.getPointerId(e.actionIndex) == finger) {
                if (held >= 0) {
                    drop()
                } else {
                    val p = if (e.actionIndex == 0) 1 else 0
                    finger = e.getPointerId(p)
                    downY = e.getY(p)
                }
            }
            MotionEvent.ACTION_UP -> if (held >= 0) drop()
            MotionEvent.ACTION_CANCEL -> if (held >= 0) loadHosts()
        }
    }

    private fun follow() {
        /* A small window may leave the list no height. */
        val y = heldY.toInt().coerceAtMost(list.height - 1).coerceAtLeast(0)
        val to = list.pointToPosition(list.width / 2, y)
        if (to == AdapterView.INVALID_POSITION || to == held) return
        rows = rows.toMutableList().apply { add(to, removeAt(held)) }
        held = to
        adapter.held = to
        adapter.items = lines()
    }

    private val scroll = object : Runnable {
        override fun run() {
            val edge = list.height / 6
            val dy = when {
                heldY < edge -> -SCROLL_STEP
                heldY > list.height - edge -> SCROLL_STEP
                else -> 0
            } * resources.displayMetrics.density
            if (held < 0 || dy == 0f || !list.canScrollList(dy.toInt())) return
            list.scrollListBy(dy.toInt())
            follow()
            list.postOnAnimation(this)
        }
    }

    private fun drop() {
        val name = rows[held]?.name
        val to = held
        held = -1
        adapter.held = -1
        list.removeCallbacks(scroll)
        /* Changed meanwhile, by an import for one, the place is one of the hosts before. */
        if (to == heldFrom || stale) {
            if (stale) loadHosts()
            return
        }
        if (name == null || moveHost(name, rows.take(to).count { it != null })) keepShell()
        loadHosts()
    }

    /* Whether the host is now at place to of the hosts, saying why not. */
    private fun moveHost(name: String, to: Int): Boolean {
        try {
            val config = SshConfig.parse(paths.textOf(paths.config))
            /* It only went past the local shell, which the config does not know. */
            if (config.hosts.getOrNull(to)?.name == name) return true
            if (config.move(name, to)) {
                paths.writeText(paths.config, config.toString())
                return true
            }
            sayInFull(getString(R.string.move_refused, name))
        } catch (e: IOException) {
            toast(getString(R.string.config_failed, e.reason))
        }
        return false
    }

    /* Keep the row of the local shell. The last one is not kept, it stays last as hosts are added. */
    private fun keepShell() {
        val row = rows.indexOf(null)
        prefs.edit().apply { if (row == rows.lastIndex) remove(PREF_SHELL) else putInt(PREF_SHELL, row) }.apply()
    }

    /* The title and text of each row. One with a session running says so. */
    private fun lines(): List<Pair<String, String>> {
        val open = binding.service?.sessions.orEmpty().filter { it.isRunning }.mapNotNull { it.server }.toSet()
        fun row(title: String, text: String, server: String) =
            title to if (server in open) getString(R.string.host_open, text) else text
        return rows.map {
            if (it == null) row(getString(R.string.local_shell), getString(R.string.on_phone), LOCAL)
            else row(it.name, summary(it), it.name)
        }
    }

    private fun summary(h: Host): String = buildString {
        if (h.user.isNotEmpty()) append(h.user).append('@')
        append(h.hostName.ifEmpty { h.name })
        if (h.port.isNotEmpty()) append(':').append(h.port)
    }

    private fun quickConnect() {
        val line = quick.text.toString()
        val text = line.trim()
        if (text.isEmpty()) return
        /* A backslash ending it joins the line break trimmed after it, blanks between too, unlike sh. */
        val continued = text.endsWith('\\') && '\n' in line.substring(line.trimEnd().length)
        val args = Args.split(if (continued) text + "\n" else text)
        if (args == null) {
            toast(getString(R.string.invalid_arguments))
            return
        }
        /* Only a comment: nothing to give ssh, as for an empty line. */
        if (args.isEmpty()) return
        launch(Launch(text, paths.ssh, SSH + args, paths.home.path, text))
    }

    /*
     * What to start: title, program, arguments, directory and the server
     * it reaches, null for the file browser, which talks to the program
     * through pipes rather than a terminal.
     */
    private class Launch(
        val title: String,
        val path: String,
        val argv: List<String>,
        val cwd: String,
        val server: String?,
    ) {
        val browse: Boolean
            get() = server == null
    }

    /* When launch() was last done, or its question closed. */
    private var launchedAt = 0L

    /* Start l, asking first when a session to the same server runs already. */
    private fun launch(l: Launch) {
        val service = binding.service ?: return
        /*
         * The second of two quick taps or presses of Enter, when what the
         * first one opened does not cover the list yet, or when it closed
         * the question.
         */
        if (SystemClock.uptimeMillis() - launchedAt < DOUBLE_TAP) return
        val running = if (l.browse) null else service.sessions.lastOrNull { it.isRunning && it.server == l.server }
        if (running == null) open(service, l) else askSecond(service, l, running)
        launchedAt = SystemClock.uptimeMillis()
    }

    /* Whether to start l too or go back to the session running. */
    private fun askSecond(service: SessionService, l: Launch, running: Session) {
        AlertDialog.Builder(this)
            .setMessage(if (l.server == LOCAL) getString(R.string.second_shell)
                else getString(R.string.second_session, l.server))
            .setPositiveButton(R.string.open_session) { _, _ -> open(service, l) }
            .setNeutralButton(R.string.switch_session) { _, _ ->
                /* Ended meanwhile, it shows why. Closed, from the terminal screen for one, it is said. */
                if (running in service.sessions)
                    startActivity(Intent(this, TerminalActivity::class.java).forSession(running))
                else
                    toast(getString(R.string.session_gone))
            }
            .setNegativeButton(R.string.cancel, null)
            .setOnDismissListener { launchedAt = SystemClock.uptimeMillis() }
            .open()
    }

    /*
     * Start argv[0] on a terminal. With keys in the vault, offer to end
     * the strays that could read them, ask for a fingerprint and give the
     * program an agent of its own holding them, see withAgent(). Without
     * it the program runs anyway, for password logins.
     */
    private fun open(service: SessionService, l: Launch) {
        val names = try {
            /* The local shell gets none, see localShell(). */
            if (l.server == LOCAL) emptyList() else vault.names()
        } catch (e: IOException) {
            toast(getString(R.string.vault_error, e.reason))
            emptyList()
        }
        /* Not once the screen is gone, its dialog dismissed then, see dismissWithScreen(). */
        val withoutKeys = { if (!isDestroyed && !isFinishing) start(service, l, l.path, l.argv, emptyList()) }
        if (names.isEmpty())
            start(service, l, l.path, l.argv, emptyList())
        else
            /* Keys lost, there are none to protect from strays. */
            unlessInvalidated(vault, withoutKeys) { cipher ->
                /* Not kept over the strays dialog, the Keystore may drop an operation left waiting. */
                var asked = false
                withoutStrays { unlockAndStart(service, names, l, withoutKeys, cipher.takeUnless { asked }) }
                asked = true
            }
    }

    private fun unlockAndStart(service: SessionService, names: List<String>, l: Launch, withoutKeys: () -> Unit,
        cipher: Cipher?) {
        /* Cancel or an error connects without keys, a prompt closed with Back or by leaving the app starts nothing. */
        withVaultKey(vault, getString(R.string.unlock_reason), withoutKeys, {}, ready = cipher) { key ->
            /*
             * The prompt outlives a screen recreated meanwhile, as by a
             * theme change, whose service may have gone with it.
             */
            if (isDestroyed || isFinishing) return@withVaultKey
            val pipes = try {
                keyPipes(vault, key, names)
            } catch (e: IOException) {
                /* Connect anyway, like when the fingerprint is refused. */
                toast(getString(R.string.vault_error, e.reason))
                start(service, l, l.path, l.argv, emptyList())
                return@withVaultKey
            }
            try {
                start(service, l, SHELL, withAgent(paths, clearAfterLogin(l.argv), pipes.map { it.first }), pipes.map { it.second })
            } finally {
                pipes.forEach { it.second.close() }
            }
        }
    }

    private fun start(
        service: SessionService,
        l: Launch,
        path: String,
        argv: List<String>,
        pipes: List<ParcelFileDescriptor>,
    ): Boolean {
        val session = try {
            /*
             * ssh and sftp take ssh's options and destination, scp takes
             * paths. sftp strips the [ ] remote() may have added, ssh would
             * not, and asks ssh for a subsystem, which a Match may look at.
             */
            val target = when (l.argv[0]) {
                "ssh" -> l.argv.drop(1)
                "sftp" -> l.argv.drop(1).dropLast(1) + listOf("-s", l.argv.last().removeSurrounding("[", "]"), "sftp")
                else -> null
            }
            service.start(l.title, path, argv, l.cwd, pipes.map { it.fd }.toIntArray(), l.server, l.browse, target)
        } catch (e: IOException) {
            toast(getString(R.string.start_failed, l.argv[0], e.reason))
            return false
        }
        val screen = if (l.browse) FilesActivity::class.java else TerminalActivity::class.java
        startActivity(Intent(this, screen).forSession(session))
        return true
    }

    /*
     * Android's sh and toybox as the app user, in its home directory, with
     * ssh and the other programs first in PATH. No vault keys go there,
     * the programs only find keys in clear.
     */
    private fun localShell() {
        launch(Launch(getString(R.string.local_shell), SHELL, listOf("sh"), paths.home.path, LOCAL))
    }

    /*
     * scp and sftp work relative to shared storage when the app may use
     * it, otherwise relative to the private home directory.
     */
    private fun withStorage(action: (String) -> Unit) {
        val storage = getSystemService(StorageManager::class.java).primaryStorageVolume.directory
        if (Environment.isExternalStorageManager() && storage != null) {
            action(storage.path)
            return
        }
        AlertDialog.Builder(this)
            .setMessage(R.string.storage_rationale)
            .setPositiveButton(R.string.open_settings) { _, _ ->
                /* Android warns that some phones have no such screen. */
                try {
                    startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                        Uri.fromParts("package", packageName, null)))
                } catch (_: ActivityNotFoundException) {
                    toast(getString(R.string.no_storage_settings))
                }
            }
            .setNeutralButton(R.string.continue_anyway) { _, _ -> action(paths.home.path) }
            .setNegativeButton(R.string.cancel, null)
            .open()
    }

    private fun sftp(host: String) {
        withStorage { cwd ->
            launch(Launch(getString(R.string.sftp_title, host), paths.sftp, listOf("sftp") + NO_COMMAND + remote(host), cwd, host))
        }
    }

    /* sftp and scp take what follows a : as a path, unless the host is in [ ]. */
    private fun remote(host: String): String = if (':' in host) "[$host]" else host

    private fun scp(host: String) {
        withStorage { cwd ->
            val hint = TextView(this)
            hint.setText(R.string.scp_hint)
            val fromLabel = TextView(this)
            fromLabel.setText(R.string.scp_from)
            val from = pathField(if (cwd == paths.home.path) "" else "Download/")
            val toLabel = TextView(this)
            toLabel.setText(R.string.scp_to)
            val to = pathField(getString(R.string.scp_remote, remote(host)))
            val recursive = CheckBox(this)
            recursive.setText(R.string.scp_recursive)
            val layout = dialogLayout(hint, fromLabel, from, toLabel, to, recursive)

            AlertDialog.Builder(this)
                .setTitle(R.string.scp)
                .setView(layout)
                .setPositiveButton(R.string.copy_files) { _, _ ->
                    val argv = mutableListOf("scp")
                    if (recursive.isChecked) argv.add("-r")
                    argv.add(from.text.toString().trim())
                    argv.add(to.text.toString().trim())
                    launch(Launch(getString(R.string.scp_title, host), paths.scp, argv, cwd, host))
                }
                .setNegativeButton(R.string.cancel, null)
                .open()
        }
    }

    private fun hostMenu(anchor: View, name: String): PopupMenu {
        val menu = PopupMenu(this, anchor)
        menu.menu.add(Menu.NONE, MENU_FILES, 0, R.string.files)
        menu.menu.add(Menu.NONE, MENU_SFTP, 1, R.string.sftp)
        menu.menu.add(Menu.NONE, MENU_SCP, 2, R.string.scp)
        menu.menu.add(Menu.NONE, MENU_EDIT, 3, R.string.edit)
        menu.menu.add(Menu.NONE, MENU_DELETE, 4, R.string.delete)
        menu.setOnMenuItemClickListener { item ->
            if (!list.isSecondPick()) when (item.itemId) {
                MENU_FILES -> launch(Launch(getString(R.string.files_title, name), paths.ssh,
                    SSH + NO_COMMAND + FILES + listOf("-s", name, "sftp"), paths.home.path, null))
                MENU_SFTP -> sftp(name)
                MENU_SCP -> scp(name)
                MENU_EDIT -> startActivity(Intent(this, HostActivity::class.java).putExtra(EXTRA_HOST, name))
                MENU_DELETE -> deleteHost(name)
            }
            true
        }
        menu.show()
        return menu
    }

    /*
     * Asked once ssh tells which hosts jump through it, see
     * jumpingThrough(), one at a time. ssh may run Match exec, not on the
     * UI thread. A long config takes a while, which is said then.
     */
    private fun deleteHost(name: String) {
        if (checkingJumps) return
        checkingJumps = true
        list.postDelayed(slowCheck, SLOW_CHECK)
        thread(name = "check-jumps") {
            var failed: String? = null
            val through = try {
                jumpingThrough(paths, paths.textOf(paths.config), name)
            } catch (e: IOException) {
                failed = e.reason
                Jumping(emptyList(), null)
            }
            runOnUiThread {
                checkingJumps = false
                list.removeCallbacks(slowCheck)
                if (!isDestroyed) confirmDelete(name, through, failed)
            }
        }
    }

    private var checkingJumps = false
    private val slowCheck = Runnable { toast(getString(R.string.config_checking)) }

    /* Asked anyway when the check could not run or ssh refused a host, saying so. */
    private fun confirmDelete(name: String, through: Jumping, failed: String?) {
        var message = if (through.hosts.isEmpty()) getString(R.string.delete_host, name)
            else getString(R.string.jump_delete, name, shownHosts(through.hosts))
        through.refusal?.let { message += "\n\n" + refusedMessage(it, R.string.config_jumps_unknown) }
        if (failed != null) message += "\n\n" + getString(R.string.config_check_failed, failed)
        AlertDialog.Builder(this)
            .setMessage(message)
            .setPositiveButton(R.string.delete) { _, _ ->
                try {
                    val config = SshConfig.parse(paths.textOf(paths.config))
                    config.remove(name)
                    paths.writeText(paths.config, config.toString())
                    /* A transfer cut short goes with the host, the provider may be slow. */
                    thread(name = "drop-resume") { applicationContext.dropResumable(name) }
                } catch (e: IOException) {
                    toast(getString(R.string.config_failed, e.reason))
                }
                loadHosts()
            }
            .setNegativeButton(R.string.cancel, null)
            .open()
    }

    private fun about() {
        val version = packageManager.getPackageInfo(packageName, 0).versionName.orEmpty()
        thread {
            val ssh = try {
                runProgram(paths.ssh, listOf("ssh", "-V"), paths.env, paths.home.path)
            } catch (e: IOException) {
                getString(R.string.start_failed, "ssh", e.reason)
            }
            val licenses = try {
                assets.list("licenses").orEmpty().sorted().joinToString("\n\n") { name ->
                    assets.open("licenses/$name").bufferedReader().use { it.readText() }
                }
            } catch (e: IOException) {
                e.reason
            }
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                AlertDialog.Builder(this)
                    .setTitle(R.string.about)
                    .setMessage(getString(R.string.about_text, version, ssh) + "\n\n" + licenses)
                    .setPositiveButton(android.R.string.ok, null)
                    .setNeutralButton(R.string.privacy) { _, _ -> openPrivacy() }
                    .open()
            }
        }
    }

    /* Google Play wants the privacy policy reachable from the app. */
    private fun openPrivacy() {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(PRIVACY_URL)))
        } catch (e: ActivityNotFoundException) {
            sayInFull(getString(R.string.no_browser, PRIVACY_URL))
        }
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menu.add(Menu.NONE, MENU_ADD, 0, R.string.add_host)
            .setIcon(R.drawable.ic_add)
            .setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM)
        /* In the menu, where it is found once the notification is gone. */
        if (binding.service?.sessions?.isNotEmpty() == true)
            menu.add(Menu.NONE, MENU_SESSIONS, 1, R.string.sessions)
        menu.add(Menu.NONE, MENU_KEYS, 2, R.string.keys)
            .setIcon(R.drawable.ic_key)
            .setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM)
        menu.add(Menu.NONE, MENU_EXPORT, 3, R.string.export)
        menu.add(Menu.NONE, MENU_IMPORT, 4, R.string.import_)
        menu.add(Menu.NONE, MENU_ABOUT, 5, R.string.about)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        when (item.itemId) {
            MENU_ADD -> startActivity(Intent(this, HostActivity::class.java))
            MENU_SESSIONS -> startActivity(Intent(this, TerminalActivity::class.java))
            MENU_KEYS -> startActivity(Intent(this, KeysActivity::class.java))
            MENU_EXPORT -> pick(
                Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                    .setType("application/octet-stream")
                    .putExtra(Intent.EXTRA_TITLE, "rassh-${LocalDate.now()}.rassh"),
                REQUEST_EXPORT)
            MENU_IMPORT -> pick(
                Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"),
                REQUEST_IMPORT)
            MENU_ABOUT -> about()
            else -> return super.onOptionsItemSelected(item)
        }
        return true
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val uri = data?.data
        if (resultCode != RESULT_OK || uri == null || !onlyDocuments(data)) return
        when (requestCode) {
            REQUEST_EXPORT -> exportTo(uri, paths, vault)
            /*
             * The screen of the import may have been recreated meanwhile, at
             * its fingerprint prompt for one: the one shown reads the hosts
             * again, unless a row is being dragged there.
             */
            REQUEST_IMPORT -> importFrom(uri, paths, vault, { binding.service?.keysInUse.orEmpty() }) {
                /* A row only waits when a finger moves it, a long press from a keyboard ends with no touch. */
                shown?.get()?.takeIf { !it.isDestroyed }?.let {
                    if (it.held < 0 || !it.moving) it.loadHosts() else it.stale = true
                }
            }
        }
    }

    companion object {
        private const val MAX_QUICK = 4096

        /* The main screen last created, see REQUEST_IMPORT. */
        private var shown: WeakReference<MainActivity>? = null

        /*
         * The agent holds the keys while logging in, a server reached with
         * agent forwarding could use them then. A -o from the command line
         * wins over the config, -A typed in quick connect still wins, but
         * ssh only forwards the agent once logged in, emptied by then.
         */
        private val SSH = listOf("ssh", "-o", "ForwardAgent=no")

        /*
         * A RemoteCommand of the host, tmux for instance, makes ssh refuse
         * the sftp subsystem, and a tty would garble it. scp passes these
         * itself, sftp does not.
         */
        private val NO_COMMAND = listOf("-o", "RemoteCommand=none", "-o", "RequestTTY=no")
        /*
         * Without the host's forwards, as sftp does: they would clash with
         * a terminal's or go with the browser. Nor its LocalCommand, as
         * sftp does too: what it prints would go into the SFTP pipe. The
         * one of clearAfterLogin() comes first and still runs. Never a
         * ControlMaster either, as sftp: the sessions sharing it would end
         * with the browser. It still goes through one already running. A
         * jump host's ssh takes none of these, as with sftp -J. Nor going
         * to the background once logged in, or reading no input, as a
         * tunnel's block may ask: the browser talks through its pipes and
         * takes the exit of ssh for the end of the session.
         */
        private val FILES = listOf("-o", "ClearAllForwardings=yes", "-o", "PermitLocalCommand=no",
            "-o", "ControlMaster=no", "-o", "ForkAfterAuthentication=no", "-o", "StdinNull=no")
        private const val MENU_ADD = 1
        private const val MENU_SESSIONS = 2
        private const val MENU_KEYS = 3
        private const val MENU_ABOUT = 4
        private const val MENU_EDIT = 5
        private const val MENU_DELETE = 6
        private const val MENU_SFTP = 7
        private const val MENU_SCP = 8
        private const val MENU_EXPORT = 9
        private const val MENU_IMPORT = 10
        private const val MENU_FILES = 11
        /*
         * The server of local shells, which tells their sessions from the
         * others. Empty, as no destination is: a host named localhost is
         * another server.
         */
        private const val LOCAL = ""
        private const val REQUEST_EXPORT = 1
        private const val REQUEST_IMPORT = 2
        private const val PREFS = "hosts"
        /* The row of the local shell, when it is not the last. */
        private const val PREF_SHELL = "shell"
        /* How far the list scrolls on each frame while a row is held near its edge, in dp. */
        private const val SCROLL_STEP = 8
        /* When the check before a delete is said to run, in ms. */
        private const val SLOW_CHECK = 500L
        /* Nobody answers a question of Android sooner after it was told to ask, in ms. */
        private const val UNASKED = 1000L
        /*
         * The longest from one tap to the next in a double tap, in ms.
         * Android's own time only runs from lifting the finger to touching
         * again.
         */
        private const val DOUBLE_TAP = 500L
        private const val PRIVACY_URL = "https://github.com/renaudallard/rassh/blob/main/PRIVACY.md"
    }
}
