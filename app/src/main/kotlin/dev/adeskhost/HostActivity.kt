package dev.adeskhost

import android.Manifest
import android.app.Activity
import android.app.NotificationManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.widget.Button
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.text.DateFormat
import java.util.Date
import java.util.UUID
import kotlin.math.roundToInt
import rikka.shizuku.Shizuku

class HostActivity : Activity() {
    private lateinit var scroll: ScrollView
    private lateinit var content: LinearLayout
    private val approvals by lazy { ApprovalStorage.open(this) }
    private val resolutions by lazy { ResolutionStorage(this) }
    private var screen = HostScreen()
    private var selection = Remember.NEVER
    private var requestedTransport = Transport.VNC
    private var shownRequest: UUID? = null
    private var localMessage: String? = null
    private var shizukuMessage = false
    private var resumed = false
    private var startAfterPermission = false
    private val shizukuPermission = Shizuku.OnRequestPermissionResultListener { request, grant ->
        if (request == SHIZUKU_PERMISSION && !isFinishing) {
            if (grant == PackageManager.PERMISSION_GRANTED) {
                shizukuMessage = false
                localMessage = null
                if (resumed) beginHosting() else startAfterPermission = true
            } else {
                showShizukuSetup(ShizukuSetup.PERMISSION)
            }
        }
    }
    private val observer: (HostScreen) -> Unit = {
        screen = it
        if (it.viewer.pending?.id != shownRequest) {
            shownRequest = it.viewer.pending?.id
            selection = Remember.NEVER
        }
        render()
    }
    private val refreshApprovals = object : Runnable {
        override fun run() {
            if (approvals.current() != displayedApprovals) render()
            scroll.postDelayed(this, 1_000)
        }
    }
    private var displayedApprovals = emptyList<Approval>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestedTransport = Transport.entries.getOrElse(savedInstanceState?.getInt("requestedTransport") ?: 0) { Transport.VNC }
        scroll = ScrollView(this).apply {
            isFillViewport = true
            setBackgroundColor(BACKGROUND)
            setOnApplyWindowInsetsListener { view, windowInsets ->
                val insets = windowInsets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                view.setPadding(insets.left, insets.top, insets.right, insets.bottom)
                windowInsets
            }
        }
        content = column().apply { setPadding(dp(24), dp(25), dp(24), dp(28)) }
        scroll.addView(content)
        setContentView(scroll)
        Shizuku.addRequestPermissionResultListener(shizukuPermission)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putInt("requestedTransport", requestedTransport.ordinal)
        super.onSaveInstanceState(outState)
    }

    override fun onStart() {
        super.onStart()
        HostUi.observe(observer)
        scroll.postDelayed(refreshApprovals, 1_000)
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        if (startAfterPermission) {
            startAfterPermission = false
            beginHosting()
        }
    }

    override fun onPause() {
        resumed = false
        super.onPause()
    }

    override fun onStop() {
        scroll.removeCallbacks(refreshApprovals)
        HostUi.remove(observer)
        super.onStop()
    }

    override fun onDestroy() {
        Shizuku.removeRequestPermissionResultListener(shizukuPermission)
        super.onDestroy()
    }

    private fun render() {
        content.removeAllViews()
        val heading = TextView(this).apply {
            setText(R.string.app_name)
            textSize = 36f
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            setTextColor(INK)
            setAccessibilityHeading(true)
        }
        content.addView(heading)
        content.addView(text(getString(R.string.app_version, BuildConfig.VERSION_NAME), 14f, MUTED))
        val hosting = screen.vnc.address != null || screen.web.address != null
        val status = when {
            hosting -> "Hosting"
            screen.vnc.starting || screen.web.starting -> "Starting"
            else -> "Hosting is off"
        }
        content.addView(text(status, 17f, if (hosting) ACCENT else MUTED))
        content.button("Logs") { startActivity(Intent(this, LogsActivity::class.java)) }

        val pending = screen.viewer.pending
        if (pending != null) {
            card("${pending.transport.label} connection request") {
                addView(text(pending.viewer.username, 21f, INK).apply {
                    setTextDirection(View.TEXT_DIRECTION_FIRST_STRONG_LTR)
                })
                addView(text(pending.viewer.ip, 16f, MUTED))
                addView(text("Remember this username and IP address", 15f, MUTED))
                val choices = RadioGroup(context)
                for (duration in Remember.entries) {
                    val radio = RadioButton(context).apply {
                        id = View.generateViewId()
                        text = duration.label
                        setTextColor(INK)
                        isChecked = duration == selection
                        buttonTintList = ColorStateList.valueOf(ACCENT)
                        setOnClickListener { selection = duration }
                    }
                    choices.addView(radio)
                }
                addView(choices)
                button("Approve", primary = true) {
                    command(HostService.APPROVE, pending.id, selection)
                }
                button("Deny") { command(HostService.DENY, pending.id) }
            }
        }

        card("Desktop resolution") {
            addView(text("Applies on the next connection.", 15f, MUTED))
            val selected = resolutions.selected
            val choices = RadioGroup(context)
            for (resolution in DesktopResolution.entries) {
                choices.addView(RadioButton(context).apply {
                    id = View.generateViewId()
                    text = resolution.label
                    isChecked = resolution == selected
                    minHeight = dp(48)
                    setTextColor(INK)
                    buttonTintList = ColorStateList.valueOf(ACCENT)
                    setOnClickListener { resolutions.selected = resolution }
                })
            }
            addView(choices)
        }

        endpointCard(Transport.VNC, screen.vnc)
        endpointCard(Transport.WEB, screen.web)

        if (HostCertificate(this).export() != null) {
            card("Viewer certificate") {
                addView(text("Export the public certificate to verify this host in TigerVNC.", 16f, MUTED))
                button("Export certificate") {
                    @Suppress("DEPRECATION")
                    startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT)
                        .addCategory(Intent.CATEGORY_OPENABLE)
                        .setType("application/x-pem-file")
                        .putExtra(Intent.EXTRA_TITLE, "ADeskHost-ca.pem"), EXPORT)
                }
            }
        }

        displayedApprovals = approvals.current()
        card("Remembered access") {
            if (displayedApprovals.isEmpty()) addView(text("No connections remembered", 16f, MUTED))
            for (approval in displayedApprovals) {
                addView(text(approval.viewer.username, 19f, INK))
                val time = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
                    .format(Date(approval.expiresAt))
                addView(text("${approval.viewer.ip} · Expires $time", 15f, MUTED))
                button("Forget ${approval.viewer.username}") {
                    approvals.forget(approval.viewer)
                    render()
                }
            }
        }
    }

    private fun endpointCard(transport: Transport, state: EndpointScreen) {
        val web = transport == Transport.WEB
        card(if (web) "Web viewer" else "VNC") {
            val endpoint = state.address
            if (endpoint != null) {
                addView(text(endpoint, 19f, INK).apply {
                    typeface = Typeface.MONOSPACE
                    setTextIsSelectable(true)
                })
                button(if (web) "Copy viewer URL" else "Copy address") {
                    getSystemService(ClipboardManager::class.java)
                        .setPrimaryClip(ClipData.newPlainText(if (web) "Web viewer URL" else "VNC address", endpoint))
                }
                val viewer = screen.viewer.active
                if (viewer != null && screen.viewer.transport == transport) {
                    addView(text("Connected", 16f, ACCENT))
                    addView(text(viewer.username, 20f, INK))
                    addView(text(viewer.ip, 15f, MUTED))
                    button("Disconnect") { command(HostService.DISCONNECT) }
                } else if (screen.viewer.preparingDesktop && screen.viewer.transport == transport) {
                    addView(text("Starting external desktop", 16f, MUTED))
                    button("Cancel connection") { command(HostService.DISCONNECT) }
                } else if (screen.viewer.negotiating && screen.viewer.transport == transport) {
                    addView(text("Viewer is connecting", 16f, MUTED))
                } else if (screen.viewer.pending == null && screen.viewer.message == null) {
                    addView(text("Waiting for a viewer", 16f, MUTED))
                }
            } else if (!state.starting) {
                addView(text(if (web) "Open this phone’s desktop in a browser on the same Wi-Fi network."
                    else "Connect this device and your VNC viewer to the same trusted Wi-Fi network.", 16f, MUTED))
            }
            val viewerMessage = if (screen.viewer.transport == transport) screen.viewer.message else null
            val permissionMessage = if (requestedTransport == transport) localMessage else null
            val networkMessage = if (requestedTransport == transport) screen.message else null
            (permissionMessage ?: state.message ?: viewerMessage ?: networkMessage)?.let {
                addView(text(it, 16f, MUTED))
            }
            if (state.starting || endpoint != null) {
                button(if (web) "Stop web server" else "Stop hosting") {
                    command(if (web) HostService.WEB_STOP else HostService.STOP)
                }
            } else {
                button(if (web) "Start web server" else "Start hosting", primary = true) { startHosting(transport) }
                if (permissionMessage != null) {
                    if (shizukuMessage) button("Open Shizuku") {
                        val app = packageManager.getLaunchIntentForPackage("moe.shizuku.privileged.api")
                        startActivity(app ?: Intent(Intent.ACTION_VIEW, Uri.parse("https://shizuku.rikka.app/guide/setup/")))
                    } else button("Open app settings") {
                        startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
                    }
                }
            }
        }
    }

    private fun startHosting(transport: Transport) {
        requestedTransport = transport
        localMessage = null
        shizukuMessage = false
        val permissions = listOf(HostService.LOCAL_PERMISSION, Manifest.permission.POST_NOTIFICATIONS)
            .filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (permissions.isNotEmpty()) {
            @Suppress("DEPRECATION")
            requestPermissions(permissions.toTypedArray(), PERMISSIONS)
        } else {
            beginHosting()
        }
    }

    private fun beginHosting() {
        val setup = ShizukuSetup.check()
        if (setup != null) {
            if (setup == ShizukuSetup.PERMISSION && runCatching {
                    if (Shizuku.shouldShowRequestPermissionRationale()) false else {
                        Shizuku.requestPermission(SHIZUKU_PERMISSION)
                        true
                    }
                }.getOrDefault(false)) return
            showShizukuSetup(setup)
            return
        }
        if (!getSystemService(NotificationManager::class.java).areNotificationsEnabled()) {
            localMessage = "Allow notifications to keep the hosting controls available."
            render()
            return
        }
        val action = if (requestedTransport == Transport.WEB) HostService.WEB_START else HostService.START
        startForegroundService(Intent(this, HostService::class.java).setAction(action))
    }

    private fun showShizukuSetup(setup: ShizukuSetup) {
        HostLogs.app.add(HostEvent.DESKTOP_SETUP_NEEDED, requestedTransport)
        shizukuMessage = true
        localMessage = setup.message
        render()
    }

    @Deprecated("Uses the platform permissions callback.")
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        @Suppress("DEPRECATION")
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != PERMISSIONS) return
        if (checkSelfPermission(HostService.LOCAL_PERMISSION) != PackageManager.PERMISSION_GRANTED) {
            localMessage = "Allow local network access to accept VNC connections."
            render()
        } else {
            beginHosting()
        }
    }

    @Deprecated("Uses the platform document picker callback.")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != EXPORT || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        val saved = runCatching {
            val certificate = checkNotNull(HostCertificate(this).export())
            checkNotNull(contentResolver.openOutputStream(uri)).use { it.write(certificate) }
        }.isSuccess
        Toast.makeText(this, if (saved) "Certificate exported" else "Could not export the certificate", Toast.LENGTH_SHORT).show()
    }

    private fun command(action: String, request: UUID? = null, remember: Remember? = null) {
        startService(Intent(this, HostService::class.java).setAction(action).apply {
            request?.let { putExtra(HostService.REQUEST_ID, it.toString()) }
            remember?.let { putExtra(HostService.REMEMBER, it.ordinal) }
        })
    }

    private fun card(title: String, fill: LinearLayout.() -> Unit) {
        val card = column().apply {
            background = shape(SURFACE, 20)
            setPadding(dp(18), dp(16), dp(18), dp(12))
            addView(text(title, 20f, INK).apply {
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setAccessibilityHeading(true)
            })
            fill()
        }
        content.addView(card, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(18) })
    }

    private fun LinearLayout.button(label: String, primary: Boolean = false, click: () -> Unit) {
        val action = Button(context).apply {
            text = label
            isAllCaps = false
            textSize = 16f
            setTextColor(if (primary) BACKGROUND else INK)
            gravity = Gravity.CENTER
            setPadding(dp(18), dp(8), dp(18), dp(8))
            minHeight = dp(48)
            background = RippleDrawable(ColorStateList.valueOf(0x3087aa98),
                shape(if (primary) ACCENT else CONTROL, 12), null)
            setOnClickListener { click() }
        }
        addView(action, LinearLayout.LayoutParams(-1, -2).apply {
            topMargin = dp(10)
            bottomMargin = dp(2)
        })
    }

    private fun text(value: String, size: Float, color: Int) = TextView(this).apply {
        text = value
        textSize = size
        setTextColor(color)
        setPadding(0, dp(4), 0, dp(4))
    }

    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

    private fun shape(color: Int, corner: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(corner).toFloat()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()

    companion object {
        private const val PERMISSIONS = 41
        private const val EXPORT = 42
        private const val SHIZUKU_PERMISSION = 43
        private val BACKGROUND = Color.rgb(16, 26, 23)
        private val SURFACE = Color.rgb(27, 44, 37)
        private val CONTROL = Color.rgb(48, 72, 61)
        private val ACCENT = Color.rgb(184, 224, 203)
        private val INK = Color.rgb(237, 245, 240)
        private val MUTED = Color.rgb(180, 203, 190)
    }
}
