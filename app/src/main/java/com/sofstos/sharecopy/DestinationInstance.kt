package com.sofstos.sharecopy

/**
 * Визуальная группа назначения: одно подключение/хранилище и его отображаемые пути.
 * Сами операции пока используют прежнюю Destination как конкретный путь.
 */
data class DestinationInstance(
    val id: String,
    val name: String,
    val type: DestType,
    val paths: List<Destination>
) {
    val primary: Destination get() = paths.first()

    /** Начальная папка браузера берётся с первой записи инстанса. */
    val basePath: String?
        get() = when (type) {
            DestType.SFTP -> primary.sftpBasePath ?: primary.sftpRemotePath
            DestType.MEGA -> primary.megaBasePath ?: primary.megaRemotePath
            else -> null
        }
}
