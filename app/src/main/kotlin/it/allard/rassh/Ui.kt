package it.allard.rassh

import android.app.Activity
import android.app.AlertDialog
import android.app.Application
import android.app.Dialog
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.ContentProviderClient
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.res.AssetFileDescriptor
import android.content.res.Configuration
import android.database.SQLException
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.StateListDrawable
import android.net.Uri
import android.os.BadParcelableException
import android.os.Bundle
import android.os.IBinder
import android.os.NetworkOnMainThreadException
import android.os.OperationCanceledException
import android.os.ParcelFileDescriptor
import android.os.RemoteException
import android.os.SystemClock
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.text.InputType
import android.view.LayoutInflater
import android.view.MenuItem
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.Window
import android.view.WindowInsets
import android.view.WindowManager.LayoutParams
import android.view.inputmethod.EditorInfo
import android.view.inspector.WindowInspector
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import java.io.IOException
import kotlin.math.abs

const val EXTRA_SESSION = "it.allard.rassh.SESSION"
const val EXTRA_OPENED = "it.allard.rassh.OPENED"
const val EXTRA_HOST = "it.allard.rassh.HOST"
const val SHELL = "/system/bin/sh"

/** Pad a root view for the system bars, the display cutout and the keyboard. */
fun View.padForInsets() {
    setOnApplyWindowInsetsListener { v, insets ->
        val i = insets.getInsets(WindowInsets.Type.systemBars() or
            WindowInsets.Type.displayCutout() or WindowInsets.Type.ime())
        v.setPadding(i.left, i.top, i.right, i.bottom)
        WindowInsets.CONSUMED
    }
}

/*
 * Hide the windows of apps allowed to display over other apps while this
 * screen shows, under its dialogs as well: one letting touches through,
 * a prompt drawn faint over a Delete or the host key removal, could lead
 * the taps meant for it. Accessibility overlays are not hidden.
 */
fun Activity.hideOverlays() {
    window.setHideOverlayWindows(true)
}

/*
 * Keep the theme a screen starts with, to call from attachBaseContext().
 * One that is not recreated when the phone turns dark or light, see the
 * manifest, would otherwise draw what it adds later, rows and dialogs, in
 * the colors of the new theme on the background of the old one.
 */
fun Activity.keepTheme(base: Context) =
    applyOverrideConfiguration(Configuration().apply { uiMode = base.resources.configuration.uiMode })

/** A color of the current theme, light or dark like the phone. */
fun Context.themeColor(attr: Int): Int {
    val a = obtainStyledAttributes(intArrayOf(attr))
    try {
        return a.getColor(0, 0)
    } finally {
        a.recycle()
    }
}

/*
 * Drawn behind a row, a key or a text selected, the accent color faint
 * enough to read them on: in full, as Android has it for a row, it hides
 * the light text of the dark theme.
 */
fun Context.selectedColor(): Int = themeColor(android.R.attr.colorAccent) and 0xffffff or SELECTED_ALPHA

private const val SELECTED_ALPHA = 0x66 shl 24

/** A single line field for a file name or path, without suggestions. */
fun Context.pathField(text: String): EditText {
    val field = EditText(this)
    field.isSingleLine = true
    field.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI or
        InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
    /* Host names, users and paths are no words for the keyboard to learn. */
    field.imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
    field.setText(text)
    return field
}

/** Views stacked and padded like the text of a dialog. */
fun Context.dialogLayout(vararg views: View): LinearLayout {
    val layout = LinearLayout(this)
    layout.orientation = LinearLayout.VERTICAL
    val pad = (resources.displayMetrics.density * DIALOG_PADDING).toInt()
    layout.setPadding(pad, pad / 2, pad, 0)
    for (v in views) layout.addView(v)
    return layout
}

private const val DIALOG_PADDING = 20

fun Context.toast(message: String) {
    Toast.makeText(this, message, Toast.LENGTH_LONG).show()
}

/** message in a dialog, a toast cuts it short after two lines, or a toast once the screen is gone. */
fun Activity.sayInFull(message: String) {
    if (isDestroyed) applicationContext.toast(message)
    else AlertDialog.Builder(this).setMessage(message).setPositiveButton(android.R.string.ok, null).open()
}

