package top.niunaijun.blackboxa.view.grid

import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.widget.TextView

/** Màn hình đơn giản để thử xem hệ thống có cho mở trên màn hình ảo không. */
class GridTestActivity : Activity() {

    companion object {
        @Volatile
        var shownOn = -1
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val text = TextView(this)
        text.text = "MÀN HÌNH ẢO HOẠT ĐỘNG"
        text.textSize = 24f
        text.gravity = Gravity.CENTER
        text.setTextColor(Color.WHITE)
        text.setBackgroundColor(0xFF00796B.toInt())
        setContentView(text)
        @Suppress("DEPRECATION")
        shownOn = windowManager.defaultDisplay.displayId
    }
}
