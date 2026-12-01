package top.niunaijun.blackboxa.view.grid

import android.app.Activity
import android.app.ActivityManager
import android.app.ActivityOptions
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import java.io.DataOutputStream
import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import top.niunaijun.blackbox.BlackBoxCore

/** Bản thử: B0 ở khung lớn, B1 và B2 ở khung nhỏ, mỗi bản chạy trên một màn hình ảo. */
class GridActivity : Activity() {

    private companion object {
        const val TAG = "NhanBanGrid"
        const val COPIES = 3
        // Cả 3 màn hình ảo cùng kích thước nên vị trí chạm khớp nhau
        const val WIDTH = 720
        const val HEIGHT = 1280
        const val DPI = 320
        const val EXTRA_DISPLAY = "nhanban_display"
        const val ACTION_BACK = -100
        const val LOG_FILE = "nhanban_grid.log"
    }

    private class Pointer(val id: Int, val x: Float, val y: Float)

    private class Touch(val action: Int, val downTime: Long, val eventTime: Long, val pointers: List<Pointer>)

    private class Slot(val userId: Int) {
        var display: VirtualDisplay? = null
        val sender = Executors.newSingleThreadExecutor()
        // Chỉ dùng trên luồng sender
        var socket: LocalSocket? = null
        var output: DataOutputStream? = null
        // Chỉ dùng trên luồng chính: các bản nhận thao tác đang diễn ra ở khung này
        var targets: List<Slot> = emptyList()
    }

    private val slots = List(COPIES) { Slot(it) }
    private val worker = Executors.newSingleThreadExecutor()
    @Volatile private var packageInGrid: String? = null
    @Volatile private var closed = false
    private var syncOn = true
    private lateinit var status: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val density = resources.displayMetrics.density
        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setBackgroundColor(Color.BLACK)
        root.fitsSystemWindows = true

        val bar = LinearLayout(this)
        bar.addView(button("Chọn app") { chooseApp() }, barParams())
        bar.addView(button("Đồng bộ: BẬT") {
            syncOn = !syncOn
            it.text = if (syncOn) "Đồng bộ: BẬT" else "Đồng bộ: TẮT"
        }, barParams())
        bar.addView(button("Quay lại") { sendBack() }, barParams())
        bar.addView(button("Kiểm tra") { diagnose() }, barParams())
        root.addView(bar)

        status = TextView(this)
        status.setTextColor(Color.WHITE)
        status.text = "Bấm Chọn app (app đã thêm vào User 0)"
        root.addView(status)

        // Khung lớn rộng gấp đôi khung nhỏ, tất cả giữ tỉ lệ 9:16
        val metrics = resources.displayMetrics
        val availableWidth = metrics.widthPixels - (8 * density).toInt()
        val availableHeight = metrics.heightPixels - (140 * density).toInt()
        val bigWidth = minOf(availableWidth * 2 / 3, availableHeight * 9 / 16)
        val bigHeight = bigWidth * 16 / 9
        val gap = (2 * density).toInt()