/*
 * A dialog telling that title runs, to dismiss once it ends, closed with
 * the screen as well. Back closes it, what runs goes on.
 */
fun Activity.busy(title: Int): AlertDialog {
    val bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal)
    bar.isIndeterminate = true
    val builder = AlertDialog.Builder(this).setTitle(title).setView(dialogLayout(bar))
    /* A fingerprint prompt outlives a screen recreated meanwhile, as by a theme change: none to show it on. */
    if (isDestroyed || isFinishing) return builder.create()
    val dialog = builder.open()
    dialog.setCanceledOnTouchOutside(false)
    dismissWithScreen(dialog) {}
    return dialog
}

/* Open the document picker, which a phone may have disabled. */
fun Activity.pick(intent: Intent, request: Int) {
    try {
        startActivityForResult(intent, request)
    } catch (_: ActivityNotFoundException) {
        toast(getString(R.string.no_picker))
    }
}

/*
 * A document provider may answer the picker or createDocument() with a
 * file: Uri, which the app would open with its own rights, onto its own
 * files: only content: ones are opened. An item of a picker's answer may
 * have no Uri at all.
 */
fun isDocument(uri: Uri?): Boolean = uri?.scheme == ContentResolver.SCHEME_CONTENT

/* Whether all the Uris a picker returned are documents, saying so when not. */
fun Context.onlyDocuments(data: Intent): Boolean {
    val picked = data.clipData?.let { c -> (0 until c.itemCount).map { c.getItemAt(it).uri } }.orEmpty()
    if ((listOfNotNull(data.data) + picked).all(::isDocument)) return true
    toast(getString(R.string.not_document))
    return false
}

/* When a screen or a dialog last opened, a dialog, a menu or a drop-down last closed, or switched() was last called. */
private var switchedAt = 0L

/** To call when a tap closes a screen, or a bar that never took the focus, or has a list show something else. */
fun switched() {
    switchedAt = SystemClock.uptimeMillis()
}

/* The window from which a menu or a drop-down took the focus, while that one is up. */
private var covered: IBinder? = null

/* The menu or drop-down up in the window of this view closes, if there is one. */
private fun View.uncovered() {
    if (covered != windowToken) return
    switched()
    covered = null
}

/*
 * To call when the window of decor gets or loses the focus, as a drop-down
 * does not tell when it opens or closes. It is a window within that one
 * and takes the focus, unlike the handles of a selection.
 */
private fun focusChanged(decor: View, hasFocus: Boolean) {
    if (hasFocus) return decor.uncovered()
    val menu = WindowInspector.getGlobalWindowViews().find {
        val p = it.layoutParams as LayoutParams
        p.token == decor.windowToken && p.flags and LayoutParams.FLAG_NOT_FOCUSABLE == 0
    } ?: return
    covered = decor.windowToken
    /* The focus may go on to a dialog or to another app instead of coming back. */
    menu.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(v: View) {}
        override fun onViewDetachedFromWindow(v: View) = decor.uncovered()
    })
}

/**
 * Whether a tap on this view that began at downAt is the second of a double
 * tap that opened or closed something: it was not meant for what is there
 * now. It may come before the focus is back.
 */
fun View.isSecondTap(downAt: Long): Boolean =
    covered == windowToken && !hasWindowFocus() || downAt - switchedAt < ViewConfiguration.getDoubleTapTimeout()

/**
 * Whether an entry of a menu of this window is picked by such a second
 * tap, which may come before the menu closes. To ask at each pick.
 */
fun View.isSecondPick(): Boolean {
    if (SystemClock.uptimeMillis() - switchedAt < ViewConfiguration.getDoubleTapTimeout()) return true
    /* The menu closes now, unless this is an icon of the toolbar. */
    uncovered()
    return false
}

/** A screen of the app, on which such a second tap does nothing. */
abstract class Screen : Activity() {
    private var downY = 0f

