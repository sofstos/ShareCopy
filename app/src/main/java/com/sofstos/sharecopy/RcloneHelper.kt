package com.sofstos.sharecopy

import android.content.Context
import org.json.JSONObject
import org.rclone.gomobile.Gomobile
import org.rclone.gomobile.RcloneRPCResult
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Обёртка над librclone (rclone, встроенный как библиотека через gomobile).
 * Все операции идут через единый JSON RPC-интерфейс Gomobile.rcloneRPC(method, jsonParams).
 *
 * КРИТИЧЕСКИ ВАЖНО про формат путей: rclone распознаёт ведущий "/" как "путь от НАСТОЯЩЕГО
 * корня сервера" ТОЛЬКО когда путь идёт ОДНОЙ СТРОКОЙ вместе с именем подключения
 * ("remoteName:/абсолютный/путь"). Если передать имя подключения и путь ОТДЕЛЬНЫМИ RC-полями
 * ("fs":"remoteName:", "remote":"/абсолютный/путь") — ведущий "/" игнорируется, и путь
 * трактуется как ДОБАВЛЕНИЕ к домашней папке пользователя на сервере! Это была настоящая
 * причина того, что на OpenWrt файлы годами тихо улетали в /root/root/MyShare/... вместо
 * /root/MyShare/..., а на Windows то же самое приводило к невалидному пути с "C:" внутри
 * другого пути и ошибке SSH_FX_BAD_MESSAGE. Поэтому здесь ВЕЗДЕ путь конструируется и
 * передаётся ТОЛЬКО как единая строка "remoteName:/путь" — никогда отдельным полем.
 *
 * Модель "remote": каждый инстанс назначения получает отдельную секцию в одном постоянном
 * rclone.conf со своими host/user/password и не пересекается с другими секциями. Это позволяет
 * нескольким передачам работать параллельно: смена config/setpath между потоками не нужна.
 * Секция создаётся или обновляется только при сохранении настройки назначения; передача лишь
 * проверяет готовую секцию и использует её.
 *
 * ВАЖНО про параллелизм: операции копирования запускаются как независимые rclone jobs, поэтому
 * вызовы operations, job и core не должны стоять в одной глобальной очереди — иначе второй
 * сервер будет ждать первый. Изменения конфигурации rclone сериализуются отдельно,
 * чтобы два потока не переписывали rclone.conf одновременно.
 *
 * ВАЖНО про зависания: если удалённый сервер отвечает некорректно на уровне протокола, сам
 * вызов к rclone иногда не завершается ВООБЩЕ. Без защиты общая блокировка осталась бы
 * захваченной навсегда. Поэтому каждый вызов выполняется в отдельном потоке с таймаутом —
 * если сервер не ответил за отведённое время, вызов считается проваленным, а конфигурационная
 * блокировка освобождается (зависший поток при этом просто "утекает" в фоне).
 */
object RcloneHelper {

    data class RemoteEntry(
        val name: String,
        val isDirectory: Boolean,
        val size: Long = 0L
    )

    @Volatile private var initialized = false
    private val configRpcLock = Any()
    private const val CALL_TIMEOUT_MS = 10 * 60_000L

    @Synchronized
    private fun ensureInit(context: Context) {
        if (!initialized) {
            Gomobile.rcloneInitialize()
            val configDir = java.io.File(context.filesDir, "rclone")
            configDir.mkdirs()
            val configFile = java.io.File(configDir, "rclone.conf")
            try {
                val setPath = Gomobile.rcloneRPC(
                    "config/setpath",
                    JSONObject().put("path", configFile.absolutePath).toString()
                )
                Logger.log(
                    context,
                    "rclone",
                    "config/setpath path=${configFile.absolutePath} status=${setPath.status} body=${setPath.output}"
                )
                val paths = Gomobile.rcloneRPC("config/paths", "{}")
                Logger.log(context, "rclone", "config/paths status=${paths.status} body=${paths.output}")
            } catch (e: Throwable) {
                Logger.log(context, "rclone", "config/setpath exception=${e.message}")
            }
            initialized = true
        }
    }

    data class RpcResult(val success: Boolean, val json: JSONObject?, val message: String)

