package vn.huskydg.cravesagax

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import android.widget.Toast
import kotlin.concurrent.thread

/** Nhận bấm nút trên thông báo Gemma (retry / auto / stop / force_stop) và chuyển về trang game đang chờ. */
class GemmaActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.getStringExtra(EXTRA_ACTION) ?: return
        if (action == ACTION_FORCE_STOP) {
            forceStop(context.applicationContext)
            return
        }
        // Trang game đã đóng (vd: app bị hệ thống tắt) -> nút không còn tác dụng, gỡ thông báo treo.
        if (!ExtensionHub.hasContentPage()) {
            Notifier.clearPageNotifications(context)
            return
        }
        send(action)
    }

    private fun send(action: String) =
        ExtensionHub.sendToContent("{\"type\":\"GEMMA_USER_ACTION\",\"action\":\"$action\"}")

    /** Dừng mọi việc dịch Gemma và gỡ thông báo, kể cả khi trang game không còn chạy. */
    private fun forceStop(ctx: Context) {
        GemmaJob.cancel(null)
        send(ACTION_FORCE_STOP)
        Notifier.clearPageNotifications(ctx)
        Toast.makeText(ctx, "Đã buộc dừng dịch", Toast.LENGTH_SHORT).show()

        // Xóa hàng đợi đã lưu để lần mở game sau không tự dịch lại.
        val pending = goAsync()
        thread {
            try {
                ExtensionHub.init(ctx)
                ExtensionHub.mutateStorage("gemmaRetryQueue") { "[]" }
            } catch (e: Exception) {
                Log.w("GemmaActionReceiver", "Không xóa được hàng đợi: ${e.message}")
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        const val EXTRA_ACTION = "action" // retry | auto | stop | force_stop
        const val ACTION_FORCE_STOP = "force_stop"
    }
}
