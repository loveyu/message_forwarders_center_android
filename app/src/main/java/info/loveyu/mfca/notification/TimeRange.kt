package info.loveyu.mfca.notification

import java.util.Calendar

/** 时间范围筛选（供推送通知、捕获通知与调试接口共用）。 */
enum class TimeRange(val label: String) {
    ALL("全部"),
    TODAY("今天"),
    WEEK("近7天"),
    MONTH("近30天");

    companion object {
        fun todayCutoff(): Long {
            return Calendar.getInstance().apply {
                set(Calendar.HOUR_OF_DAY, 0)
                set(Calendar.MINUTE, 0)
                set(Calendar.SECOND, 0)
                set(Calendar.MILLISECOND, 0)
            }.timeInMillis
        }

        fun weekCutoff(): Long = System.currentTimeMillis() - 7 * 86400000L

        fun monthCutoff(): Long = System.currentTimeMillis() - 30 * 86400000L
    }

    fun effectiveCutoff(): Long =
        when (this) {
            ALL -> 0
            TODAY -> todayCutoff()
            WEEK -> weekCutoff()
            MONTH -> monthCutoff()
        }
}