    fun call(context: Context, method: String, params: JSONObject = JSONObject(), log: Boolean = true): RpcResult {
        ensureInit(context)
        return if (method.startsWith("config/")) {
            synchronized(configRpcLock) { callUnlocked(context, method, params, log) }
        } else {
            callUnlocked(context, method, params, log)
        }
    }

    private fun callUnlocked(context: Context, method: String, params: JSONObject, log: Boolean): RpcResult {
        if (log) Logger.log(context, "rclone", "→ $method $params")

        val latch = CountDownLatch(1)
        var rawResult: RcloneRPCResult? = null
        var rawError: Throwable? = null
        val worker = Thread {
            try {
                rawResult = Gomobile.rcloneRPC(method, params.toString())
            } catch (e: Throwable) {
                rawError = e
            } finally {
                latch.countDown()
            }
        }
        worker.isDaemon = true
        worker.start()

        val completed = latch.await(CALL_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        if (!completed) {
            if (log) Logger.log(context, "rclone", "✗ $method ТАЙМАУТ (${CALL_TIMEOUT_MS / 1000}с) — сервер завис, освобождаем очередь для остальных операций")
            return RpcResult(false, null, "Сервер не отвечает (таймаут ${CALL_TIMEOUT_MS / 1000}с) — возможно, завис или недоступен")
        }

        rawError?.let { e ->
            if (log) Logger.log(context, "rclone", "✗ $method exception=${e.message}")
            return RpcResult(false, null, e.message ?: e.javaClass.simpleName)
        }

        val result = rawResult ?: return RpcResult(false, null, "Пустой ответ от rclone")
        val output = result.output ?: "{}"
        val status = result.status.toInt()
        val json = try { JSONObject(output) } catch (e: Exception) { null }
        if (log) Logger.log(context, "rclone", "← $method status=$status body=$output")
        return if (status in 200..299) {
            RpcResult(true, json, "OK")
        } else {
            val errMsg = json?.optString("error")?.takeIf { it.isNotBlank() } ?: output
            RpcResult(false, json, errMsg)
        }
    }

    /** Технически безопасное для rclone имя remote'а из id папки назначения. */
    fun remoteName(destId: String): String = "d" + destId.replace(Regex("[^A-Za-z0-9]"), "")

    /** Отдельная готовая rclone-секция для конкретного маршрута одного SFTP-подключения. */
    fun routeRemoteName(destId: String, routeId: String): String =
        "${remoteName(destId)}r${routeId.replace(Regex("[^A-Za-z0-9]"), "")}"

    /** Склеивает имя remote'а и путь в ОДНУ строку — единственный правильный способ передать абсолютный путь (см. комментарий класса). */
    fun fsSpec(remoteName: String, path: String): String = "$remoteName:$path"

    private val createdRemotes = mutableMapOf<String, String>() // name -> fingerprint
    private const val REMOTE_PREFS = "rclone_remote_state"

    private fun remoteReadyFingerprint(context: Context, name: String): String? =
        context.getSharedPreferences(REMOTE_PREFS, Context.MODE_PRIVATE)
            .getString(name, null)

    private fun markRemoteReady(context: Context, name: String, fingerprint: String) {
        context.getSharedPreferences(REMOTE_PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(name, fingerprint)
            .apply()
    }

    private fun paramsFingerprint(type: String, params: Map<String, String>): String =
        type + "|" + params.entries.sortedBy { it.key }.joinToString(";") { "${it.key}=${it.value}" }

    /** Диагностирует, куда librclone действительно сохраняет конфигурацию, не раскрывая секреты remote. */
    private fun logConfigPersistence(context: Context, reason: String) {
        val paths = call(context, "config/paths", log = false)
        val configFile = java.io.File(context.filesDir, "rclone/rclone.conf")
        Logger.log(
            context,
            "rclone",
            "config persistence reason=$reason paths=${paths.json ?: paths.message} " +
                "androidConfig=${configFile.absolutePath} exists=${configFile.isFile} size=${configFile.length()}"
        )
    }

    /** Похожа ли ошибка на "в конфиге нет такого remote'а". */
    fun isMissingRemoteError(message: String): Boolean =
        message.contains("didn't find section", ignoreCase = true) ||
        message.contains("couldn't find section", ignoreCase = true)

    /** Создаёт remote с именем [name] типа [type] и параметрами [params], только если он ещё не создан в этой сессии с ТАКИМИ ЖЕ параметрами (если [force] — создаёт безусловно). */
    fun createOrReplaceRemote(context: Context, name: String, type: String, params: Map<String, String>, force: Boolean = false): RpcResult {
        val fingerprint = paramsFingerprint(type, params)
        if (!force) {
            synchronized(createdRemotes) {
                if (createdRemotes[name] == fingerprint) {
                    Logger.log(context, "rclone", "remote '$name' уже создан в этой сессии с теми же параметрами — переиспользуем")
                    return RpcResult(true, null, "OK (переиспользован)")
                }
            }
        }

        if (force) {
            call(context, "config/delete", JSONObject().apply { put("name", name) })
        }

        val paramsJson = JSONObject()
        for ((k, v) in params) paramsJson.put(k, v)

        val body = JSONObject().apply {
            put("name", name)
            put("type", type)
            put("parameters", paramsJson)
            put("opt", JSONObject().apply {
                put("obscure", true)
                put("nonInteractive", true)
            })
        }
        val result = call(context, "config/create", body)
        if (result.success) {
            logConfigPersistence(context, "after config/create remote=$name")
            synchronized(createdRemotes) { createdRemotes[name] = fingerprint }
            markRemoteReady(context, name, fingerprint)
            Logger.log(context, "rclone", "remote '$name' сохранён и помечен готовым для повторного использования")
        }
        return result
    }

    /**
     * Проверяет готовый remote в постоянном rclone.conf. ВАЖНО: этот метод никогда
     * не создаёт и не пересоздаёт подключение. Создание разрешено только из экранов
     * добавления/сохранения настройки, чтобы передача не выполняла сетевую настройку.
     */
    fun ensureRemote(context: Context, name: String, type: String, params: Map<String, String>): RpcResult {
        val fingerprint = paramsFingerprint(type, params)
        synchronized(createdRemotes) {
            if (createdRemotes[name] == fingerprint) return RpcResult(true, null, "OK (переиспользован)")
        }

        val listed = call(context, "config/listremotes", log = false)
        val remotes = listed.json?.optJSONArray("remotes")
        if (listed.success && remotes != null) {
            for (i in 0 until remotes.length()) {
                // rclone обычно возвращает имена как "remote:", хотя config/create
                // принимает имя без завершающего двоеточия.
                if (remotes.optString(i).trimEnd(':') == name.trimEnd(':')) {
                    synchronized(createdRemotes) { createdRemotes[name] = fingerprint }
                    markRemoteReady(context, name, fingerprint)
                    Logger.log(context, "rclone", "remote '$name' восстановлен из постоянного конфига")
                    return RpcResult(true, null, "OK (из конфига)")
                }
            }
            return RpcResult(false, null, "Подключение '$name' отсутствует в постоянном rclone.conf. Откройте его настройки и нажмите «Сохранить» для подготовки подключения.")
        }
        return listed
    }

    data class SftpRouteCheck(
        val route: SftpRoute,
        val available: Boolean,
        val elapsedMs: Long,
        val message: String
    )

    /** Проверяет все SFTP-маршруты параллельно и возвращает отдельный результат каждого. */
    fun checkSftpRoutes(context: Context, destination: Destination): List<SftpRouteCheck> {
        val routes = destination.effectiveSftpRoutes()
        if (routes.isEmpty()) return emptyList()
        val executor = java.util.concurrent.Executors.newFixedThreadPool(routes.size)
        val futures = routes.map { route ->
            executor.submit<SftpRouteCheck> {
                val startedAt = System.nanoTime()
                val info = FileCopyEngine.rcloneBackendInfo(destination, route)
                if (info == null) {
                    return@submit SftpRouteCheck(route, false, elapsedMs(startedAt), "не настроены параметры SFTP")
                }
                val (type, params, basePath) = info
                val name = routeRemoteName(destination.instanceId, route.id)
                val ready = ensureRemote(context, name, type, params)
                if (!ready.success) {
                    Logger.log(context, "rclone", "маршрут '${route.name}' недоступен: ${ready.message}")
                    return@submit SftpRouteCheck(route, false, elapsedMs(startedAt), ready.message)
                }
                val tested = testRemotePath(context, fsSpec(name, basePath))
                if (!tested.success) {
                    Logger.log(context, "rclone", "маршрут '${route.name}' не прошёл проверку: ${tested.message}")
                }
                SftpRouteCheck(route, tested.success, elapsedMs(startedAt), if (tested.success) "OK" else tested.message)
            }
        }
        val results = futures.mapIndexed { index, future ->
            try {
                future.get()
            } catch (e: Exception) {
                SftpRouteCheck(routes[index], false, 0L, e.message ?: e.javaClass.simpleName)
            }
        }
        executor.shutdown()
        return results
    }

    private fun elapsedMs(startedAt: Long): Long =
        (System.nanoTime() - startedAt) / 1_000_000L

    /** Проверяет маршруты параллельно, но выбирает успешный строго по порядку в настройках. */
    fun selectSftpRoute(context: Context, destination: Destination): SftpRoute? {
        val results = checkSftpRoutes(context, destination)
        val selected = results.firstOrNull { it.available }?.route
        Logger.log(
            context,
            "rclone",
            "выбор SFTP-маршрута connection=${destination.name}: " +
                results.joinToString(", ") { "${it.route.name}=${if (it.available) "доступен" else "недоступен"}(${it.elapsedMs}мс)" } +
                " selected=${selected?.name ?: "нет"}"
        )
        return selected
    }

    /** Восстанавливает remotes для уже сохранённых SFTP/Mega-назначений в фоне при старте процесса. */
    fun restoreConfiguredRemotes(context: Context) {
        val destinations = SettingsStore(context).getDestinations()
        for (destination in destinations) {
            if (destination.type != DestType.SFTP && destination.type != DestType.MEGA) continue
            try {
                if (destination.type == DestType.SFTP) {
                    for (route in destination.effectiveSftpRoutes()) {
                        val info = FileCopyEngine.rcloneBackendInfo(destination, route) ?: continue
                        val (type, params, _) = info
                        ensureRemote(context, routeRemoteName(destination.instanceId, route.id), type, params)
                    }
                } else {
                    val info = FileCopyEngine.rcloneBackendInfo(destination) ?: continue
                    val (type, params, _) = info
                    ensureRemote(context, remoteName(destination.instanceId), type, params)
                }
            } catch (e: Exception) {
                Logger.log(context, "rclone", "не удалось восстановить remote '${destination.name}': ${e.message}")
            }
        }
    }

    /** Проверяет, что [fsSpec] (уже вида "remoteName:/путь") реально доступен — пробует создать/проверить папку. */
    fun testRemotePath(context: Context, fsSpec: String): RpcResult {
        val body = JSONObject().apply {
            put("fs", fsSpec)
            put("remote", "")
        }
        return call(context, "operations/mkdir", body)
    }

    /** Список имён файлов/папок в [fsSpec] (уже вида "remoteName:/путь", без рекурсии). */
    fun listNames(context: Context, fsSpec: String): Set<String> {
        val body = JSONObject().apply {
            put("fs", fsSpec)
            put("remote", "")
            put("opt", JSONObject().apply { put("recurse", false) })
        }
        val result = call(context, "operations/list", body)
        if (!result.success || result.json == null) return emptySet()
        val list = result.json.optJSONArray("list") ?: return emptySet()
        val names = mutableSetOf<String>()
        for (i in 0 until list.length()) {
            val item = list.optJSONObject(i) ?: continue
            item.optString("Name").takeIf { it.isNotBlank() }?.let { names.add(it) }
        }
        return names
    }

    /** Нерекурсивный список файлов и каталогов для удалённого файлового браузера. */
    fun listRemoteEntries(context: Context, fsSpec: String): List<RemoteEntry> {
        val body = JSONObject().apply {
            put("fs", fsSpec)
            put("remote", "")
            put("opt", JSONObject().put("recurse", false))
        }
        val result = call(context, "operations/list", body)
        if (!result.success || result.json == null) return emptyList()
        val list = result.json.optJSONArray("list") ?: return emptyList()
        val entries = mutableListOf<RemoteEntry>()
        for (i in 0 until list.length()) {
            val item = list.optJSONObject(i) ?: continue
            val name = item.optString("Name").ifBlank { item.optString("name") }
            if (name.isBlank()) continue
            entries += RemoteEntry(
                name = name,
                isDirectory = item.optBoolean("IsDir", item.optBoolean("isDir", false)),
                size = item.optLong("Size", item.optLong("size", 0L))
            )
        }
        return entries.sortedWith(compareByDescending<RemoteEntry> { it.isDirectory }.thenBy { it.name.lowercase() })
    }

    /**
     * Проверяет один объект без полного листинга каталога.
     * null означает, что версия/бэкенд rclone не поддерживает stat;
     * в этом случае вызывающий код использует совместимый fallback на list.
     */
    private fun statExists(context: Context, fsSpec: String, name: String): Boolean? {
        val body = JSONObject().apply {
            put("fs", fsSpec)
            put("remote", name)
        }
        val result = call(context, "operations/stat", body)
        if (result.success) {
            // rclone возвращает HTTP 200 и {"item": null}, когда объект не найден.
            // HTTP-код сам по себе поэтому не означает, что файл существует.
            return !(result.json?.has("item") == true && result.json.isNull("item"))
        }

        val error = result.message
        val unsupported = error.contains("method not found", ignoreCase = true) ||
            error.contains("unknown method", ignoreCase = true) ||
            error.contains("not implemented", ignoreCase = true) ||
            error.contains("unsupported", ignoreCase = true)
        return if (unsupported) null else false
    }

    fun uniqueName(context: Context, fsSpec: String, name: String): String {
        val stat = statExists(context, fsSpec, name)
        val existing = if (stat == null) listNames(context, fsSpec) else emptySet()
        if (stat == false || (stat == null && name !in existing)) return name
        val dot = name.lastIndexOf('.')
        val base = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        var i = 1
        while (true) {
            val candidate = "$base ($i)$ext"
            val candidateExists = if (stat == null) {
                candidate in existing
            } else {
                statExists(context, fsSpec, candidate) == true
            }
            if (!candidateExists) break
            i++
        }
        return "$base ($i)$ext"
    }

    /**
     * "_config": {"Inplace": true} отключает временные .partial-файлы и переименование после
     * загрузки — пишем сразу под финальным именем. Убирает класс проблем с "осиротевшими"
     * .partial-файлами на серверах, которые не до конца поддерживают rename (замечено на OpenWrt).
     */
    private fun inplaceConfig(): JSONObject = JSONObject().apply {
        put("_config", JSONObject().apply { put("Inplace", true) })
    }

    data class CopyFileResult(val success: Boolean, val message: String, val targetName: String)

    private fun asyncJobId(json: JSONObject?): Long? {
        val id = json?.optLong("jobid", 0L) ?: 0L
        return id.takeIf { it > 0L }
    }

    /** Runs a potentially slow RPC operation as a rclone job and reports core/stats progress. */
    private fun copyFileAsync(
        context: Context,
        body: JSONObject,
        onProgress: ((bytes: Long, totalBytes: Long) -> Unit)?
    ): RpcResult {
        val asyncBody = JSONObject(body.toString()).put("_async", true)
        val started = call(context, "operations/copyfile", asyncBody)
        val jobId = asyncJobId(started.json)
        if (!started.success || jobId == null) {
            // Старый librclone мог проигнорировать _async и уже выполнить операцию синхронно.
            // Повторный copyfile здесь опасен: он создаст второй файл или перезапишет первый.
            return started
        }

        val deadline = System.currentTimeMillis() + CALL_TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            val stats = call(
                context,
                "core/stats",
                // У каждого async-job rclone есть собственная группа вида job/<id>.
                // Общая группа давала сумму старых и параллельных передач, из-за чего
                // для файла в несколько мегабайт отображались гигабайты.
                JSONObject().put("group", "job/$jobId"),
                log = false
            )
            val statsJson = stats.json
            val bytes = statsJson?.optLong("bytes", 0L) ?: 0L
            val totalBytes = statsJson?.optLong("totalBytes", 0L) ?: 0L
            onProgress?.invoke(bytes, totalBytes)

            // Для асинхронных RC-задач endpoint называется job/status, а не
            // core/jobstatus. Несуществующий endpoint приводил к бесконечному
            // ожиданию до 10 минут при неизменном прогрессе 0%.
            val status = call(
                context,
                "job/status",
                JSONObject().put("jobid", jobId),
                log = true
            )
            val statusJson = status.json
            if (!status.success && status.message.contains("job not found", ignoreCase = true)) {
                return RpcResult(false, statusJson, "rclone больше не видит job $jobId — операция завершилась без доступного статуса")
            }
            if (status.success && statusJson?.optBoolean("finished", false) == true) {
                val success = statusJson.optBoolean("success", false)
                val error = statusJson.optString("error", "")
                return if (success) RpcResult(true, statusJson, "OK")
                else RpcResult(false, statusJson, error.ifBlank { "Асинхронная операция rclone завершилась с ошибкой" })
            }
            Thread.sleep(250L)
        }
        return RpcResult(false, null, "Таймаут асинхронного копирования (${CALL_TIMEOUT_MS / 1000}с)")
    }

    /** Копирует один локальный файл [localDir]/[localName] в папку [dstFsSpec] (уже вида "remoteName:/путь"), с подбором уникального имени. */
    fun copyLocalFile(
        context: Context,
        localDir: String,
        localName: String,
        dstFsSpec: String,
        onProgress: ((bytes: Long, totalBytes: Long) -> Unit)? = null
    ): CopyFileResult {
        val target = uniqueName(context, dstFsSpec, localName)
        val body = JSONObject().apply {
            put("srcFs", localDir)
            put("srcRemote", localName)
            put("dstFs", dstFsSpec)
            put("dstRemote", target)
        }
        mergeInto(body, inplaceConfig())
        val result = copyFileAsync(context, body, onProgress)
        return CopyFileResult(result.success, result.message, target)
    }

    /**
     * Проверка "файл реально есть на сервере" через УЖЕ ОТКРЫТОЕ соединение [fsSpec]
     * (то же самое, которым шла запись). Раньше здесь создавалось отдельное, полностью
     * независимое подключение для перестраховки — но настоящая причина прошлых ложных
     * "успехов" была в другом (путь неправильно склеивался, см. историю) и уже исправлена.
     * Повторный логин на каждый файл был просто лишними затратами времени — особенно
     * заметно на Mega, где вход в аккаунт сам по себе не мгновенный.
     */
    fun verifyFileExists(context: Context, fsSpec: String, fileName: String): Boolean {
        val found = statExists(context, fsSpec, fileName)
            ?: listNames(context, fsSpec).contains(fileName)
        Logger.log(context, "rclone", "проверка '$fileName' в '$fsSpec' -> found=$found")
        return found
    }

    /** Рекурсивно копирует (или перемещает) целую локальную папку в [dstBaseFsSpec] (уже вида "remoteName:/путь") под новым подкаталогом с именем [folderName]. */
    fun copyLocalFolder(context: Context, localFolderPath: String, folderName: String, dstBaseFsSpec: String, move: Boolean): CopyFileResult {
        val target = uniqueName(context, dstBaseFsSpec, folderName)
        // dstBaseFsSpec уже вида "remoteName:/путь" — просто дописываем имя новой папки через "/".
        val fullDstFs = dstBaseFsSpec.trimEnd('/') + "/" + target
        val body = JSONObject().apply {
            put("srcFs", localFolderPath)
            put("dstFs", fullDstFs)
        }
        mergeInto(body, inplaceConfig())
        val result = call(context, if (move) "sync/move" else "sync/copy", body)
        return CopyFileResult(result.success, result.message, target)
    }

    private fun mergeInto(target: JSONObject, extra: JSONObject) {
        extra.keys().forEach { key -> target.put(key, extra.get(key)) }
    }
}
