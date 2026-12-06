package com.sofstos.sharecopy

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.net.Uri
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import java.io.File
import kotlin.math.min

/**
 * Копирование/перемещение на SFTP/Mega может занимать долгое время (сеть, задержки).
 * Раньше это делалось прямо в ShareTargetActivity/FolderBrowserActivity фоновым потоком —
 * экран при этом "висел" на статусе "Копирование…" без обратной связи. Теперь для сетевых
 * назначений используется этот foreground-сервис: экран закрывается сразу, а прогресс/
 * результат показывает уведомление.
 *
 * ВАЖНО про режим "файлы" (не папка): сервис получает уже ПОДГОТОВЛЕННЫЕ локальные файлы
 * (см. ShareTargetActivity.stageAndStartRcloneCopy), а не исходные content:// URI. Раньше
 * URI передавались прямо в сервис, и Android иногда отзывал разрешение на их чтение сразу
 * после закрытия Activity-источника (ShareTargetActivity), из-за чего копирование на SFTP
 * стабильно проваливалось. Теперь content:// читается ещё в самой Activity (это быстро,
 * т.к. локально), и сервису передаётся только путь к уже готовым файлам на диске.
 */
class RcloneCopyService : Service() {

    private data class SpeedTracker(
        var lastAtMs: Long = System.currentTimeMillis(),
        var lastBytes: Long = 0L,
        var bytesPerSecond: Long = 0L
    )

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) {
            stopSelf(startId)
            return START_NOT_STICKY
        }

        val destId = intent.getStringExtra(EXTRA_DEST_ID)
        val move = intent.getBooleanExtra(EXTRA_MOVE, false)
        val soundEnabled = intent.getBooleanExtra(EXTRA_SOUND_ENABLED, SettingsStore(this).isSoundsEnabled())
        val dest = destId?.let { id -> SettingsStore(this).getDestinations().firstOrNull { it.id == id } }
        val opWord = getString(if (move) R.string.op_move else R.string.op_copy)
        val destName = dest?.name ?: "?"
        val progressInstanceId = "${startId}-${System.nanoTime()}"
        val speedTracker = SpeedTracker()

        val initialProgress = CopyProgress(instanceId = progressInstanceId, active = true, operation = opWord, destination = destName)
        CopyProgressBus.publish(initialProgress)
        startForeground(FOREGROUND_NOTIF_ID, buildProgressNotification(initialProgress))
        val resultNotifId = FOREGROUND_NOTIF_ID + startId
        Logger.log(this, "service", "start op=$opWord dest=$destName type=${dest?.type} isFolder=${intent.getBooleanExtra(EXTRA_IS_FOLDER, false)}")

        val stagingDirPath = intent.getStringExtra(EXTRA_STAGING_DIR)

        Thread {
            val (success, resultText) = runCopy(intent, dest, move, opWord, destName, progressInstanceId, speedTracker)
            Logger.log(this, "service", "done success=$success text=$resultText")
            val completedState = CopyProgress(
                instanceId = progressInstanceId,
                active = false,
                operation = opWord,
                destination = destName,
                message = resultText,
                speedBytesPerSecond = 0L
            )
            CopyProgressBus.publish(completedState)

            if (success) VibrationHelper.success(applicationContext) else VibrationHelper.error(applicationContext)

            val manager = getSystemService(NotificationManager::class.java)
            manager?.notify(resultNotifId, buildResultNotification(resultText, success, soundEnabled))

            // Подготовленные временные файлы (для режима "файлы") больше не нужны — чистим кэш.
            stagingDirPath?.let { File(it).deleteRecursively() }

            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf(startId)
            Thread.sleep(8_000L)
            CopyProgressBus.remove(progressInstanceId)
        }.start()

        return START_NOT_STICKY
    }

    private fun runCopy(
        intent: Intent,
        dest: Destination?,
        move: Boolean,
        opWord: String,
        destName: String,
        instanceId: String,
        speedTracker: SpeedTracker
    ): Pair<Boolean, String> {
        if (dest == null) {
            return false to getString(R.string.error_no_destinations)
        }

        val isFolder = intent.getBooleanExtra(EXTRA_IS_FOLDER, false)
        if (isFolder) {
            val folderPath = intent.getStringExtra(EXTRA_FOLDER_PATH) ?: ""
            val folderUseRoot = intent.getBooleanExtra(EXTRA_FOLDER_USE_ROOT, false)
            publishProgress(instanceId, speedTracker, opWord, destName, listOf(CopyItemProgress(File(folderPath).name.ifBlank { "папка" }, CopyItemState.COPYING)), 0)
            val result = FileCopyEngine.runFolder(applicationContext, folderPath, folderUseRoot, dest, move)
            val state = if (result.success) CopyItemState.DONE else CopyItemState.FAILED
            publishProgress(instanceId, speedTracker, opWord, destName, listOf(CopyItemProgress(File(folderPath).name.ifBlank { "папка" }, state)), 0, result.message)
            val text = if (result.success) getString(R.string.folder_result_ok, opWord, destName)
                       else getString(R.string.folder_result_fail, opWord, result.message)
            return result.success to text
        }

        val stagingDirPath = intent.getStringExtra(EXTRA_STAGING_DIR)
        val fileNames = intent.getStringArrayListExtra(EXTRA_FILE_NAMES) ?: arrayListOf()
        val subfolder = intent.getStringExtra(EXTRA_SUBFOLDER)

        if (stagingDirPath == null || fileNames.isEmpty()) {
            return false to getString(R.string.error_prepare_files_failed)
        }

        val stagingDir = File(stagingDirPath)
        val files = fileNames.map { File(stagingDir, it) }.filter { it.exists() }
        // Размер известен локально ещё до запуска rclone. Заполняем его сразу,
        // чтобы UI никогда не зависел от глобального или запаздывающего stats.
        val progressItems = files.map {
            CopyItemProgress(it.name, totalBytes = it.length())
        }.toMutableList()
        Logger.log(
            this,
            "progress",
            "files instance=$instanceId " + files.joinToString { "${it.name}=${it.length()}" }
        )
        publishProgress(instanceId, speedTracker, opWord, destName, progressItems, -1, "Подготовка сетевого копирования")
        val result = FileCopyEngine.uploadStagedFiles(applicationContext, files, dest, subfolder) { index, name, state, bytes, totalBytes, error ->
            if (index in progressItems.indices) {
                // Для UI используем размер фактического staged-файла, а не любой
                // внешний/rclone-счётчик. Это сохраняет правильный общий объём.
                val localTotal = files[index].length()
                val safeTotal = localTotal.takeIf { it >= 0L } ?: totalBytes
                progressItems[index] = CopyItemProgress(
                    name,
                    state,
                    min(bytes, safeTotal.takeIf { it > 0L } ?: bytes),
                    safeTotal,
                    error
                )
            }
            publishProgress(instanceId, speedTracker, opWord, destName, progressItems, index)
        }

        val success = result.total > 0 && result.succeeded == result.total
        val text = when {
            result.total == 0 -> getString(R.string.error_prepare_files_failed)
            result.succeeded == result.total -> getString(R.string.copy_result_ok, opWord, result.succeeded, result.total, destName)
            result.succeeded == 0 -> getString(R.string.copy_result_fail_all, opWord, result.total, destName) +
                errorsSuffix(result.errors)
            else -> getString(R.string.copy_result_partial, opWord, result.succeeded, result.total, destName) +
                errorsSuffix(result.errors)
        }
        return success to text
    }

    private fun publishProgress(
        instanceId: String,
        speedTracker: SpeedTracker,
        operation: String,
        destination: String,
        items: List<CopyItemProgress>,
        currentIndex: Int,
        message: String = ""
    ) {
        val progress = CopyProgress(
            instanceId = instanceId,
            active = true,
            operation = operation,
            destination = destination,
            items = items.toList(),
            currentIndex = currentIndex,
            message = message,
            speedBytesPerSecond = updateSpeed(speedTracker, items.sumOf { it.bytes })
        )
        val suspiciousItems = progress.items.filter { it.totalBytes > 100L * 1024L * 1024L }
        if (suspiciousItems.isNotEmpty()) {
            Logger.log(
                this,
                "progress",
                "аномальный total instance=$instanceId destination=$destination " +
                    suspiciousItems.joinToString { "${it.name}=${it.totalBytes}" }
            )
        }
        CopyProgressBus.publish(progress)
        val manager = getSystemService(NotificationManager::class.java)
        manager?.notify(FOREGROUND_NOTIF_ID, buildProgressNotification(progress))
    }

    private fun updateSpeed(tracker: SpeedTracker, copiedBytes: Long): Long {
        val now = System.currentTimeMillis()
        val elapsed = now - tracker.lastAtMs
        if (elapsed >= 250L) {
            tracker.bytesPerSecond = ((copiedBytes - tracker.lastBytes).coerceAtLeast(0L) * 1000L) / elapsed
            tracker.lastAtMs = now
            tracker.lastBytes = copiedBytes
        }
        return tracker.bytesPerSecond
    }

    /** Дописывает к тексту результата конкретные причины ошибок (укорачивая при необходимости). */
    private fun errorsSuffix(errors: List<String>): String {
        if (errors.isEmpty()) return ""
        val joined = errors.joinToString("; ")
        val trimmed = if (joined.length > 300) joined.take(300) + "…" else joined
        return "\n$trimmed"
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java) ?: return
            if (manager.getNotificationChannel(CHANNEL_ID) == null) {
                val channel = NotificationChannel(
                    CHANNEL_ID, getString(R.string.notif_channel_name), NotificationManager.IMPORTANCE_LOW
                ).apply { description = getString(R.string.notif_channel_desc) }
                manager.createNotificationChannel(channel)
            }

            val audioAttributes = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_NOTIFICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
            createResultChannel(
                manager, RESULT_SUCCESS_CHANNEL_ID, getString(R.string.notif_result_channel_name),
                Uri.parse("android.resource://$packageName/raw/xp_notify3"), audioAttributes
            )
            createResultChannel(
                manager, RESULT_ERROR_CHANNEL_ID, getString(R.string.notif_result_error_channel_name),
                Uri.parse("android.resource://$packageName/raw/xp_error"), audioAttributes
            )
            if (manager.getNotificationChannel(RESULT_SILENT_CHANNEL_ID) == null) {
                val silent = NotificationChannel(
                    RESULT_SILENT_CHANNEL_ID,
                    getString(R.string.notif_result_silent_channel_name),
                    NotificationManager.IMPORTANCE_DEFAULT
                ).apply {
                    setSound(null, null)
                    enableVibration(false)
                }
                manager.createNotificationChannel(silent)
            }
        }
    }

    private fun createResultChannel(
        manager: NotificationManager,
        id: String,
        name: String,
        sound: Uri,
        audioAttributes: AudioAttributes
    ) {
        if (manager.getNotificationChannel(id) != null) return
        val channel = NotificationChannel(id, name, NotificationManager.IMPORTANCE_DEFAULT).apply {
            description = getString(R.string.notif_result_channel_desc)
            setSound(sound, audioAttributes)
        }
        manager.createNotificationChannel(channel)
    }

    private fun buildProgressNotification(progress: CopyProgress): Notification {
        val current = progress.currentItem
        val currentText = if (current != null) {
            getString(R.string.notif_progress_current, progress.currentIndex + 1, progress.items.size, current.name)
        } else {
            progress.message.ifBlank { getString(R.string.notif_progress_text, progress.operation, progress.destination) }
        }
        val totalBytes = progress.totalBytes
        val copiedBytes = progress.copiedBytes
        val style = NotificationCompat.InboxStyle()
            .setSummaryText(getString(R.string.notif_progress_summary, progress.completedCount, progress.items.size))
        progress.items.forEach { item ->
            val line = when (item.state) {
                CopyItemState.DONE -> getString(R.string.notif_item_done, item.name)
                CopyItemState.COPYING -> getString(R.string.notif_item_copying, item.name)
                CopyItemState.FAILED -> getString(R.string.notif_item_failed, item.name)
                CopyItemState.PENDING -> getString(R.string.notif_item_pending, item.name)
            }
            style.addLine(line)
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.notif_progress_title, progress.operation))
            .setContentText(currentText)
            .setStyle(style)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(
                if (totalBytes > 0L) totalBytes.coerceAtMost(Int.MAX_VALUE.toLong()).toInt() else 0,
                if (totalBytes > 0L) copiedBytes.coerceAtMost(Int.MAX_VALUE.toLong()).toInt() else 0,
                totalBytes <= 0L
            )
            .build()
    }

    private fun buildResultNotification(text: String, success: Boolean, soundEnabled: Boolean): Notification {
        val channelId = when {
            !soundEnabled -> RESULT_SILENT_CHANNEL_ID
            success -> RESULT_SUCCESS_CHANNEL_ID
            else -> RESULT_ERROR_CHANNEL_ID
        }
        return NotificationCompat.Builder(this, channelId)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setSmallIcon(R.mipmap.ic_launcher)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "sharecopy_network_copy"
        private const val RESULT_SUCCESS_CHANNEL_ID = "sharecopy_result_success_v1"
        private const val RESULT_ERROR_CHANNEL_ID = "sharecopy_result_error_v1"
        private const val RESULT_SILENT_CHANNEL_ID = "sharecopy_result_silent_v1"
        private const val FOREGROUND_NOTIF_ID = 1000

        private const val EXTRA_DEST_ID = "destId"
        private const val EXTRA_MOVE = "move"
        private const val EXTRA_SUBFOLDER = "subfolder"
        private const val EXTRA_IS_FOLDER = "isFolder"
        private const val EXTRA_FOLDER_PATH = "folderPath"
        private const val EXTRA_FOLDER_USE_ROOT = "folderUseRoot"
        private const val EXTRA_STAGING_DIR = "stagingDir"
        private const val EXTRA_FILE_NAMES = "fileNames"
        private const val EXTRA_SOUND_ENABLED = "soundEnabled"

        /**
         * [stagingDirPath] — папка с уже подготовленными (прочитанными из content://) локальными
         * файлами, [fileNames] — их имена (= желаемые имена на сервере) внутри этой папки.
         */
        fun buildStagedFilesIntent(
            context: Context,
            stagingDirPath: String,
            fileNames: List<String>,
            destId: String,
            move: Boolean,
            subfolder: String?,
            soundEnabled: Boolean = false
        ): Intent = Intent(context, RcloneCopyService::class.java).apply {
            putExtra(EXTRA_IS_FOLDER, false)
            putExtra(EXTRA_STAGING_DIR, stagingDirPath)
            putStringArrayListExtra(EXTRA_FILE_NAMES, ArrayList(fileNames))
            putExtra(EXTRA_DEST_ID, destId)
            putExtra(EXTRA_MOVE, move)
            putExtra(EXTRA_SUBFOLDER, subfolder)
            putExtra(EXTRA_SOUND_ENABLED, soundEnabled)
        }

        fun buildFolderIntent(
            context: Context,
            folderPath: String,
            folderUseRoot: Boolean,
            destId: String,
            move: Boolean,
            soundEnabled: Boolean = false
        ): Intent = Intent(context, RcloneCopyService::class.java).apply {
            putExtra(EXTRA_IS_FOLDER, true)
            putExtra(EXTRA_FOLDER_PATH, folderPath)
            putExtra(EXTRA_FOLDER_USE_ROOT, folderUseRoot)
            putExtra(EXTRA_DEST_ID, destId)
            putExtra(EXTRA_MOVE, move)
            putExtra(EXTRA_SOUND_ENABLED, soundEnabled)
        }
    }
}
