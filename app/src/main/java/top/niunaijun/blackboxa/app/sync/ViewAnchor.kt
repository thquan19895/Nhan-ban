package top.niunaijun.blackboxa.app.sync

import android.graphics.Rect
import android.view.View
import android.view.ViewGroup

/**
 * Xác định thành phần giao diện được chạm, để bản phụ tìm đúng thành phần đó
 * dù cửa sổ của nó có kích thước khác.
 */
object ViewAnchor {
    /** Đường đi (thứ tự con) từ vùng nội dung tới thành phần. */
    class Id(val path: IntArray, val className: String)

    /** Vị trí và kích thước trong cửa sổ. */
    class Box(val left: Float, val top: Float, val width: Float, val height: Float)

    class Hit(val id: Id, val box: Box)

    fun boxOf(view: View): Box {
        val location = IntArray(2)
        view.getLocationInWindow(location)
        return Box(location[0].toFloat(), location[1].toFloat(), view.width.toFloat(), view.height.toFloat())
    }

    private fun contains(view: View, x: Float, y: Float): Boolean {
        if (view.visibility != View.VISIBLE || view.width <= 0 || view.height <= 0) return false
        val b = boxOf(view)
        return x >= b.left && x < b.left + b.width && y >= b.top && y < b.top + b.height
    }

    /** Thành phần nằm sâu nhất tại điểm (x, y). */
    fun find(root: View, x: Float, y: Float): Hit? {
        if (!contains(root, x, y)) return null
        val path = ArrayList<Int>()
        var view = root
        while (view is ViewGroup) {
            val group: ViewGroup = view
            // Con vẽ sau nằm trên, nên xét từ cuối lên
            val index = (group.childCount - 1 downTo 0).firstOrNull { contains(group.getChildAt(it), x, y) }
                ?: break
            path.add(index)
            view = group.getChildAt(index)
        }
        return Hit(Id(path.toIntArray(), view.javaClass.name), boxOf(view))
    }

    fun resolve(root: View, id: Id): View? {
        var view = root
        for (index in id.path) {
            val group = view as? ViewGroup ?: return null
            if (index < 0 || index >= group.childCount) return null
            view = group.getChildAt(index)
        }
        return if (view.javaClass.name == id.className) view else null
    }

    /** Điểm này có thực sự nằm trong phần nhìn thấy của thành phần không. */
    fun isVisibleAt(view: View, x: Float, y: Float): Boolean {
        val visible = Rect()
        return view.getGlobalVisibleRect(visible) && visible.contains(x.toInt(), y.toInt())
    }
}
