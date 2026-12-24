package it.allard.rassh

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.system.ErrnoException
import it.allard.rassh.config.SshConfig
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import kotlin.concurrent.thread

/**
 * Owns the sessions and keeps the process in the foreground while any
 * is open. All methods run on the main thread.
 */
class SessionService : Service() {
    inner class LocalBinder : Binder() {
        val service: SessionService
            get() = this@SessionService
    }

    fun interface Listener {
        fun sessionsChanged()
    }

    private val binder = LocalBinder()
    private val listeners = mutableSetOf<Listener>()
    private val _sessions = mutableListOf<Session>()
    private var nextId = 1
    private var foreground = false
    private lateinit var paths: Paths

    /* Keys unlocked by fingerprint must not stay usable on a locked phone. */
    private val screenOff = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            thread(name = "agent-clear") { clearAgents(paths) }
        }
    }

    val sessions: List<Session>
        get() = _sessions

    /*
     * The names of keys ssh-keygen is still to write, at its passphrase
     * prompt for one, which it then writes over whatever is there: a
     * session of the Keys screen goes by the key's name, which no other
     * one without a server can, the file browser's holding a blank.
     */
    val keysInUse: List<String>
        get() = _sessions.filter { it.server == null && it.isRunning && Keys.isValidName(it.name) }.map { it.name }

    override fun onCreate() {
        super.onCreate()
        paths = Paths(this)
        /* Sessions find ssh and the others through ~/bin, the links must be current. */
        try {
            paths.linkPrograms()
        } catch (_: ErrnoException) {
            /* Tried again by start(). */
        }
        /* No session runs yet, sockets of agents are left by a killed app. */
        for (socket in agentSockets(paths)) socket.delete()
        removeKeyLinks(paths)
        /* The socket of the agent shared by all sessions in older versions. */
        File(paths.tmp, "agent.sock").delete()
        /* Nor any transfer but one cut with its browser, which tells it uses its files. */
        letGoUnneeded()
        /*
         * A transfer cut after its host was deleted or renamed kept its
         * record under a name no browser offers it for. The provider may
         * be slow.
         */
        thread(name = "drop-resume") {
            /* A link it cannot follow, into shared storage once access is gone for one, is no empty config. */
            val unread = !paths.config.isFile && Files.exists(paths.config.toPath(), LinkOption.NOFOLLOW_LINKS)
            val hosts = try {
                if (unread) null else SshConfig.parse(paths.textOf(paths.config)).hosts.map { it.name }.toSet()
            } catch (_: IOException) {
                null
            }
            if (hosts != null) applicationContext.dropResumables(hosts)
        }
        registerReceiver(screenOff, IntentFilter(Intent.ACTION_SCREEN_OFF), RECEIVER_NOT_EXPORTED)
        val channel = NotificationChannel(CHANNEL, getString(R.string.channel_sessions),
            NotificationManager.IMPORTANCE_LOW)
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    override fun onBind(intent: Intent): IBinder = binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        /*
         * A foreground start must be honored even if the sessions are gone.
         * The specialUse type only exists from Android 14 on.
         */
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
            startForeground(NOTIFICATION, notification(),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        else
            startForeground(NOTIFICATION, notification())
        foreground = true
        if (_sessions.isEmpty()) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            foreground = false
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        unregisterReceiver(screenOff)
        /* The sessions closed here end later, which must not bring the notification back, see changed(). */
        foreground = false
        for (s in _sessions) s.close()
        _sessions.clear()
        super.onDestroy()
    }

    fun addListener(l: Listener) {
        listeners.add(l)
    }

    fun removeListener(l: Listener) {
        listeners.remove(l)
    }

    /** The session of id opened at opened, see forSession(). */
    fun find(id: Int, opened: Long): Session? = _sessions.find { it.id == id && it.opened == opened }

    /** Start argv[0] from path in cwd on a new terminal, fds become 3, 4, ... */
    @Throws(IOException::class)
    fun start(
        name: String,
        path: String,
        argv: List<String>,
        cwd: String = paths.home.path,
        fds: IntArray = IntArray(0),
        server: String? = null,
        pipes: Boolean = false,
        target: List<String>? = null,
    ): Session {
        try {
            paths.linkPrograms()
        } catch (e: ErrnoException) {
            e.rethrowAsIOException()
        }
        paths.makeShellRc()
        removeKeyLinks(paths)
        val prefs = getSharedPreferences(TerminalView.PREFS, MODE_PRIVATE)
        val session = Session(nextId++, name, server, target, path, argv, paths.env + "PWD=$cwd", cwd, fds,
            prefs.getInt(TerminalView.PREF_COLUMNS, COLUMNS), prefs.getInt(TerminalView.PREF_ROWS, ROWS),
            { getString(R.string.session_exited, it) }, { changed() }, pipes)
        _sessions.add(session)
        if (!foreground) {
            try {
                startForegroundService(Intent(this, SessionService::class.java))
            } catch (e: IllegalStateException) {
                /* From the background, Android refuses it: the session goes, not the app. */
                _sessions.remove(session)
                session.close()
                throw IOException(getString(R.string.start_background), e)
            }
        }
        changed()
        return session
    }

    /** Forget a session, hanging it up if it still runs. */
    fun remove(session: Session) {
        session.close()
        session.listener = null
        _sessions.remove(session)
        if (_sessions.isEmpty() && foreground) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            foreground = false
            stopSelf()
        }
        changed()
    }

    private fun changed() {
        if (foreground)
            getSystemService(NotificationManager::class.java).notify(NOTIFICATION, notification())
        for (l in listeners.toList()) l.sessionsChanged()
    }

    private fun notification(): Notification {
        val n = _sessions.size
        val intent = PendingIntent.getActivity(this, 0,
            Intent(this, TerminalActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(resources.getQuantityString(R.plurals.sessions_open, n, n))
            .setContentIntent(intent)
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val CHANNEL = "sessions"
        private const val NOTIFICATION = 1
        private const val COLUMNS = 80
        private const val ROWS = 24
    }
}