    override fun dispatchTouchEvent(e: MotionEvent): Boolean {
        if (e.actionMasked == MotionEvent.ACTION_DOWN) downY = e.y
        if (e.actionMasked == MotionEvent.ACTION_UP && isTap(e) && window.decorView.isSecondTap(e.downTime))
            e.action = MotionEvent.ACTION_CANCEL
        return super.dispatchTouchEvent(e)
    }

    /* Not a scroll or a long press: they go on, however early they began. */
    private fun isTap(e: MotionEvent): Boolean =
        abs(e.y - downY) <= ViewConfiguration.get(this).scaledTouchSlop &&
            e.eventTime - e.downTime < ViewConfiguration.getLongPressTimeout()

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        focusChanged(window.decorView, hasFocus)
    }

    /* A tap in the file picker closed it, unlike Back. */
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode == RESULT_OK) switched()
    }

    override fun onMenuItemSelected(featureId: Int, item: MenuItem): Boolean =
        window.decorView.isSecondPick() || super.onMenuItemSelected(featureId, item)

    /* Called by startActivity() too. A second tap would press what the other screen has there. */
    override fun startActivityForResult(intent: Intent, requestCode: Int, options: Bundle?) {
        super.startActivityForResult(intent, requestCode, options)
        switched()
    }
}

/** Show the dialog. Such a second tap neither opens it once more nor answers or closes it unread. */
fun AlertDialog.Builder.open(): AlertDialog {
    val dialog = show()
    switched()
    val window = dialog.window ?: return dialog
    val callback = window.callback
    window.callback = object : Window.Callback by callback {
        private var ignored = false

        /* All of the gesture: a button takes a tap that slips. */
        override fun dispatchTouchEvent(e: MotionEvent): Boolean {
            if (e.actionMasked == MotionEvent.ACTION_DOWN) ignored = window.decorView.isSecondTap(e.eventTime)
            return ignored || callback.dispatchTouchEvent(e)
        }

        override fun onWindowFocusChanged(hasFocus: Boolean) {
            callback.onWindowFocusChanged(hasFocus)
            focusChanged(window.decorView, hasFocus)
        }

        override fun onDetachedFromWindow() {
            callback.onDetachedFromWindow()
            /* Not behind another screen, as at the end of a transfer. */
            if (window.decorView.windowVisibility == View.VISIBLE) switched()
        }
    }
    return dialog
}

/**
 * A screen that shows the keyboard again when it is recreated with it
 * up, for another theme for one, which Android 17 no longer does itself.
 */
abstract class KeyboardActivity : Screen() {
    private var keyboard = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        keyboard = savedInstanceState?.getBoolean(STATE_KEYBOARD) == true
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_KEYBOARD, window.decorView.rootWindowInsets?.isVisible(WindowInsets.Type.ime()) == true)
    }

    /* Once it has the focus, the view that had it is the one the keyboard is for. */
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus || !keyboard) return
        keyboard = false
        window.insetsController?.show(WindowInsets.Type.ime())
    }

    private companion object {
        const val STATE_KEYBOARD = "keyboard"
    }
}

/** A binding to the session service, connected is called once it is up. */
class ServiceBinding(
    private val activity: Activity,
    private val connected: (SessionService) -> Unit,
) : ServiceConnection {
    var service: SessionService? = null
        private set

    fun bind() {
        activity.bindService(Intent(activity, SessionService::class.java), this, Context.BIND_AUTO_CREATE)
    }

    fun unbind() {
        activity.unbindService(this)
        service = null
    }

    override fun onServiceConnected(name: ComponentName, binder: IBinder) {
        val s = (binder as SessionService.LocalBinder).service
        service = s
        connected(s)
    }

    override fun onServiceDisconnected(name: ComponentName) {
        service = null
    }
}

/** A list of title and subtitle pairs. */
class TwoLineAdapter(private val context: Context) : BaseAdapter() {
    var items: List<Pair<String, CharSequence>> = emptyList()
        set(value) {
            field = value
            notifyDataSetChanged()
        }

    override fun getCount(): Int = items.size

    override fun getItem(position: Int): Pair<String, CharSequence> = items[position]

