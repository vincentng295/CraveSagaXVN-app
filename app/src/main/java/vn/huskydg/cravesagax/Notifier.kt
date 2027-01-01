package vn.huskydg.cravesagax

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat

/**
 * Thông báo hệ thống của app cho việc dịch bằng Gemma:
 *  - "progress": Đang dịch... (thanh chạy, không vuốt xóa được, tự gỡ sau 10 phút nếu quên clear)
 *  - "done"    : Dịch hoàn tất
 *  - "error"   : Lỗi dịch (tự biến mất sau ~10 giây)
 *  - "clear"   : gỡ thông báo "đang dịch"
 *  - "retry_prompt" / "retry_auto" / "retry_clear": lỗi Gemma ở game, có nút Dịch lại / Dịch đến khi thành công
 *  - "queue"   : hàng đợi dịch nền Gemma (đang chờ thử lại / đang dịch lại), "queue_clear" để gỡ
 * Các thông báo cố định của trang game đều có nút "Buộc dừng" (xem [GemmaActionReceiver]).
 * Chưa được cấp quyền thông báo (Android 13+) thì tạm dùng Toast để không mất tin.
 */
object Notifier {
    private const val CH_PROGRESS = "translate_progress"
    private const val CH_RESULT = "translate_result"
    private const val ID_PROGRESS = 2001
    private const val ID_RESULT = 2002
    private const val ID_QUEUE = 2003
    private const val ID_RETRY = 2005 // lỗi Gemma ở game: nút Dịch lại / Dịch đến khi thành công
    const val ID_JOB = 2004 // thông báo foreground service dịch từ điển (GemmaService)
    private const val REQ_PERMISSION = 7001

    private val main = Handler(Looper.getMainLooper())

    fun requestPermissionIfNeeded(activity: Activity) {
        if (Build.VERSION.SDK_INT < 33) return
        if (ContextCompat.checkSelfPermission(activity, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED) return
        ActivityCompat.requestPermissions(activity, arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_PERMISSION)
    }

    @Volatile private var noticeDialog: AlertDialog? = null

    /**
     * Popup báo cho người dùng biết việc dịch Gemma đang chạy nền: có thể thoát trang / chuyển app
     * khác / đóng app, tiến độ xem ở thanh thông báo. Gọi trên luồng chính, bằng Activity đang hiện.
     */
    fun showBackgroundNotice(act: Activity) {
        if (act.isFinishing || act.isDestroyed) return
        try { noticeDialog?.dismiss() } catch (_: Exception) {}

        val notifyOk = canNotify(act)
        val msg = StringBuilder()
            .append("Gemma đang dịch trong nền. Bạn có thể thoát trang này, chuyển sang ứng dụng khác ")
            .append("hoặc đóng app để làm việc khác — việc dịch vẫn tiếp tục.\n\n")
            .append("Các câu đã dịch được lưu dần vào từ điển. ")
            .append(if (notifyOk) "Xem tiến độ ở thanh thông báo; app sẽ báo khi dịch xong hoặc gặp lỗi."
                    else "Hãy bật thông báo cho app để xem tiến độ và nhận kết quả khi dịch xong.")
            .toString()

        noticeDialog = AlertDialog.Builder(act, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Đang dịch trong nền")
            .setMessage(msg)
            .setCancelable(true)
            .setPositiveButton("Đã hiểu", null)
            .setNegativeButton("Dừng dịch") { _, _ -> GemmaJob.cancel(null) }
            .create()
            .also { d ->
                d.setOnDismissListener { if (noticeDialog === d) noticeDialog = null }
                try { d.show() } catch (_: Exception) {}
            }
    }

    /** Gỡ popup (vd: lượt dịch đã kết thúc trong lúc popup còn hiện). */
    fun dismissBackgroundNotice() {
        main.post { try { noticeDialog?.dismiss() } catch (_: Exception) {} }
    }

    private fun canNotify(ctx: Context): Boolean {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return false
        return NotificationManagerCompat.from(ctx).areNotificationsEnabled()
    }

    internal fun ensureChannels(ctx: Context) {
        if (Build.VERSION.SDK_INT < 26) return
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CH_PROGRESS, "Đang dịch", NotificationManager.IMPORTANCE_LOW)
                .apply { setShowBadge(false) }
        )
        nm.createNotificationChannel(
            NotificationChannel(CH_RESULT, "Kết quả dịch / lỗi dịch", NotificationManager.IMPORTANCE_HIGH)
        )
    }

