package com.sofstos.sharecopy

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

enum class DestType { SAF, MANUAL, SFTP, MEGA }

data class SftpRoute(
    val id: String = UUID.randomUUID().toString(),
    val name: String = "Основной маршрут",
    val host: String,
    val port: Int = 22,
    val socks5Enabled: Boolean = false,
    val socks5Host: String? = null,
    val socks5Port: Int = 1080,
    val socks5User: String? = null,
    val socks5Password: String? = null
) {
    fun socks5ProxySpec(): String? {
        if (!socks5Enabled || socks5Host.isNullOrBlank()) return null
        val credentials = when {
            !socks5User.isNullOrBlank() -> {
                val password = socks5Password ?: ""
                "${socks5User}:$password@"
            }
            else -> ""
        }
        return "$credentials${socks5Host.trim()}:$socks5Port"
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("host", host)
        put("port", port)
        put("socks5Enabled", socks5Enabled)
        put("socks5Host", socks5Host ?: JSONObject.NULL)
        put("socks5Port", socks5Port)
        put("socks5User", socks5User ?: JSONObject.NULL)
        put("socks5Password", socks5Password ?: JSONObject.NULL)
    }

    companion object {
        fun fromJson(o: JSONObject): SftpRoute = SftpRoute(
            id = o.optString("id").ifBlank { UUID.randomUUID().toString() },
            name = o.optString("name").ifBlank { "Основной маршрут" },
            host = o.optString("host"),
            port = o.optInt("port", 22),
            socks5Enabled = o.optBoolean("socks5Enabled", false),
            socks5Host = if (!o.has("socks5Host") || o.isNull("socks5Host")) null else o.optString("socks5Host"),
            socks5Port = o.optInt("socks5Port", 1080),
            socks5User = if (!o.has("socks5User") || o.isNull("socks5User")) null else o.optString("socks5User"),
            socks5Password = if (!o.has("socks5Password") || o.isNull("socks5Password")) null else o.optString("socks5Password")
        )
    }
}

data class Destination(
    val id: String = UUID.randomUUID().toString(),
    // Общий идентификатор инстанса подключения. Для старых записей равен id.
    val instanceId: String = id,
    val name: String,
    val type: DestType,
    // Для SAF: content:// URI дерева каталога (persistable permission)
    val treeUri: String? = null,
    // Для MANUAL: абсолютный путь в файловой системе
    val path: String? = null,
    // Для MANUAL: писать через "su" (root), а не напрямую
    val useRoot: Boolean = false,
    // Старые одиночные поля SFTP сохраняются для обратной совместимости.
    val sftpHost: String? = null,
    val sftpPort: Int = 22,
    val sftpUser: String? = null,
    val sftpPassword: String? = null,
    val sftpRemotePath: String? = null,
    // Неизменная начальная папка SFTP-инстанса для файлового браузера.
    val sftpBasePath: String? = null,
    // Новая модель: общий SFTP login и список маршрутов host:port + SOCKS5.
    val sftpRoutes: List<SftpRoute> = emptyList(),
    // Для MEGA (через rclone): email + пароль аккаунта
    val megaUser: String? = null,
    val megaPassword: String? = null,
    val megaRemotePath: String? = null,
    val megaBasePath: String? = null
) {
    /** Возвращает новую модель маршрутов, включая миграцию старого одиночного host:port. */
    fun effectiveSftpRoutes(): List<SftpRoute> {
        if (sftpRoutes.isNotEmpty()) return sftpRoutes
        val host = sftpHost?.trim().orEmpty()
        if (host.isBlank()) return emptyList()
        return listOf(
            SftpRoute(
                id = "legacy-$id",
                name = "Основной маршрут",
                host = host,
                port = sftpPort
            )
        )
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("instanceId", instanceId)
        put("name", name)
        put("type", type.name)
        put("treeUri", treeUri ?: JSONObject.NULL)
        put("path", path ?: JSONObject.NULL)
        put("useRoot", useRoot)
        put("sftpHost", sftpHost ?: JSONObject.NULL)
        put("sftpPort", sftpPort)
        put("sftpUser", sftpUser ?: JSONObject.NULL)
        put("sftpPassword", sftpPassword ?: JSONObject.NULL)
        put("sftpRemotePath", sftpRemotePath ?: JSONObject.NULL)
        put("sftpBasePath", sftpBasePath ?: JSONObject.NULL)
        put("sftpRoutes", JSONArray().apply { sftpRoutes.forEach { put(it.toJson()) } })
        put("megaUser", megaUser ?: JSONObject.NULL)
        put("megaPassword", megaPassword ?: JSONObject.NULL)
        put("megaRemotePath", megaRemotePath ?: JSONObject.NULL)
        put("megaBasePath", megaBasePath ?: JSONObject.NULL)
    }

    companion object {
        fun fromJson(o: JSONObject): Destination {
            val routes = mutableListOf<SftpRoute>()
            val routesJson = o.optJSONArray("sftpRoutes")
            if (routesJson != null) {
                for (i in 0 until routesJson.length()) {
                    routesJson.optJSONObject(i)?.let { routes.add(SftpRoute.fromJson(it)) }
                }
            }
            return Destination(
                id = o.getString("id"),
                instanceId = o.optString("instanceId").ifBlank { o.getString("id") },
                name = o.getString("name"),
                type = DestType.valueOf(o.getString("type")),
                treeUri = if (o.isNull("treeUri")) null else o.getString("treeUri"),
                path = if (o.isNull("path")) null else o.getString("path"),
                useRoot = o.optBoolean("useRoot", false),
                sftpHost = if (o.isNull("sftpHost")) null else o.optString("sftpHost"),
                sftpPort = o.optInt("sftpPort", 22),
                sftpUser = if (o.isNull("sftpUser")) null else o.optString("sftpUser"),
                sftpPassword = if (o.isNull("sftpPassword")) null else o.optString("sftpPassword"),
                sftpRemotePath = if (o.isNull("sftpRemotePath")) null else o.optString("sftpRemotePath"),
                sftpBasePath = if (!o.has("sftpBasePath") || o.isNull("sftpBasePath")) null else o.optString("sftpBasePath"),
                sftpRoutes = routes,
                megaUser = if (!o.has("megaUser") || o.isNull("megaUser")) null else o.optString("megaUser"),
                megaPassword = if (!o.has("megaPassword") || o.isNull("megaPassword")) null else o.optString("megaPassword"),
                megaRemotePath = if (!o.has("megaRemotePath") || o.isNull("megaRemotePath")) null else o.optString("megaRemotePath"),
                megaBasePath = if (!o.has("megaBasePath") || o.isNull("megaBasePath")) null else o.optString("megaBasePath")
            )
        }
    }
}