    override fun getItemId(position: Int): Long = position.toLong()

    /* The row shown as held, or -1. */
    var held = -1
        set(value) {
            field = value
            notifyDataSetChanged()
        }

    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
        val v = convertView
            ?: LayoutInflater.from(context).inflate(android.R.layout.simple_list_item_2, parent, false).apply {
                background = StateListDrawable().apply {
                    addState(intArrayOf(android.R.attr.state_activated), ColorDrawable(context.selectedColor()))
                }
            }
        v.isActivated = position == held
        v.findViewById<TextView>(android.R.id.text1).text = items[position].first
        v.findViewById<TextView>(android.R.id.text2).text = items[position].second
        return v
    }
}

/*
 * Whether e is a failure of a file or a content provider. A provider in
 * another app may also refuse with exceptions Android passes back from
 * it, see readExceptionFromParcel() in DatabaseUtils and
 * createExceptionOrNull() in Parcel, for a revoked permission, a mode it
 * does not support or its own database failing, and a cursor it fills
 * with a blob for a name makes getString() fail as well. Uncaught in a
 * thread, those would end the app and its sessions. Android passes back
 * NullPointerException too, ServiceSpecificException, hidden from apps,
 * and a plain RuntimeException from a provider writing its replies
 * itself: left out, they would hide bugs of the app.
 */
fun isFileError(e: Exception): Boolean =
    e is IOException || e is SecurityException || e is IllegalArgumentException ||
        e is IllegalStateException || e is UnsupportedOperationException || e is SQLException ||
        e is OperationCanceledException || e is BadParcelableException || e is NetworkOnMainThreadException

/*
 * What to tell of a failure. A provider, a cipher or the Keystore may
 * throw without a message, which is no reason to say "null", nor to take
 * it for a success.
 */
val Throwable.reason: String
    get() = message ?: cause?.message ?: toString()

/*
 * A document the picker made to save into is empty, an existing one
 * picked to be replaced may not be: it is only removed once written to.
 */
fun Context.isEmptyDocument(uri: Uri): Boolean =
    try {
        documentColumn(uri, OpenableColumns.SIZE) == "0"
    } catch (_: Exception) {
        false
    }

/*
 * What the provider of uri tells of it in column, null when nothing. Not
 * with ContentResolver.query(), which holds the provider as stable, see
 * DocumentDescriptor.
 */
@Throws(IOException::class)
fun Context.documentColumn(uri: Uri, column: String): String? =
    try {
        contentResolver.acquireUnstableContentProviderClient(uri)?.use { provider ->
            provider.query(uri, arrayOf(column), null, null, null)?.use {
                /* A provider may answer with other columns too. */
                val i = it.getColumnIndex(column)
                if (i >= 0 && it.moveToFirst()) it.getString(i) else null
            }
        }
    } catch (e: RemoteException) {
        throw IOException(getString(R.string.storage_ended), e)
    }

/*
 * A document open. Its provider is held until it is closed, or Android
 * could freeze or end the storage app in the middle of a transfer. Not
 * as ContentResolver holds it, stable: Android then ends the app, with
 * its sessions, along with a storage app that dies.
 */
private class DocumentDescriptor(fd: ParcelFileDescriptor, private val provider: ContentProviderClient,
    private val uri: Uri, private val ended: String) : ParcelFileDescriptor(fd) {
    /* Its input stream calls checkError() at the end then: a pipe also ends with the app writing into it. */
    override fun canDetectErrors(): Boolean = super.canDetectErrors() || statSize < 0

    override fun checkError() {
        if (super.canDetectErrors()) super.checkError()
        try {
            if (statSize < 0) provider.getType(uri)
        } catch (e: RemoteException) {
            throw IOException(ended, e)
        } catch (_: RuntimeException) {
            /* Refused, but by an app still there. */
        }
    }

    override fun close() {
        try {
            super.close()
        } finally {
            provider.close()
        }
    }
}

