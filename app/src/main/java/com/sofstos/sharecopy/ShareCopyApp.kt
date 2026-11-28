package com.sofstos.sharecopy

import android.app.Application
import android.system.Os
import java.io.File

class ShareCopyApp : Application() {
    override fun onCreate() {
        super.onCreate()
        // Задаём резервный путь через окружение. Основной вызов config/setpath выполняется
        // в RcloneHelper сразу после rcloneInitialize: librclone может прочитать RCLONE_CONFIG
        // слишком рано, поэтому одной переменной окружения для постоянства недостаточно.
        try {
            val configDir = File(filesDir, "rclone")
            if (!configDir.exists()) configDir.mkdirs()
            val configFile = File(configDir, "rclone.conf")
            Os.setenv("RCLONE_CONFIG", configFile.absolutePath, true)
            Logger.log(this, "rclone", "RCLONE_CONFIG=${configFile.absolutePath} exists=${configFile.exists()} size=${configFile.length()}")
        } catch (e: Exception) {
            // Не критично для запуска приложения — просто настройки удалённых папок (rclone)
            // не будут сохраняться между запусками, если это не сработало.
        }

        // Не создаём здесь remotes для всех сохранённых назначений: это могло блокировать
        // первое копирование на время настройки Mega/SFTP для совершенно другого назначения.
        // Remote создаётся при сохранении настройки и восстанавливается лениво только для
        // нужного назначения при копировании.
    }
}
