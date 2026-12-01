package top.niunaijun.blackboxa.app.sync

import android.app.Activity
import android.app.Application
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.Window
import android.widget.Toast
import java.io.DataInputStream
import java.io.DataOutputStream
import java.lang.ref.WeakReference
import java.util.concurrent.Executors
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

    /** Chỉ đồng bộ các app trong danh sách này. */
    private val ALLOWED = setOf("com.example.dongbo")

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

    fun init(application: Application?, packageName: String?, userId: Int) {
        if (application == null || packageName == null || packageName !in ALLOWED) return
        if (userId != MASTER && userId != FOLLOWER) return
        if (started) return
        started = true

        val socketName = "nhanban_sync_$packageName"
        if (userId == FOLLOWER) startServer(application, socketName)

        application.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityResumed(activity: Activity) {
                current = WeakReference(activity)
                if (userId == MASTER) hook(application, activity, socketName)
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
        toast(application, if (userId == MASTER) "Đồng bộ: đây là bản chính" else "Đồng bộ: bản phụ sẵn sàng")
    }

    private fun toast(application: Application, text: String) {
        main.post { Toast.makeText(application, text, Toast.LENGTH_SHORT).show() }
    }

    // ---------- Bản chính ----------

    private fun hook(application: Application, activity: Activity, socketName: String) {
        val window = activity.window
        val base = window.callback ?: return
        if (base is MirrorCallback) return
        // Thành phần được chạm lúc bắt đầu thao tác
        var anchor: ViewAnchor.Hit? = null
        window.callback = MirrorCallback(base) { event ->
            val decor = window.decorView
            if (decor.width > 0 && decor.height > 0) {
                if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                    val content = decor.findViewById<View>(android.R.id.content)
                    anchor = content?.let { ViewAnchor.find(it, event.getX(0), event.getY(0)) }
                }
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

    private fun startServer(application: Application, socketName: String) {
        val thread = Thread {
            try {
                val server = LocalServerSocket(socketName)
                while (true) {
                    val client = server.accept()
                    try {
                        if (client.peerCredentials.uid == BlackBoxCore.getHostUid()) {
                            toast(application, "Đã nhận kết nối đồng bộ")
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