/* Open the document at uri, see DocumentDescriptor. */
@Throws(IOException::class)
fun Context.openDocument(uri: Uri, mode: String): AssetFileDescriptor {
    val provider = contentResolver.acquireUnstableContentProviderClient(uri)
    var opened: AssetFileDescriptor? = null
    try {
        val fd = provider?.openAssetFile(uri, mode) ?: throw IOException(getString(R.string.error_cannot_open))
        opened = AssetFileDescriptor(DocumentDescriptor(fd.parcelFileDescriptor, provider, uri, getString(R.string.storage_ended)),
            fd.startOffset, fd.declaredLength)
        return opened
    } catch (e: RemoteException) {
        throw IOException(getString(R.string.storage_ended), e)
    } finally {
        if (opened == null) provider?.close()
    }
}

/*
 * Create a document in folder, null when its provider makes none. One of
 * another provider is refused, a hostile storage app could name any file
 * the app may write to, all those of shared storage with All files access.
 */
@Throws(IOException::class)
fun Context.createDocument(folder: Uri, type: String, name: String): Uri? =
    contentResolver.acquireUnstableContentProviderClient(folder)?.use {
        /*
         * An app answering the folder picker with no document provider
         * behind it gives no reply, which Android reads as a
         * NullPointerException, which would end the app.
         */
        try {
            DocumentsContract.createDocument(ContentResolver.wrap(it), folder, type, name)
        } catch (_: NullPointerException) {
            null
        }
    }?.takeIf { isDocument(it) && it.authority == folder.authority }

/*
 * The size and the time of the last change in ns of the file afd is,
 * when a whole regular file, null for a pipe or a part of a file.
 */
fun wholeFile(afd: AssetFileDescriptor): Pair<Long, Long>? {
    if (afd.startOffset != 0L || afd.declaredLength != AssetFileDescriptor.UNKNOWN_LENGTH) return null
    return try {
        val st = Os.fstat(afd.fileDescriptor)
        if (!OsConstants.S_ISREG(st.st_mode)) null
        else Pair(st.st_size, st.st_mtim.tv_sec * 1_000_000_000 + st.st_mtim.tv_nsec)
    } catch (_: ErrnoException) {
        null
    }
}

/* The same for the document at uri, null as well when it cannot be opened. */
fun Context.wholeFile(uri: Uri): Pair<Long, Long>? = try {
    openDocument(uri, "r").use { wholeFile(it) }
} catch (e: Exception) {
    if (!isFileError(e)) throw e
    null
}

/* Not every provider deletes, the file is then left as it is. */
fun Context.deleteDocument(uri: Uri) {
    try {
        contentResolver.acquireUnstableContentProviderClient(uri)?.use {
            DocumentsContract.deleteDocument(ContentResolver.wrap(it), uri)
        }
    } catch (_: Exception) {
    }
}

/*
 * An intent for the screen of session. Ids start again in a new process,
 * a screen restored there must not take another session of the same id:
 * the opening time tells them apart.
 */
fun Intent.forSession(session: Session): Intent =
    putExtra(EXTRA_SESSION, session.id).putExtra(EXTRA_OPENED, session.opened)

/*
 * Call dismissed once dialog is gone, also when the screen goes, recreated
 * or finished: Android then only takes its window away, and the cleanup
 * after what it asked would never run. dismissed runs after the screen is
 * destroyed then, isDestroyed tells.
 */
fun Activity.dismissWithScreen(dialog: Dialog, dismissed: () -> Unit) {
    val watch = object : Application.ActivityLifecycleCallbacks {
        override fun onActivityPreDestroyed(activity: Activity) {
            if (dialog.isShowing) dialog.dismiss()
        }

        override fun onActivityCreated(activity: Activity, state: Bundle?) {}
        override fun onActivityStarted(activity: Activity) {}
        override fun onActivityResumed(activity: Activity) {}
        override fun onActivityPaused(activity: Activity) {}
        override fun onActivityStopped(activity: Activity) {}
        override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) {}
        override fun onActivityDestroyed(activity: Activity) {}
    }
    registerActivityLifecycleCallbacks(watch)
    dialog.setOnDismissListener {
        unregisterActivityLifecycleCallbacks(watch)
        dismissed()
    }
}