        val body = LinearLayout(this)
        body.addView(frame(slots[0]), cell(bigWidth, bigHeight, gap))
        val column = LinearLayout(this)
        column.orientation = LinearLayout.VERTICAL
        for (slot in slots.drop(1)) {
            column.addView(frame(slot), cell(bigWidth / 2, bigHeight / 2 - gap, gap))
        }
        body.addView(column)
        root.addView(body)
        setContentView(root)
    }

    private fun button(label: String, onClick: (Button) -> Unit): Button {
        val button = Button(this)
        button.text = label
        button.setOnClickListener { onClick(button) }
        return button
    }

    private fun barParams() = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)

    private fun cell(width: Int, height: Int, gap: Int): LinearLayout.LayoutParams {
        val params = LinearLayout.LayoutParams(width, height)
        params.setMargins(gap, 0, 0, gap)
        return params
    }

    private fun frame(slot: Slot): SurfaceView {
        val view = SurfaceView(this)
        view.holder.setFixedSize(WIDTH, HEIGHT)
        view.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {}

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                val existing = slot.display
                if (existing != null) {
                    existing.setSurface(holder.surface)
                    return
                }
                try {
                    val manager = getSystemService(DISPLAY_SERVICE) as DisplayManager
                    slot.display = manager.createVirtualDisplay(
                        "NhanBan-B${slot.userId}", WIDTH, HEIGHT, DPI, holder.surface,
                        DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC or DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
                    )
                } catch (e: Exception) {
                    Log.e(TAG, "Khong tao duoc man hinh ao", e)
                    show("Máy không cho tạo màn hình ảo: ${e.message}")
                }
            }

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                slot.display?.setSurface(null)
            }
        })
        view.setOnTouchListener { v, event ->
            forward(slot, v, event)
            true
        }
        return view
    }

    private fun show(text: String) {
        runOnUiThread { status.text = text }
    }

    // ---------- Mở app ----------

    private fun chooseApp() {
        worker.execute {
            try {
                val apps = BlackBoxCore.get().getInstalledApplications(0, 0).map {
                    val label = try { it.loadLabel(packageManager).toString() } catch (e: Exception) { it.packageName }
                    label to it.packageName
                }.sortedBy { it.first.lowercase() }
                runOnUiThread {
                    if (closed) return@runOnUiThread
                    if (apps.isEmpty()) {
                        status.text = "Hãy thêm app vào User 0 trong BlackBox trước"
                    } else {
                        AlertDialog.Builder(this)
                            .setTitle("Chọn app mở 3 bản")
                            .setItems(apps.map { it.first }.toTypedArray<CharSequence>()) { _, which ->
                                open(apps[which].second)
                            }
                            .show()
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Khong doc duoc danh sach app", e)
                show("Không đọc được danh sách app: ${e.message}")
            }
        }
    }

    private fun open(packageName: String) {
        worker.execute {
            try {
                File(filesDir, LOG_FILE).delete()
                val core = BlackBoxCore.get()
                packageInGrid?.let { old -> slots.forEach { core.stopPackage(old, it.userId) } }
                packageInGrid = packageName
                slots.forEach { slot -> slot.sender.execute { disconnect(slot) } }

                for (slot in slots) {
                    show("Chuẩn bị B${slot.userId}...")
                    if (!core.isInstalled(packageName, slot.userId)) {
                        val result = core.installPackageAsUser(packageName, slot.userId)
                        if (!result.success) {
                            show("Hãy tự thêm app vào User ${slot.userId}: ${result.msg}")
                            return@execute
                        }
                    }
                    core.stopPackage(packageName, slot.userId)
                }
                Thread.sleep(800)

                for (slot in slots) {
                    if (closed) return@execute
                    show("Đang mở B${slot.userId}...")
                    val displayId = slot.display?.display?.displayId
                    val intent: Intent? = BlackBoxCore.getBPackageManager()
                        .getLaunchIntentForPackage(packageName, slot.userId)
                    if (displayId == null || intent == null) {
                        show("Không mở được B${slot.userId}: thiếu màn hình ảo hoặc màn hình khởi động")
                        return@execute
                    }
                    intent.putExtra(EXTRA_DISPLAY, displayId)
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    BlackBoxCore.getBActivityManager().startActivity(intent, slot.userId)
                    Thread.sleep(2500)
                }
                waitUntilReady(packageName)
            } catch (e: Exception) {
                Log.e(TAG, "Khong mo duoc luoi", e)
                show("Lỗi khi mở: ${e.message}")
            }
        }
    }

    private fun waitUntilReady(packageName: String) {
        val waiting = slots.toMutableList()
        var tries = 0
        while (waiting.isNotEmpty() && tries < 20 && !closed) {
            waiting.removeAll { slot ->
                slot.sender.submit(Callable { slot.output != null || connect(slot, packageName) }).get()
            }
            show(slots.joinToString("   ") { "B${it.userId} ${if (it in waiting) "..." else "OK"}" })
            if (waiting.isNotEmpty()) Thread.sleep(1000)
            tries++
        }
        if (waiting.isNotEmpty()) {
            show("Chưa kết nối được " + waiting.joinToString { "B${it.userId}" } +
                ". App hoặc hệ thống có thể chặn màn hình ảo")
        }
    }

    // ---------- Chẩn đoán ----------

    private fun diagnose() {
        val report = StringBuilder()
        report.appendLine("Máy: ${Build.MANUFACTURER} ${Build.MODEL}")
        report.appendLine("Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
        if (Build.VERSION.SDK_INT < 26) {
            showReport(report.appendLine("Android quá cũ cho chế độ lưới").toString())
            return
        }
        val supported = packageManager.hasSystemFeature(PackageManager.FEATURE_ACTIVITIES_ON_SECONDARY_DISPLAYS)
        report.appendLine("Hỗ trợ app trên màn hình phụ: ${if (supported) "CÓ" else "KHÔNG"}")
        val displayId = slots[0].display?.display?.displayId
        slots[0].display?.display?.let {
            report.appendLine("Cờ màn hình: ${it.flags}, riêng tư: ${(it.flags and android.view.Display.FLAG_PRIVATE) != 0}")
        }
        report.appendLine("Màn hình ảo của B0: ${displayId ?: "chưa tạo được"}")
        if (displayId != null) {
            // Mở thử một màn hình của chính BlackBox, không qua bản sao
            val intent = Intent(this, GridTestActivity::class.java)
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
            try {
                val manager = getSystemService(ACTIVITY_SERVICE) as ActivityManager
                val allowed = manager.isActivityStartAllowedOnDisplay(this, displayId, intent)
                report.appendLine("Hệ thống cho phép mở: ${if (allowed) "CÓ" else "KHÔNG"}")
            } catch (e: Exception) {
                report.appendLine("Không hỏi được quyền: $e")
            }
            GridTestActivity.shownOn = -1
            try {
                startActivity(intent, ActivityOptions.makeBasic().setLaunchDisplayId(displayId).toBundle())
                report.appendLine("Gửi lệnh mở thử: được")
            } catch (e: Exception) {
                report.appendLine("Mở thử bị chặn: $e")
                report.appendLine(Log.getStackTraceString(e).lines().take(10).joinToString("\n"))
            }
        }
        status.postDelayed({
            val shown = GridTestActivity.shownOn
            report.appendLine("Màn hình thử hiện ở: ${if (shown < 0) "không hiện" else "màn hình số $shown"}")
            val log = File(filesDir, LOG_FILE)
            report.appendLine("--- Nhật ký mở bản sao ---")
            report.appendLine(if (log.exists()) log.readText().takeLast(1500) else "(trống)")
            showReport(report.toString())
        }, 3000)
    }

    private fun showReport(text: String) {
        if (closed || isFinishing) return
        AlertDialog.Builder(this).setTitle("Kết quả kiểm tra").setMessage(text)
            .setPositiveButton("Đóng", null).show()
    }

    // ---------- Gửi thao tác ----------

    private fun forward(source: Slot, view: View, event: MotionEvent) {
        val packageName = packageInGrid ?: return
        if (view.width <= 0 || view.height <= 0) return
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            // Khung lớn điều khiển cả nhóm; khung nhỏ chỉ điều khiển chính nó
            source.targets = if (syncOn && source.userId == 0) slots else listOf(source)
        }
        val pointers = (0 until minOf(event.pointerCount, 10)).map {
            Pointer(
                event.getPointerId(it),
                (event.getX(it) / view.width).coerceIn(0f, 0.999f),
                (event.getY(it) / view.height).coerceIn(0f, 0.999f)
            )
        }
        val touch = Touch(event.action, event.downTime, event.eventTime, pointers)
        source.targets.forEach { send(it, packageName, touch) }
    }

    private fun sendBack() {
        val packageName = packageInGrid ?: return
        val touch = Touch(ACTION_BACK, 0L, 0L, listOf(Pointer(0, 0f, 0f)))
        (if (syncOn) slots else slots.take(1)).forEach { send(it, packageName, touch) }
    }

    private fun send(slot: Slot, packageName: String, touch: Touch) {
        slot.sender.execute {
            if (write(slot, touch)) return@execute
            // Chỉ nối lại khi bắt đầu thao tác mới
            val isStart = touch.action == MotionEvent.ACTION_DOWN || touch.action == ACTION_BACK
            if (isStart && connect(slot, packageName)) write(slot, touch)
        }
    }

    private fun connect(slot: Slot, packageName: String): Boolean {
        disconnect(slot)
        val socket = LocalSocket()
        return try {
            socket.connect(LocalSocketAddress("nhanban_grid_${packageName}_${slot.userId}"))
            if (socket.peerCredentials.uid != BlackBoxCore.getHostUid()) {
                socket.close()
                false
            } else {
                slot.socket = socket
                slot.output = DataOutputStream(socket.outputStream.buffered())
                true
            }
        } catch (e: Exception) {
            try { socket.close() } catch (ignored: Exception) {}
            false
        }
    }

    /** Cùng định dạng với SyncManager; -1 nghĩa là quy đổi theo cả cửa sổ. */
    private fun write(slot: Slot, touch: Touch): Boolean {
        val out = slot.output ?: return false
        return try {
            out.writeInt(touch.action)
            out.writeLong(touch.downTime)
            out.writeLong(touch.eventTime)
            out.writeInt(-1)
            out.writeInt(touch.pointers.size)
            for (p in touch.pointers) {
                out.writeInt(p.id)
                out.writeFloat(p.x)
                out.writeFloat(p.y)
                out.writeFloat(p.x)
                out.writeFloat(p.y)
            }
            out.flush()
            true
        } catch (e: Exception) {
            disconnect(slot)
            false
        }
    }

    private fun disconnect(slot: Slot) {
        try { slot.socket?.close() } catch (ignored: Exception) {}
        slot.socket = null
        slot.output = null
    }

    // ---------- Đóng ----------

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        AlertDialog.Builder(this)
            .setMessage("Đóng lưới và tắt cả 3 bản?")
            .setPositiveButton("Đóng") { _, _ -> finish() }
            .setNegativeButton("Ở lại", null)
            .show()
    }

    override fun onDestroy() {
        closed = true
        val packageName = packageInGrid
        worker.execute {
            if (packageName != null) {
                slots.forEach { BlackBoxCore.get().stopPackage(packageName, it.userId) }
            }
            runOnUiThread { slots.forEach { it.display?.release() } }
        }
        worker.shutdown()
        slots.forEach { slot ->
            slot.sender.execute { disconnect(slot) }
        }
        super.onDestroy()
    }
}
