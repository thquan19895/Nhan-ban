package top.niunaijun.blackboxa.app.sync

import android.app.Activity
import android.app.Application
import android.content.Context
import android.graphics.Color
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Display
import android.view.Gravity
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.Window
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.io.DataInputStream
import java.io.DataOutputStream
import java.lang.ref.WeakReference
import java.util.concurrent.Executors
import kotlin.math.abs
import top.niunaijun.blackbox.BlackBoxCore

/**
 * Chạy bên trong tiến trình của app được nhân bản.
 * Bản 0 gửi thao tác chạm qua socket nội bộ, bản 1 nhận và phát lại.
 */
object SyncManager {
    private const val TAG = "NhanBanSync"
    private const val MASTER = 0
    private const val FOLLOWER = 1
    private const val MAX_POINTERS = 10

    private const val PREFS = "nhanban_sync"
    private const val KEY_ENABLED = "enabled"
    private const val BUTTON_TAG = "nhanban_sync_button"
    private const val BAR_TAG = "nhanban_switch_bar"
    private const val SHOWN_COPIES = 2

    /** Bật/tắt theo từng app, mặc định tắt. */
    @Volatile private var enabled = false
    private var serverStarted = false
    private var gridServerStarted = false
    private const val GRID_COPIES = 3
    private const val ACTION_BACK = -100

    private val main = Handler(Looper.getMainLooper())
    private val sender = Executors.newSingleThreadExecutor()
    private var started = false
    private var current = WeakReference<Activity>(null)

    // Chỉ dùng trên luồng sender
    private var socket: LocalSocket? = null
    private var output: DataOutputStream? = null
    private var connected: Boolean? = null

    /** x, y: tỉ lệ theo cửa sổ. ax, ay: tỉ lệ theo thành phần được chạm. */
    private class Pointer(val id: Int, val x: Float, val y: Float, val ax: Float, val ay: Float)

    private class Touch(
        val action: Int,
        val downTime: Long,
        val eventTime: Long,
        val anchor: ViewAnchor.Id?,
        val pointers: List<Pointer>
    )

    private const val MAX_DEPTH = 64

    // Chỉ dùng trên luồng chính của bản phụ, giữ nguyên trong suốt một thao tác
    private var targetBox: ViewAnchor.Box? = null
    private var skipGesture = false