    private fun openGameIntent(ctx: Context): PendingIntent {
        val i = Intent(ctx, GameActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        return PendingIntent.getActivity(ctx, 0, i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    private fun retryAction(ctx: Context, action: String, req: Int): PendingIntent {
        val i = Intent(ctx, GemmaActionReceiver::class.java).putExtra(GemmaActionReceiver.EXTRA_ACTION, action)
        return PendingIntent.getBroadcast(ctx, req, i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    private fun NotificationCompat.Builder.addForceStop(ctx: Context) = addAction(
        android.R.drawable.ic_delete, "Buộc dừng", retryAction(ctx, GemmaActionReceiver.ACTION_FORCE_STOP, 14)
    )

    /** Gỡ mọi thông báo do trang game điều khiển (trang bị đóng thì không còn ai gỡ chúng). */
    fun clearPageNotifications(ctx: Context) {
        main.post {
            val nm = NotificationManagerCompat.from(ctx)
            nm.cancel(ID_PROGRESS)
            nm.cancel(ID_RETRY)
            nm.cancel(ID_QUEUE)
        }
    }

    private fun openOptionsIntent(ctx: Context): PendingIntent {
        val i = Intent(ctx, OptionsActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        return PendingIntent.getActivity(ctx, 1, i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    /**
     * Thông báo cố định của foreground service dịch từ điển. [total] <= 0 -> thanh chạy vô định.
     * Chạm vào = mở Quản lý từ điển; nút "Dừng" gọi [GemmaService] hủy lượt dịch.
     */
    fun jobNotification(ctx: Context, text: String, done: Int, total: Int): android.app.Notification {
        ensureChannels(ctx)
        val stop = PendingIntent.getService(
            ctx, 2,
            Intent(ctx, GemmaService::class.java).setAction(GemmaService.ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val b = NotificationCompat.Builder(ctx, CH_PROGRESS)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle("Dịch từ điển bằng Gemma")
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setContentIntent(openOptionsIntent(ctx))
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Dừng", stop)
        if (total > 0) b.setProgress(total, done.coerceIn(0, total), false) else b.setProgress(0, 0, true)
        return b.build()
    }

    /** Cập nhật thông báo foreground (không làm gì nếu chưa được cấp quyền thông báo). */
    fun updateJob(ctx: Context, text: String, done: Int, total: Int) {
        if (!canNotify(ctx)) return
        try { NotificationManagerCompat.from(ctx).notify(ID_JOB, jobNotification(ctx, text, done, total)) }
        catch (_: SecurityException) {}
    }

    /**
     * @param openOptions chạm vào thông báo thì mở Quản lý từ điển thay vì màn hình game.
     * @param persistent  không tự biến mất (kết quả dịch nền: người dùng có thể không nhìn máy lúc xong).
     */
    fun show(ctx: Context, kind: String, text: String, openOptions: Boolean = false, persistent: Boolean = false) {
        main.post {
            val nm = NotificationManagerCompat.from(ctx)
            if (kind == "clear") {
                nm.cancel(ID_PROGRESS)
                return@post
            }
            if (kind == "retry_clear") {
                nm.cancel(ID_RETRY)
                return@post
            }
            if (kind == "queue_clear") {
                nm.cancel(ID_QUEUE)
                return@post
            }
            if (text.isBlank()) return@post

            if (!canNotify(ctx)) {
                if (kind == "retry_prompt") {
                    // Không có thông báo thì không có nút bấm -> tự dịch đến khi thành công để game không đứng mãi.
                    Toast.makeText(ctx, text, Toast.LENGTH_LONG).show()
                    ExtensionHub.sendToContent("{\"type\":\"GEMMA_USER_ACTION\",\"action\":\"auto\"}")
                    return@post
                }
                if (kind == "retry_auto") return@post
                if (kind == "queue") return@post // hàng đợi nền cập nhật liên tục, không dùng Toast để khỏi spam
                // "progress" chỉ nhắc ngắn, tránh spam Toast mỗi lần cập nhật.
                Toast.makeText(ctx, text, if (kind == "error") Toast.LENGTH_LONG else Toast.LENGTH_SHORT).show()
                return@post
            }
            ensureChannels(ctx)

            when (kind) {
                "progress" -> {
                    val n = NotificationCompat.Builder(ctx, CH_PROGRESS)
                        .setSmallIcon(android.R.drawable.stat_notify_sync)
                        .setContentTitle("Crave Saga X VN")
                        .setContentText(text)
                        .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                        .setProgress(0, 0, true)
                        .setOngoing(true)
                        .setOnlyAlertOnce(true)
                        .setPriority(NotificationCompat.PRIORITY_LOW)
                        .setCategory(NotificationCompat.CATEGORY_PROGRESS)
                        .setContentIntent(openGameIntent(ctx))
                        .setTimeoutAfter(10 * 60 * 1000L) // phòng khi trang bị đóng mà chưa kịp "clear"
                        .addForceStop(ctx)
                        .build()
                    try { nm.notify(ID_PROGRESS, n) } catch (_: SecurityException) {}
                }
                "retry_prompt" -> {
                    val n = NotificationCompat.Builder(ctx, CH_RESULT)
                        .setSmallIcon(android.R.drawable.stat_notify_error)
                        .setContentTitle("Gemma lỗi — game đang chờ")
                        .setContentText(text)
                        .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                        .setOngoing(true)
                        .setPriority(NotificationCompat.PRIORITY_HIGH)
                        .setCategory(NotificationCompat.CATEGORY_ERROR)
                        .setContentIntent(openGameIntent(ctx))
                        .addAction(android.R.drawable.ic_popup_sync, "Dịch lại", retryAction(ctx, "retry", 11))
                        .addAction(android.R.drawable.ic_menu_rotate, "Dịch đến khi thành công", retryAction(ctx, "auto", 12))
                        .addForceStop(ctx)
                        .build()
                    try { nm.notify(ID_RETRY, n) } catch (_: SecurityException) {}
                }
                "retry_auto" -> {
                    val n = NotificationCompat.Builder(ctx, CH_PROGRESS)
                        .setSmallIcon(android.R.drawable.stat_notify_sync)
                        .setContentTitle("Gemma đang tự thử lại")
                        .setContentText(text)
                        .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                        .setProgress(0, 0, true)
                        .setOngoing(true)
                        .setOnlyAlertOnce(true)
                        .setPriority(NotificationCompat.PRIORITY_LOW)
                        .setCategory(NotificationCompat.CATEGORY_PROGRESS)
                        .setContentIntent(openGameIntent(ctx))
                        .addAction(android.R.drawable.ic_popup_sync, "Dịch lại ngay", retryAction(ctx, "retry", 11))
                        .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Dừng tự thử", retryAction(ctx, "stop", 13))
                        .addForceStop(ctx)
                        .build()
                    try { nm.notify(ID_RETRY, n) } catch (_: SecurityException) {}
                }
                "queue" -> {
                    val n = NotificationCompat.Builder(ctx, CH_PROGRESS)
                        .setSmallIcon(android.R.drawable.stat_notify_sync)
                        .setContentTitle("Dịch nền Gemma")
                        .setContentText(text)
                        .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                        .setProgress(0, 0, true)
                        .setOngoing(true)
                        .setOnlyAlertOnce(true)
                        .setPriority(NotificationCompat.PRIORITY_LOW)
                        .setCategory(NotificationCompat.CATEGORY_PROGRESS)
                        .setContentIntent(openGameIntent(ctx))
                        .setTimeoutAfter(5 * 60 * 1000L) // mỗi lần cập nhật được đặt lại; tối đa chờ 1p30s giữa 2 lần
                        .addForceStop(ctx)
                        .build()
                    try { nm.notify(ID_QUEUE, n) } catch (_: SecurityException) {}
                }
                "done", "error" -> {
                    val isError = kind == "error"
                    nm.cancel(ID_PROGRESS)
                    val n = NotificationCompat.Builder(ctx, CH_RESULT)
                        .setSmallIcon(if (isError) android.R.drawable.stat_notify_error else android.R.drawable.stat_sys_download_done)
                        .setContentTitle(if (isError) "Lỗi dịch" else "Dịch hoàn tất")
                        .setContentText(text)
                        .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                        .setAutoCancel(true)
                        .setPriority(NotificationCompat.PRIORITY_HIGH)
                        .setCategory(if (isError) NotificationCompat.CATEGORY_ERROR else NotificationCompat.CATEGORY_STATUS)
                        .setContentIntent(if (openOptions) openOptionsIntent(ctx) else openGameIntent(ctx))
                        .apply { if (!persistent) setTimeoutAfter(10_000L) }
                        .build()
                    try { nm.notify(ID_RESULT, n) } catch (_: SecurityException) {}
                }
            }
        }
    }
}