    fun init(application: Application?, processName: String?, userId: Int) {
        if (application == null || processName == null) return
        if (userId < 0 || userId >= GRID_COPIES) return
        if (started) return
        started = true

        // Mỗi tiến trình của bản 0 nối với đúng tiến trình tương ứng của bản 1
        val socketName = "nhanban_sync_$processName"
        if (userId == MASTER) {
            enabled = application.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getBoolean(KEY_ENABLED, false)
        }

        application.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityResumed(activity: Activity) {
                current = WeakReference(activity)
                @Suppress("DEPRECATION")
                val displayId = activity.windowManager.defaultDisplay.displayId
                if (displayId != Display.DEFAULT_DISPLAY) {
                    // Đang nằm trong lưới: nhận thao tác từ màn hình lưới
                    if (!gridServerStarted) {
                        gridServerStarted = true
                        val gridName = "nhanban_grid_${application.packageName}_$userId"
                        startServer(application, gridName, null) { gridServerStarted = false }
                    }
                } else {
                    showSwitcher(application, activity, userId)
                    if (userId == MASTER) {
                        hook(application, activity, socketName)
                        showButton(application, activity)
                    } else if (userId == FOLLOWER && !serverStarted) {
                        serverStarted = true
                        startServer(application, socketName, "Đồng bộ: bản phụ sẵn sàng") { serverStarted = false }
                    }
                }
            }
            override fun onActivityDestroyed(activity: Activity) {
                if (current.get() === activity) current = WeakReference<Activity>(null)
            }
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
            override fun onActivityStarted(activity: Activity) {}
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivityStopped(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
        })
    }

    private fun toast(application: Application, text: String) {
        main.post { Toast.makeText(application, text, Toast.LENGTH_SHORT).show() }
    }

    // ---------- Nút nổi trên bản chính ----------

    private fun showButton(application: Application, activity: Activity) {
        val decor = activity.window.decorView as? ViewGroup ?: return
        val old = decor.findViewWithTag<TextView>(BUTTON_TAG)
        if (old != null) {
            render(old)
            old.bringToFront()
            return
        }
        val density = activity.resources.displayMetrics.density
        val slop = ViewConfiguration.get(activity).scaledTouchSlop
        val button = TextView(activity)
        button.tag = BUTTON_TAG
        button.textSize = 13f
        button.setTextColor(Color.WHITE)
        val padX = (12 * density).toInt()
        val padY = (8 * density).toInt()
        button.setPadding(padX, padY, padX, padY)
        button.elevation = 20 * density
        render(button)

        button.setOnClickListener {
            enabled = !enabled
            application.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_ENABLED, enabled).apply()
            render(button)
            if (enabled) sender.execute { connected = null }
        }

        // Kéo để dời nút, chạm để bật/tắt
        var startX = 0f
        var startY = 0f
        var baseX = 0f
        var baseY = 0f
        var dragging = false
        button.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = event.rawX
                    startY = event.rawY
                    baseX = view.translationX
                    baseY = view.translationY
                    dragging = false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - startX
                    val dy = event.rawY - startY
                    if (abs(dx) > slop || abs(dy) > slop) dragging = true
                    if (dragging) {
                        // Giữ nút luôn nằm trong cửa sổ
                        view.translationX = maxOf(-view.left.toFloat(),
                            minOf(baseX + dx, (decor.width - view.right).toFloat()))
                        view.translationY = maxOf(-view.top.toFloat(),
                            minOf(baseY + dy, (decor.height - view.bottom).toFloat()))
                    }
                }
                MotionEvent.ACTION_UP -> if (!dragging) view.performClick()
            }
            true
        }

        val params = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.END
        )
        params.topMargin = (80 * density).toInt()
        decor.addView(button, params)
    }

    private fun render(button: TextView) {
        button.text = if (enabled) "ĐB: BẬT" else "ĐB: TẮT"
        button.setBackgroundColor(if (enabled) 0xCC00796B.toInt() else 0xCC616161.toInt())
    }

    /** Chạm vào nút ĐB hoặc thanh chuyển bản thì không gửi sang bản phụ. */
    private fun isOnButton(decor: View, x: Float, y: Float): Boolean {
        for (tag in arrayOf(BUTTON_TAG, BAR_TAG)) {
            val view = decor.findViewWithTag<View>(tag) ?: continue
            if (view.visibility != View.VISIBLE) continue
            val box = ViewAnchor.boxOf(view)
            if (x >= box.left && x < box.left + box.width && y >= box.top && y < box.top + box.height) return true
        }
        return false
    }

    // ---------- Thanh chuyển bản ----------

    /** Thanh nút 1, 2 nổi trên mọi bản. Kéo để dời, chạm số để chuyển sang bản đó. */
    private class SwitchBar(context: Context) : LinearLayout(context) {
        private val slop = ViewConfiguration.get(context).scaledTouchSlop
        private var downX = 0f
        private var downY = 0f
        private var baseX = 0f
        private var baseY = 0f
        private var dragging = false

        override fun onInterceptTouchEvent(event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downY = event.rawY
                    baseX = translationX
                    baseY = translationY
                    dragging = false
                }
                MotionEvent.ACTION_MOVE -> if (!dragging &&
                    (abs(event.rawX - downX) > slop || abs(event.rawY - downY) > slop)) {
                    dragging = true
                }
            }
            return dragging
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_MOVE -> if (dragging) {
                    val holder = parent as? View
                    if (holder != null) {
                        // Giữ thanh luôn nằm trong cửa sổ
                        translationX = maxOf(-left.toFloat(),
                            minOf(baseX + event.rawX - downX, (holder.width - right).toFloat()))
                        translationY = maxOf(-top.toFloat(),
                            minOf(baseY + event.rawY - downY, (holder.height - bottom).toFloat()))
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> dragging = false
            }
            return true
        }
    }

    private fun showSwitcher(application: Application, activity: Activity, userId: Int) {
        val decor = activity.window.decorView as? ViewGroup ?: return
        // Đang chia đôi màn hình thì thấy cả hai bản rồi, không cần thanh này
        val splitScreen = Build.VERSION.SDK_INT >= 24 && activity.isInMultiWindowMode
        val visibility = if (splitScreen) View.GONE else View.VISIBLE
        val old = decor.findViewWithTag<View>(BAR_TAG)
        if (old != null) {
            old.visibility = visibility
            old.bringToFront()
            return
        }
        val density = activity.resources.displayMetrics.density
        val bar = SwitchBar(activity)
        bar.tag = BAR_TAG
        bar.orientation = LinearLayout.HORIZONTAL
        bar.elevation = 20 * density
        for (i in 0 until SHOWN_COPIES) {
            val item = TextView(activity)
            item.text = "${i + 1}"
            item.textSize = 16f
            item.gravity = Gravity.CENTER
            item.setTextColor(Color.WHITE)
            val padX = (16 * density).toInt()
            val padY = (8 * density).toInt()
            item.setPadding(padX, padY, padX, padY)
            item.setBackgroundColor(if (i == userId) 0xCC1565C0.toInt() else 0xCC616161.toInt())
            item.setOnClickListener { switchTo(application, userId, i) }
            val itemParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
            itemParams.setMargins(0, 0, (2 * density).toInt(), 0)
            bar.addView(item, itemParams)
        }
        bar.visibility = visibility
        val params = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.END
        )
        params.topMargin = (130 * density).toInt()
        decor.addView(bar, params)
    }

    private fun switchTo(application: Application, userId: Int, target: Int) {
        if (target == userId) return
        val packageName = application.packageName
        Thread {
            try {
                // Bản đã chạy thì đưa lên trước, chưa chạy thì mở mới
                BlackBoxCore.get().launchApk(packageName, target)
            } catch (e: Throwable) {
                Log.e(TAG, "Khong chuyen duoc sang ban ${target + 1}", e)
                toast(application, "Không chuyển được sang bản ${target + 1}")
            }
        }.start()
    }

    // ---------- Bản chính ----------

    private fun hook(application: Application, activity: Activity, socketName: String) {
        val window = activity.window
        val base = window.callback ?: return
        if (base is MirrorCallback) return
        // Thành phần được chạm lúc bắt đầu thao tác
        var anchor: ViewAnchor.Hit? = null
        var mirroring = false
        window.callback = MirrorCallback(base) { event ->
            val decor = window.decorView
            if (decor.width > 0 && decor.height > 0) {
                if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                    val content = decor.findViewById<View>(android.R.id.content)
                    anchor = content?.let { ViewAnchor.find(it, event.getX(0), event.getY(0)) }
                    // Quyết định một lần cho cả thao tác; chạm vào nút nổi thì không gửi
                    mirroring = enabled && !isOnButton(decor, event.getX(0), event.getY(0))
                }
                if (!mirroring) return@MirrorCallback
                val box = anchor?.box
                val pointers = (0 until minOf(event.pointerCount, MAX_POINTERS)).map {
                    val px = event.getX(it)
                    val py = event.getY(it)
                    val x = px / decor.width
                    val y = py / decor.height
                    Pointer(
                        event.getPointerId(it), x, y,
                        if (box != null) (px - box.left) / box.width else x,
                        if (box != null) (py - box.top) / box.height else y
                    )
                }
                val touch = Touch(event.action, event.downTime, event.eventTime, anchor?.id, pointers)
                sender.execute { send(application, socketName, touch) }
            }
        }
    }

    private class MirrorCallback(
        private val base: Window.Callback,
        private val onTouch: (MotionEvent) -> Unit
    ) : Window.Callback by base {
        override fun dispatchTouchEvent(event: MotionEvent): Boolean {
            try {
                onTouch(event)
            } catch (e: Exception) {
                Log.e(TAG, "Loi khi doc thao tac", e)
            }
            return base.dispatchTouchEvent(event)
        }
    }

    private fun send(application: Application, socketName: String, touch: Touch) {
        val isStart = touch.action == MotionEvent.ACTION_DOWN
        if (write(touch)) return
        // Chỉ nối lại khi bắt đầu thao tác mới, tránh gửi nửa thao tác
        if (!isStart) return
        val ok = connect(socketName) && write(touch)
        if (connected != ok) {
            connected = ok
            toast(application, if (ok) "Đã nối với bản 1" else "Chưa thấy bản 1. Hãy mở bản 1 trước")
        }
    }

    private fun connect(socketName: String): Boolean {
        close()
        val s = LocalSocket()
        return try {
            s.connect(LocalSocketAddress(socketName))
            // Chỉ chấp nhận tiến trình cùng ứng dụng
            if (s.peerCredentials.uid != BlackBoxCore.getHostUid()) {
                Log.w(TAG, "Sai uid phia nhan")
                s.close()
                false
            } else {
                socket = s
                output = DataOutputStream(s.outputStream.buffered())
                true
            }
        } catch (e: Exception) {
            Log.d(TAG, "Chua noi duoc: ${e.message}")
            try { s.close() } catch (ignored: Exception) {}
            false
        }
    }

    private fun write(touch: Touch): Boolean {
        val out = output ?: return false
        return try {
            out.writeInt(touch.action)
            out.writeLong(touch.downTime)
            out.writeLong(touch.eventTime)
            val anchor = touch.anchor
            out.writeInt(anchor?.path?.size ?: -1)
            if (anchor != null) {
                for (index in anchor.path) out.writeInt(index)
                out.writeUTF(anchor.className)
            }
            out.writeInt(touch.pointers.size)
            for (p in touch.pointers) {
                out.writeInt(p.id)
                out.writeFloat(p.x)
                out.writeFloat(p.y)
                out.writeFloat(p.ax)
                out.writeFloat(p.ay)
            }
            out.flush()
            true
        } catch (e: Exception) {
            close()
            false
        }
    }

    private fun close() {
        try { socket?.close() } catch (ignored: Exception) {}
        socket = null
        output = null
    }

    // ---------- Bản phụ ----------

    private fun startServer(application: Application, socketName: String, ready: String?, onFail: () -> Unit) {
        val thread = Thread {
            try {
                val server = LocalServerSocket(socketName)
                if (ready != null) toast(application, ready)
                while (true) {
                    val client = server.accept()
                    try {
                        if (client.peerCredentials.uid == BlackBoxCore.getHostUid()) {
                            if (ready != null) toast(application, "Đã nhận kết nối đồng bộ")
                            receive(application, DataInputStream(client.inputStream.buffered()))
                        }
                    } catch (e: Exception) {
                        Log.d(TAG, "Ngat ket noi: ${e.message}")
                    } finally {
                        try { client.close() } catch (ignored: Exception) {}
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Khong mo duoc may chu dong bo", e)
                main.post { onFail() } // thử lại ở lần mở màn hình sau
            }
        }
        thread.isDaemon = true
        thread.start()
    }

    private fun receive(application: Application, input: DataInputStream) {
        while (true) {
            val action = input.readInt()
            val downTime = input.readLong()
            val eventTime = input.readLong()
            val depth = input.readInt()
            if (depth < -1 || depth > MAX_DEPTH) return
            val anchor = if (depth < 0) null else {
                val path = IntArray(depth) { input.readInt() }
                ViewAnchor.Id(path, input.readUTF())
            }
            val count = input.readInt()
            if (count < 1 || count > MAX_POINTERS) return
            val pointers = List(count) {
                Pointer(input.readInt(), input.readFloat(), input.readFloat(), input.readFloat(), input.readFloat())
            }
            val touch = Touch(action, downTime, eventTime, anchor, pointers)
            main.post { replay(application, touch) }
        }
    }

    private fun replay(application: Application, touch: Touch) {
        val activity = current.get() ?: return
        if (touch.action == ACTION_BACK) {
            @Suppress("DEPRECATION")
            activity.onBackPressed()
            return
        }
        val decor = activity.window.decorView
        if (touch.action == MotionEvent.ACTION_DOWN) {
            targetBox = null
            skipGesture = false
            val id = touch.anchor
            val content = decor.findViewById<View>(android.R.id.content)
            val view = if (id != null && content != null) ViewAnchor.resolve(content, id) else null
            if (view != null) {
                val box = ViewAnchor.boxOf(view)
                val first = touch.pointers[0]
                val px = box.left + first.ax * box.width
                val py = box.top + first.ay * box.height
                if (ViewAnchor.isVisibleAt(view, px, py)) {
                    targetBox = box
                } else {
                    // Thà bỏ qua còn hơn chạm nhầm chỗ
                    skipGesture = true
                    toast(application, "Bản 1 đang che mất vị trí này")
                }
            }
        }
        if (skipGesture) return
        val box = targetBox
        val properties = Array(touch.pointers.size) { i ->
            MotionEvent.PointerProperties().apply {
                id = touch.pointers[i].id
                toolType = MotionEvent.TOOL_TYPE_FINGER
            }
        }
        val coords = Array(touch.pointers.size) { i ->
            MotionEvent.PointerCoords().apply {
                val p = touch.pointers[i]
                // Không tìm được thành phần tương ứng thì quy đổi theo cửa sổ
                x = if (box != null) box.left + p.ax * box.width else p.x * decor.width
                y = if (box != null) box.top + p.ay * box.height else p.y * decor.height
                pressure = 1f
                size = 1f
            }
        }
        try {
            val event = MotionEvent.obtain(
                touch.downTime, touch.eventTime, touch.action, touch.pointers.size,
                properties, coords, 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0
            )
            activity.dispatchTouchEvent(event)
            event.recycle()
        } catch (e: Exception) {
            Log.e(TAG, "Loi khi phat lai thao tac", e)
        }
    }
}
