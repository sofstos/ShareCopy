package com.sofstos.sharecopy

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView

class MainActivity : AppCompatActivity() {

    private lateinit var store: SettingsStore
    private lateinit var adapter: InstanceAdapter
    private lateinit var recycler: RecyclerView
    private lateinit var copyProgressPanel: View
    private lateinit var copyProgressText: TextView
    private lateinit var copyProgressBar: ProgressBar
    private var unsubscribeProgress: (() -> Unit)? = null
    private var unsubscribeDetails: (() -> Unit)? = null
    private var detailsDialog: AlertDialog? = null
    private var detailsText: TextView? = null

    // Если не null — очередной результат SAF-пикера должен заменить treeUri
    // у уже существующей папки назначения с этим id (режим "Изменить папку (SAF)"),
    // а не создавать новую запись.
    private var pendingEditSafId: String? = null

    private val safPickerLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.OpenDocumentTree()
    ) { uri: Uri? ->
        if (uri != null) {
            contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
            val editId = pendingEditSafId
            if (editId != null) {
                pendingEditSafId = null
                val existing = store.getDestinations().firstOrNull { it.id == editId }
                if (existing != null) {
                    store.updateDestination(existing.copy(treeUri = uri.toString()))
                    refreshList()
                }
            } else {
                askNameAndSave(uri)
            }
        } else {
            pendingEditSafId = null
        }
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission()
    ) { /* без разрешения сервис копирования просто не покажет уведомление, не критично */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        if (Build.VERSION.SDK_INT >= 33) {
            val granted = androidx.core.content.ContextCompat.checkSelfPermission(
                this, android.Manifest.permission.POST_NOTIFICATIONS
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED
            if (!granted) notificationPermissionLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS)
        }

        store = SettingsStore(this)
        recycler = findViewById(R.id.recyclerDestinations)
        copyProgressPanel = findViewById(R.id.copyProgressPanel)
        copyProgressText = findViewById(R.id.copyProgressText)
        copyProgressBar = findViewById(R.id.copyProgressBar)
        copyProgressPanel.setOnClickListener { showCopyDetailsDialog() }
        recycler.layoutManager = LinearLayoutManager(this)
        adapter = InstanceAdapter(
            store.getInstances().toMutableList(),
            onClick = { instance -> editDestination(instance.primary) },
            onLongClick = { instance -> showDestinationActionsMenu(instance.primary); true }
        )
        recycler.adapter = adapter

        findViewById<TextView>(R.id.btnMenu).setOnClickListener {
            showActionsMenu()
        }
        findViewById<android.widget.Button>(R.id.btnCopyFolder).setOnClickListener {
            startActivity(Intent(this, FolderBrowserActivity::class.java))
        }

        refreshList()
    }

    override fun onStart() {
        super.onStart()
        unsubscribeProgress = CopyProgressBus.subscribe { progress ->
            runOnUiThread { renderCopyProgress(progress) }
        }
    }

    override fun onStop() {
        unsubscribeProgress?.invoke()
        unsubscribeProgress = null
        super.onStop()
    }

    private fun renderCopyProgress(progress: CopyProgressOverview) {
        val show = progress.active || progress.instances.any { it.message.isNotBlank() }
        copyProgressPanel.visibility = if (show) View.VISIBLE else View.GONE
        if (!show) return

        val percent = if (progress.totalBytes > 0L)
            ((progress.copiedBytes * 100L) / progress.totalBytes).coerceIn(0L, 100L)
        else 0L
        val activeCount = progress.instances.count { it.active }
        copyProgressText.text = "Копирование: $activeCount активн. — ${formatBytes(progress.copiedBytes)} из ${formatBytes(progress.totalBytes)}, осталось ${formatBytes(progress.remainingBytes)}, ${formatSpeed(progress.speedBytesPerSecond)}"

        if (progress.totalBytes > 0L) {
            copyProgressBar.isIndeterminate = false
            copyProgressBar.progress = percent.toInt()
        } else {
            copyProgressBar.isIndeterminate = progress.active
            if (!progress.active) copyProgressBar.progress = 100
        }
        detailsText?.let { renderCopyDetails(progress, it) }
    }

    private fun showCopyDetailsDialog() {
        if (detailsDialog?.isShowing == true) return
        val initialOverview = CopyProgressBus.current()
        val text = TextView(this).apply {
            setPadding(32, 8, 32, 16)
            // AlertDialog использует светлую поверхность. Цвет text_primary приложения
            // белый (#FFFFFF), поэтому раньше содержимое было белым на белом фоне.
            setTextColor(getColor(android.R.color.black))
            textSize = 14f
            // На некоторых прошивках пустой child ScrollView получает высоту 0
            // во время первого измерения AlertDialog. Формируем содержимое заранее
            // и задаём минимальную высоту, чтобы последующий setText был виден.
            minHeight = (120 * resources.displayMetrics.density).toInt()
            layoutParams = android.widget.FrameLayout.LayoutParams(
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                android.widget.FrameLayout.LayoutParams.WRAP_CONTENT
            )
        }
        renderCopyDetails(initialOverview, text)
        detailsText = text
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            addView(text)
        }
        detailsDialog = AlertDialog.Builder(this)
            .setTitle("Подробности копирования")
            .setView(scroll)
            .setPositiveButton(R.string.btn_close, null)
            .create()
        detailsDialog?.setOnDismissListener {
            unsubscribeDetails?.invoke()
            unsubscribeDetails = null
            detailsText = null
            detailsDialog = null
        }
        detailsDialog?.show()
        // Состояние могло измениться между initialOverview и созданием окна.
        renderCopyDetails(CopyProgressBus.current(), text)
        unsubscribeDetails = CopyProgressBus.subscribe { overview ->
            runOnUiThread { detailsText?.let { renderCopyDetails(overview, it) } }
        }
    }

    private fun renderCopyDetails(overview: CopyProgressOverview, target: TextView) {
        if (overview.instances.isEmpty()) {
            target.text = "Нет активных копирований"
            return
        }
        val builder = StringBuilder()
        overview.instances.forEachIndexed { index, instance ->
            val percent = if (instance.totalBytes > 0L)
                ((instance.copiedBytes * 100L) / instance.totalBytes).coerceIn(0L, 100L)
            else 0L
            builder.append("${index + 1}. ${instance.operation} → ${instance.destination}\n")
            builder.append("   ${if (instance.active) "Выполняется" else instance.message.ifBlank { "Завершено" }}; ")
            builder.append("$percent%, отправлено ${formatBytes(instance.copiedBytes)} из ${formatBytes(instance.totalBytes)}, ")
            builder.append("осталось ${formatBytes(instance.remainingBytes)}, ${formatSpeed(instance.speedBytesPerSecond)}\n")
            instance.items.forEach { item ->
                val state = when (item.state) {
                    CopyItemState.PENDING -> "ожидает"
                    CopyItemState.COPYING -> "копируется"
                    CopyItemState.DONE -> "готово"
                    CopyItemState.FAILED -> "ошибка"
                }
                builder.append("   • ${item.name}: $state, ${formatBytes(item.bytes)} из ${formatBytes(item.totalBytes)}\n")
                item.error?.takeIf { it.isNotBlank() }?.let { builder.append("     $it\n") }
            }
            if (index < overview.instances.lastIndex) builder.append("\n")
        }
        target.text = builder.toString()
    }

    private fun formatBytes(value: Long): String {
        if (value < 1024L) return "$value Б"
        val units = arrayOf("КБ", "МБ", "ГБ")
        var number = value.toDouble()
        var unit = 0
        while (number >= 1024 && unit < units.lastIndex) { number /= 1024; unit++ }
        return String.format(java.util.Locale.US, "%.1f %s", number, units[unit])
    }

    private fun formatSpeed(value: Long): String = if (value > 0L) "${formatBytes(value)}/с" else "скорость —"

    override fun onResume() {
        super.onResume()
        refreshList()
    }

    private fun refreshList() {
        val list = store.getInstances()
        adapter.updateItems(list)
        findViewById<android.widget.TextView>(R.id.textEmpty).visibility =
            if (list.isEmpty()) android.view.View.VISIBLE else android.view.View.GONE
    }

    // ---------- Меню действий (добавление папок, доступ ко всем файлам) ----------

    private fun showActionsMenu() {
        val view = layoutInflater.inflate(R.layout.dialog_menu_actions, null)
        val dialog = AlertDialog.Builder(this).setView(view).create()

        val menuFm = view.findViewById<TextView>(R.id.menuItemPickFileManager)
        val currentFmLabel = store.getFixedFileManagerLabel() ?: getString(R.string.fixed_fm_not_set)
        menuFm.text = getString(R.string.menu_pick_file_manager) + ": " + currentFmLabel

        val menuLogFolder = view.findViewById<TextView>(R.id.menuItemLogFolder)
        val currentLogFolder = store.getLogFolderPath() ?: getString(R.string.log_folder_not_set)
        menuLogFolder.text = getString(R.string.menu_log_folder) + ": " + currentLogFolder

        val checkVibration = view.findViewById<CheckBox>(R.id.menuCheckVibration)
        checkVibration.isChecked = store.isVibrationEnabled()
        checkVibration.setOnCheckedChangeListener { _, checked -> store.setVibrationEnabled(checked) }

        val checkSounds = view.findViewById<CheckBox>(R.id.menuCheckSounds)
        checkSounds.isChecked = store.isSoundsEnabled()
        checkSounds.setOnCheckedChangeListener { _, checked -> store.setSoundsEnabled(checked) }

        view.findViewById<TextView>(R.id.menuItemAddSaf).setOnClickListener {
            dialog.dismiss()
            safPickerLauncher.launch(null)
        }
        view.findViewById<TextView>(R.id.menuItemAddManual).setOnClickListener {
            dialog.dismiss()
            showManualPathDialog()
        }
        view.findViewById<TextView>(R.id.menuItemAddSftp).setOnClickListener {
            dialog.dismiss()
            showSftpDialog(null)
        }
        view.findViewById<TextView>(R.id.menuItemAddMega).setOnClickListener {
            dialog.dismiss()
            showMegaDialog(null)
        }
        view.findViewById<TextView>(R.id.menuItemAllFilesAccess).setOnClickListener {
            dialog.dismiss()
            requestAllFilesAccess()
        }
        view.findViewById<TextView>(R.id.menuItemUsageAccess).setOnClickListener {
            dialog.dismiss()
            requestUsageAccess()
        }
        menuFm.setOnClickListener {
            dialog.dismiss()
            showFileManagerPickerDialog()
        }
        menuLogFolder.setOnClickListener {
            dialog.dismiss()
            showLogFolderDialog()
        }

        dialog.show()
    }

    private fun askNameAndSave(treeUri: Uri) {
        val input = EditText(this).apply { hint = getString(R.string.hint_name) }
        AlertDialog.Builder(this)
            .setTitle(R.string.hint_name)
            .setView(input)
            .setPositiveButton(R.string.btn_save) { _, _ ->
                val name = input.text.toString().ifBlank { treeUri.lastPathSegment ?: "Папка" }
                store.addDestination(
                    Destination(name = name, type = DestType.SAF, treeUri = treeUri.toString())
                )
                refreshList()
            }
            .setNegativeButton(R.string.btn_cancel, null)
            .show()
    }

    private fun showManualPathDialog() {
        val view = layoutInflater.inflate(R.layout.dialog_add_manual_path, null)
        val editName = view.findViewById<EditText>(R.id.editName)
        val editPath = view.findViewById<EditText>(R.id.editPath)
        val checkRoot = view.findViewById<CheckBox>(R.id.checkUseRoot)

        AlertDialog.Builder(this)
            .setTitle(R.string.dialog_add_manual_title)
            .setView(view)
            .setPositiveButton(R.string.btn_save) { _, _ ->
                val path = editPath.text.toString().trim()
                if (path.isBlank()) {
                    Toast.makeText(this, R.string.hint_path, Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                val name = editName.text.toString().ifBlank { path }
                val useRoot = checkRoot.isChecked
                if (useRoot && !RootHelper.isRootAvailable()) {
                    Toast.makeText(this, R.string.error_root_unavailable, Toast.LENGTH_LONG).show()
                }
                store.addDestination(
                    Destination(name = name, type = DestType.MANUAL, path = path, useRoot = useRoot)
                )
                refreshList()
            }
            .setNegativeButton(R.string.btn_cancel, null)
            .show()
    }

    // ---------- Редактирование существующей папки назначения ----------

    private fun editDestination(dest: Destination) {
        when (dest.type) {
            DestType.MANUAL -> {
                val view = layoutInflater.inflate(R.layout.dialog_add_manual_path, null)
                val editName = view.findViewById<EditText>(R.id.editName)
                val editPath = view.findViewById<EditText>(R.id.editPath)
                val checkRoot = view.findViewById<CheckBox>(R.id.checkUseRoot)
                editName.setText(dest.name)
                editPath.setText(dest.path)
                checkRoot.isChecked = dest.useRoot

                AlertDialog.Builder(this)
                    .setTitle(R.string.dialog_edit_title)
                    .setView(view)
                    .setPositiveButton(R.string.btn_save) { _, _ ->
                        val path = editPath.text.toString().trim()
                        if (path.isBlank()) {
                            Toast.makeText(this, R.string.hint_path, Toast.LENGTH_SHORT).show()
                            return@setPositiveButton
                        }
                        val name = editName.text.toString().ifBlank { path }
                        val useRoot = checkRoot.isChecked
                        if (useRoot && !RootHelper.isRootAvailable()) {
                            Toast.makeText(this, R.string.error_root_unavailable, Toast.LENGTH_LONG).show()
                        }
                        store.updateDestination(dest.copy(name = name, path = path, useRoot = useRoot))
                        refreshList()
                    }
                    .setNeutralButton(R.string.btn_delete) { _, _ -> confirmDelete(dest) }
                    .setNegativeButton(R.string.btn_cancel, null)
                    .show()
            }
            DestType.SAF -> {
                val input = EditText(this).apply {
                    setText(dest.name)
                    hint = getString(R.string.hint_name)
                }
                AlertDialog.Builder(this)
                    .setTitle(R.string.dialog_edit_title)
                    .setView(input)
                    .setPositiveButton(R.string.btn_save) { _, _ ->
                        val name = input.text.toString().ifBlank { dest.name }
                        store.updateDestination(dest.copy(name = name))
                        refreshList()
                    }
                    .setNeutralButton(R.string.btn_change_saf_folder) { _, _ ->
                        pendingEditSafId = dest.id
                        safPickerLauncher.launch(null)
                    }
                    .setNegativeButton(R.string.btn_cancel, null)
                    .show()
            }
            DestType.SFTP -> showSftpDialog(dest)
            DestType.MEGA -> showMegaDialog(dest)
        }
    }

    private data class SftpRouteEditor(
        val id: String,
        val root: View,
        val name: EditText,
        val host: EditText,
        val port: EditText,
        val socksEnabled: Switch,
        val socksFields: View,
        val socksHost: EditText,
        val socksPort: EditText,
        val socksUser: EditText,
        val socksPassword: EditText
    )

    /** Подготавливает и параллельно проверяет все маршруты. Создание remote разрешено здесь, при сохранении настроек. */
    private fun prepareSftpRoutes(
        destination: Destination,
        routes: List<SftpRoute>,
        forceAll: Boolean,
        onDone: (Boolean, String) -> Unit
    ) {
        Thread {
            val executor = java.util.concurrent.Executors.newFixedThreadPool(routes.size.coerceAtLeast(1))
            val futures = routes.map { route ->
                executor.submit<Pair<Boolean, String>> {
                    val info = FileCopyEngine.rcloneBackendInfo(destination, route)
                    if (info == null) return@submit false to "${route.name}: не настроены параметры SFTP"
                    val (type, params, basePath) = info
                    val remote = RcloneHelper.routeRemoteName(destination.instanceId, route.id)
                    val prepared = if (forceAll) {
                        RcloneHelper.createOrReplaceRemote(this, remote, type, params, force = true)
                    } else {
                        val existingRemote = RcloneHelper.ensureRemote(this, remote, type, params)
                        if (existingRemote.success) existingRemote
                        else RcloneHelper.createOrReplaceRemote(this, remote, type, params, force = true)
                    }
                    if (!prepared.success) return@submit false to "${route.name}: ${prepared.message}"
                    val tested = RcloneHelper.testRemotePath(this, RcloneHelper.fsSpec(remote, basePath))
                    if (tested.success) true to "" else false to "${route.name}: ${tested.message}"
                }
            }
            val errors = futures.mapNotNull { future ->
                try {
                    val result = future.get()
                    result.second.takeIf { !result.first }
                } catch (e: Exception) {
                    e.message ?: e.javaClass.simpleName
                }
            }
            executor.shutdown()
            runOnUiThread { onDone(errors.isEmpty(), errors.joinToString("\n")) }
        }.start()
    }

    /** Диалог SFTP: общий login/path и произвольное число маршрутов host:port с индивидуальным SOCKS5. */
    private fun showSftpDialog(existing: Destination?) {
        val view = layoutInflater.inflate(R.layout.dialog_add_sftp, null)
        val editName = view.findViewById<EditText>(R.id.editSftpName)
        val editUser = view.findViewById<EditText>(R.id.editSftpUser)
        val editPassword = view.findViewById<EditText>(R.id.editSftpPassword)
        val editRemotePath = view.findViewById<EditText>(R.id.editSftpRemotePath)
        val routesContainer = view.findViewById<LinearLayout>(R.id.sftpRoutesContainer)
        val routeEditors = mutableListOf<SftpRouteEditor>()
        val initialRoutes = existing?.effectiveSftpRoutes()?.ifEmpty { null }
            ?: listOf(SftpRoute(host = ""))

        existing?.let {
            editName.setText(it.name)
            editUser.setText(it.sftpUser)
            editPassword.setText(it.sftpPassword)
            editRemotePath.setText(it.sftpRemotePath)
        }

        lateinit var refreshRoutes: () -> Unit
        fun makeEditor(route: SftpRoute): SftpRouteEditor {
            val row = layoutInflater.inflate(R.layout.item_sftp_route_editor, routesContainer, false)
            val editor = SftpRouteEditor(
                route.id,
                row,
                row.findViewById(R.id.editRouteName),
                row.findViewById(R.id.editRouteHost),
                row.findViewById(R.id.editRoutePort),
                row.findViewById(R.id.switchRouteSocks5),
                row.findViewById(R.id.routeSocksFields),
                row.findViewById(R.id.editRouteSocksHost),
                row.findViewById(R.id.editRouteSocksPort),
                row.findViewById(R.id.editRouteSocksUser),
                row.findViewById(R.id.editRouteSocksPassword)
            )
            editor.name.setText(route.name)
            editor.host.setText(route.host)
            editor.port.setText(route.port.toString())
            editor.socksEnabled.isChecked = route.socks5Enabled
            editor.socksHost.setText(route.socks5Host)
            editor.socksPort.setText(route.socks5Port.toString())
            editor.socksUser.setText(route.socks5User)
            editor.socksPassword.setText(route.socks5Password)
            editor.socksFields.visibility = if (route.socks5Enabled) View.VISIBLE else View.GONE
            editor.socksEnabled.setOnCheckedChangeListener { _, checked ->
                editor.socksFields.visibility = if (checked) View.VISIBLE else View.GONE
            }
            row.findViewById<View>(R.id.btnRouteUp).setOnClickListener {
                val index = routeEditors.indexOf(editor)
                if (index > 0) { routeEditors.add(index - 1, routeEditors.removeAt(index)); refreshRoutes() }
            }
            row.findViewById<View>(R.id.btnRouteDown).setOnClickListener {
                val index = routeEditors.indexOf(editor)
                if (index >= 0 && index < routeEditors.lastIndex) { routeEditors.add(index + 1, routeEditors.removeAt(index)); refreshRoutes() }
            }
            row.findViewById<View>(R.id.btnRouteDelete).setOnClickListener {
                if (routeEditors.size > 1) { routeEditors.remove(editor); refreshRoutes() }
                else Toast.makeText(this, "Должен остаться хотя бы один маршрут", Toast.LENGTH_SHORT).show()
            }
            return editor
        }
        refreshRoutes = {
            routesContainer.removeAllViews()
            routeEditors.forEachIndexed { index, editor ->
                editor.root.findViewById<TextView>(R.id.editRouteName)?.hint = "Название маршрута ${index + 1}"
                routesContainer.addView(editor.root)
            }
        }
        initialRoutes.forEach { routeEditors.add(makeEditor(it)) }
        refreshRoutes()
        view.findViewById<View>(R.id.btnAddSftpRoute).setOnClickListener {
            routeEditors.add(makeEditor(SftpRoute(name = "Маршрут ${routeEditors.size + 1}", host = "")))
            refreshRoutes()
        }

        val builder = AlertDialog.Builder(this)
            .setTitle(R.string.dialog_add_sftp_title)
            .setView(view)
            .setPositiveButton(R.string.btn_save, null)
            .setNegativeButton(R.string.btn_cancel, null)
        if (existing != null) builder.setNeutralButton(R.string.btn_delete) { _, _ -> confirmDelete(existing) }
        val dialog = builder.create()
        dialog.setOnShowListener {
            val saveButton = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            saveButton.setOnClickListener {
                val user = editUser.text.toString().trim()
                val password = editPassword.text.toString()
                val remotePath = editRemotePath.text.toString().trim().ifBlank { "/" }
                val routes = routeEditors.mapIndexed { index, editor ->
                    SftpRoute(
                        id = editor.id,
                        name = editor.name.text.toString().trim().ifBlank { "Маршрут ${index + 1}" },
                        host = editor.host.text.toString().trim(),
                        port = editor.port.text.toString().trim().toIntOrNull() ?: 22,
                        socks5Enabled = editor.socksEnabled.isChecked,
                        socks5Host = editor.socksHost.text.toString().trim().ifBlank { null },
                        socks5Port = editor.socksPort.text.toString().trim().toIntOrNull() ?: 1080,
                        socks5User = editor.socksUser.text.toString().trim().ifBlank { null },
                        socks5Password = editor.socksPassword.text.toString().ifBlank { null }
                    )
                }
                val invalid = routes.firstOrNull { it.host.isBlank() || (it.socks5Enabled && it.socks5Host.isNullOrBlank()) }
                if (user.isBlank() || invalid != null) {
                    Toast.makeText(this, "Заполните пользователя, host каждого маршрута и SOCKS5 host при его включении", Toast.LENGTH_LONG).show()
                    return@setOnClickListener
                }
                val first = routes.first()
                val name = editName.text.toString().trim().ifBlank { "$user@${first.host}" }
                val candidate = (existing ?: Destination(name = name, type = DestType.SFTP)).copy(
                    name = name, type = DestType.SFTP, sftpHost = first.host, sftpPort = first.port,
                    sftpUser = user, sftpPassword = password, sftpRemotePath = remotePath,
                    sftpBasePath = existing?.sftpBasePath ?: remotePath,
                    sftpRoutes = routes
                )
                saveButton.isEnabled = false
                dialog.setCancelable(false)
                dialog.setTitle(getString(R.string.dialog_add_sftp_title) + " — проверка маршрутов")
                val forceAll = existing != null && (
                    existing.sftpUser != candidate.sftpUser ||
                        existing.sftpPassword != candidate.sftpPassword ||
                        existing.effectiveSftpRoutes() != candidate.sftpRoutes
                    )
                prepareSftpRoutes(candidate, routes, forceAll) { ok, error ->
                    if (ok) {
                        store.updateDestination(candidate)
                        refreshList()
                        dialog.dismiss()
                    } else {
                        saveButton.isEnabled = true
                        dialog.setCancelable(true)
                        dialog.setTitle(R.string.dialog_add_sftp_title)
                        Toast.makeText(this, "Не удалось подготовить маршруты:\n$error", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
        dialog.show()
    }

    /** Диалог добавления/редактирования Mega-назначения (через rclone), с той же логикой проверки перед сохранением. */
    private fun showMegaDialog(existing: Destination?) {
        val view = layoutInflater.inflate(R.layout.dialog_add_mega, null)
        val editName = view.findViewById<EditText>(R.id.editMegaName)
        val editUser = view.findViewById<EditText>(R.id.editMegaUser)
        val editPassword = view.findViewById<EditText>(R.id.editMegaPassword)
        val editRemotePath = view.findViewById<EditText>(R.id.editMegaRemotePath)

        existing?.let {
            editName.setText(it.name)
            editUser.setText(it.megaUser)
            editPassword.setText(it.megaPassword)
            editRemotePath.setText(it.megaRemotePath)
        }

        val builder = AlertDialog.Builder(this)
            .setTitle(R.string.dialog_add_mega_title)
            .setView(view)
            .setPositiveButton(R.string.btn_save, null)
            .setNegativeButton(R.string.btn_cancel, null)
        if (existing != null) {
            builder.setNeutralButton(R.string.btn_delete) { _, _ -> confirmDelete(existing) }
        }
        val dialog = builder.create()

        dialog.setOnShowListener {
            val saveButton = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            saveButton.setOnClickListener {
                val user = editUser.text.toString().trim()
                val password = editPassword.text.toString()
                val remotePath = editRemotePath.text.toString().trim().ifBlank { "/" }
                val name = editName.text.toString().ifBlank { user }

                if (user.isBlank()) {
                    Toast.makeText(this, R.string.hint_mega_user, Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }

                val candidate = (existing ?: Destination(name = name, type = DestType.MEGA)).copy(
                    name = name,
                    type = DestType.MEGA,
                    megaUser = user,
                    megaPassword = password,
                    megaRemotePath = remotePath,
                    megaBasePath = existing?.megaBasePath ?: remotePath
                )

                if (existing != null) {
                    // Сохраняем локальные изменения независимо от состояния Mega.
                    store.updateDestination(candidate)
                    refreshList()
                    dialog.dismiss()

                    val connectionChanged = existing.megaUser != candidate.megaUser ||
                        existing.megaPassword != candidate.megaPassword
                    Thread {
                        val remoteName = RcloneHelper.remoteName(candidate.instanceId)
                        val (type, params, _) = FileCopyEngine.rcloneBackendInfo(candidate)!!
                        val ensured = if (connectionChanged) {
                            RcloneHelper.createOrReplaceRemote(this, remoteName, type, params, force = true)
                        } else {
                            val existingRemote = RcloneHelper.ensureRemote(this, remoteName, type, params)
                            if (existingRemote.success) existingRemote
                            else RcloneHelper.createOrReplaceRemote(this, remoteName, type, params, force = true)
                        }
                        val result = if (ensured.success) {
                            RcloneHelper.testRemotePath(this, RcloneHelper.fsSpec(remoteName, candidate.megaRemotePath ?: ""))
                        } else ensured
                        runOnUiThread {
                            Toast.makeText(
                                this,
                                if (result.success) "Подключение проверено" else "Проверка не удалась: ${result.message}",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    }.start()
                    return@setOnClickListener
                }

                saveButton.isEnabled = false
                dialog.setCancelable(false)
                dialog.setTitle(getString(R.string.dialog_add_mega_title) + " — " + getString(R.string.mega_testing))
                Thread {
                    val remoteName = RcloneHelper.remoteName(candidate.instanceId)
                    val (type, params, _) = FileCopyEngine.rcloneBackendInfo(candidate)!!
                    val ensured = RcloneHelper.createOrReplaceRemote(this, remoteName, type, params, force = true)
                    val testResult = if (ensured.success) RcloneHelper.testRemotePath(this, "$remoteName:$remotePath") else ensured
                    runOnUiThread {
                        if (testResult.success) {
                            if (existing != null) store.updateDestination(candidate) else store.addDestination(candidate)
                            refreshList()
                            dialog.dismiss()
                        } else {
                            saveButton.isEnabled = true
                            dialog.setCancelable(true)
                            dialog.setTitle(R.string.dialog_add_mega_title)
                            Toast.makeText(
                                this,
                                getString(R.string.mega_test_failed, testResult.message),
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    }
                }.start()
            }
        }
        dialog.show()
    }

    private fun showDestinationActionsMenu(dest: Destination) {
        val view = layoutInflater.inflate(R.layout.dialog_destination_actions, null)
        val dialog = AlertDialog.Builder(this).setTitle(dest.name).setView(view).create()

        val canOpenLocally = dest.type == DestType.SAF || dest.type == DestType.MANUAL
        val openSystemView = view.findViewById<TextView>(R.id.actionOpenSystem)
        val openFixedFmView = view.findViewById<TextView>(R.id.actionOpenFixedFm)
        val testRemoteView = view.findViewById<TextView>(R.id.actionTestRemote)
        val addPathView = view.findViewById<TextView>(R.id.actionAddPath)

        if (dest.type == DestType.SAF) addPathView.visibility = View.GONE
        addPathView.setOnClickListener {
            dialog.dismiss()
            store.getInstance(dest.instanceId)?.let { showAddPathDialog(it) }
        }

        if (canOpenLocally) {
            openSystemView.setOnClickListener {
                dialog.dismiss()
                openInSystem(dest)
            }
            openFixedFmView.setOnClickListener {
                dialog.dismiss()
                openInFixedFileManager(dest)
            }
        } else {
            // SFTP/Mega — удалённое хранилище, локальным файловым менеджером его не открыть.
            openSystemView.visibility = View.GONE
            openFixedFmView.visibility = View.GONE
        }
        if (dest.type == DestType.SFTP || dest.type == DestType.MEGA) {
            testRemoteView.setOnClickListener {
                dialog.dismiss()
                testRemoteDestination(dest)
            }
        } else {
            testRemoteView.visibility = View.GONE
        }
        view.findViewById<TextView>(R.id.actionDelete).setOnClickListener {
            dialog.dismiss()
            confirmDelete(dest)
        }

        dialog.show()
    }

    /** Добавляет только отображаемый путь, переиспользуя параметры существующего инстанса. */
    private fun showAddPathDialog(instance: DestinationInstance) {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(8, 0, 8, 0)
        }
        val name = EditText(this).apply {
            hint = "Название пути"
            isSingleLine = true
        }
        val path = EditText(this).apply {
            hint = when (instance.type) {
                DestType.SFTP -> "Удалённый путь, например /home/user/Documents"
                DestType.MEGA -> "Путь в Mega, например Documents"
                DestType.MANUAL -> "Локальный путь"
                DestType.SAF -> "Выберите папку через систему"
            }
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_URI
            isSingleLine = true
        }
        container.addView(name)
        if (instance.type != DestType.SAF) container.addView(path)

        val dialog = AlertDialog.Builder(this)
            .setTitle("Новый путь: ${instance.name}")
            .setView(container)
            .setPositiveButton(R.string.btn_save, null)
            .setNegativeButton(R.string.btn_cancel, null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val rawPath = path.text.toString().trim()
                if (rawPath.isBlank() && instance.type != DestType.SAF) {
                    Toast.makeText(this, "Укажи путь назначения", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                val pathName = name.text.toString().trim().ifBlank { rawPath }
                val source = instance.primary
                val newDestination = when (instance.type) {
                    DestType.SFTP -> source.copy(
                        id = java.util.UUID.randomUUID().toString(),
                        name = pathName,
                        sftpRemotePath = rawPath,
                        instanceId = instance.id
                    )
                    DestType.MEGA -> source.copy(
                        id = java.util.UUID.randomUUID().toString(),
                        name = pathName,
                        megaRemotePath = rawPath,
                        instanceId = instance.id
                    )
                    DestType.MANUAL -> source.copy(
                        id = java.util.UUID.randomUUID().toString(),
                        name = pathName,
                        path = rawPath,
                        instanceId = instance.id
                    )
                    DestType.SAF -> source.copy(
                        id = java.util.UUID.randomUUID().toString(),
                        name = pathName.ifBlank { "Путь ${instance.paths.size + 1}" },
                        instanceId = instance.id
                    )
                }
                store.addDestination(newDestination)
                refreshList()
                dialog.dismiss()
            }
        }
        dialog.show()
    }

    private fun testRemoteDestination(destination: Destination) {
        Toast.makeText(this, R.string.remote_test_started, Toast.LENGTH_SHORT).show()
        Thread {
            if (destination.type == DestType.SFTP) {
                val checks = try {
                    RcloneHelper.checkSftpRoutes(this, destination)
                } catch (e: Exception) {
                    emptyList<RcloneHelper.SftpRouteCheck>()
                }
                runOnUiThread { showSftpRouteDiagnostics(destination, checks) }
                return@Thread
            }
            val result = try {
                val info = FileCopyEngine.rcloneBackendInfo(destination)
                if (info == null) {
                    RcloneHelper.RpcResult(false, null, "не настроены параметры подключения")
                } else {
                    val (type, params, basePath) = info
                    val remoteName = RcloneHelper.remoteName(destination.instanceId)
                    val ensured = RcloneHelper.ensureRemote(this, remoteName, type, params)
                    if (ensured.success) {
                        RcloneHelper.testRemotePath(this, RcloneHelper.fsSpec(remoteName, basePath))
                    } else ensured
                }
            } catch (e: Exception) {
                RcloneHelper.RpcResult(false, null, e.message ?: e.javaClass.simpleName)
            }
            runOnUiThread {
                if (result.success) {
                    Toast.makeText(this, R.string.remote_test_ok, Toast.LENGTH_LONG).show()
                } else {
                    val error = result.message
                    val lower = error.lowercase()
                    val text = when {
                        listOf("password", "authentication", "permission denied", "access denied", "login")
                            .any { lower.contains(it) } -> getString(R.string.remote_test_auth_failed, error)
                        listOf("connection", "connect", "dial", "timeout", "timed out", "refused", "unreachable", "no route")
                            .any { lower.contains(it) } -> getString(R.string.remote_test_server_failed, error)
                        else -> getString(R.string.remote_test_failed, error)
                    }
                    Toast.makeText(this, text, Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    private fun showSftpRouteDiagnostics(
        destination: Destination,
        checks: List<RcloneHelper.SftpRouteCheck>
    ) {
        if (checks.isEmpty()) {
            AlertDialog.Builder(this)
                .setTitle("Маршруты SFTP — ${destination.name}")
                .setMessage("Маршруты не настроены")
                .setPositiveButton(R.string.btn_close, null)
                .show()
            return
        }
        val selectedIndex = checks.indexOfFirst { it.available }
        val text = buildString {
            append("Проверка выполнялась параллельно. Приоритет — сверху вниз.\n\n")
            checks.forEachIndexed { index, check ->
                val state = if (check.available) "ДОСТУПЕН" else "ОШИБКА"
                append("${index + 1}. ${check.route.name}: $state\n")
                append("   ${check.route.host}:${check.route.port}, ${check.elapsedMs} мс\n")
                if (check.route.socks5Enabled) {
                    append("   SOCKS5: ${check.route.socks5Host}:${check.route.socks5Port}\n")
                } else {
                    append("   SOCKS5: выключен\n")
                }
                if (!check.available) append("   Причина: ${check.message}\n")
                if (index == selectedIndex) append("   Выбран для передачи\n")
                append("\n")
            }
            if (selectedIndex < 0) append("Нет доступного маршрута.")
        }
        AlertDialog.Builder(this)
            .setTitle("Маршруты SFTP — ${destination.name}")
            .setMessage(text)
            .setPositiveButton(R.string.btn_close, null)
            .show()
    }

    private fun openInSystem(dest: Destination) {
        val intents = FolderOpenHelper.buildAllOpenFolderIntents(this, dest)
        if (intents.isEmpty()) {
            Toast.makeText(this, getString(R.string.error_open_folder_failed, dest.name), Toast.LENGTH_LONG).show()
            return
        }
        try {
            val chooser = Intent.createChooser(intents.first(), dest.name)
            if (intents.size > 1) {
                val extraIntents = mutableListOf<Intent>()
                for (i in 1 until intents.size) {
                    val resolved = packageManager.queryIntentActivities(intents[i], android.content.pm.PackageManager.MATCH_DEFAULT_ONLY)
                    for (ri in resolved) {
                        extraIntents.add(Intent(intents[i]).apply {
                            setClassName(ri.activityInfo.packageName, ri.activityInfo.name)
                        })
                    }
                }
                if (extraIntents.isNotEmpty()) {
                    chooser.putExtra(Intent.EXTRA_INITIAL_INTENTS, extraIntents.toTypedArray())
                }
            }
            startActivity(chooser)
        } catch (e: Exception) {
            Toast.makeText(this, getString(R.string.error_open_folder_failed, e.message ?: ""), Toast.LENGTH_LONG).show()
        }
    }

    private fun openInFixedFileManager(dest: Destination) {
        val pkg = store.getFixedFileManagerPackage()
        if (pkg.isNullOrBlank()) {
            Toast.makeText(this, R.string.error_fixed_fm_not_set, Toast.LENGTH_LONG).show()
            return
        }
        val intent = FolderOpenHelper.buildOpenFolderIntent(this, dest)
        if (intent == null) {
            Toast.makeText(this, getString(R.string.error_open_folder_failed, dest.name), Toast.LENGTH_LONG).show()
            return
        }
        intent.setPackage(pkg)
        try {
            startActivity(intent)
        } catch (e: Exception) {
            Toast.makeText(this, getString(R.string.error_open_folder_failed, e.message ?: ""), Toast.LENGTH_LONG).show()
        }
    }

    private fun showFileManagerPickerDialog() {
        val candidates = FolderOpenHelper.listFileManagerCandidates(this)
        if (candidates.isEmpty()) {
            Toast.makeText(this, R.string.fixed_fm_none_found, Toast.LENGTH_LONG).show()
            return
        }
        val labels = candidates.map { it.second }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(R.string.dialog_pick_file_manager_title)
            .setItems(labels) { _, which ->
                val (pkg, label) = candidates[which]
                store.setFixedFileManager(pkg, label)
                Toast.makeText(this, label, Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton(R.string.btn_cancel, null)
            .show()
    }

    private fun showLogFolderDialog() {
        val input = EditText(this).apply {
            hint = getString(R.string.hint_log_folder_path)
            setText(store.getLogFolderPath() ?: "")
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.dialog_log_folder_title)
            .setView(input)
            .setPositiveButton(R.string.btn_save) { _, _ ->
                val path = input.text.toString().trim()
                store.setLogFolderPath(path.ifBlank { null })
            }
            .setNeutralButton(R.string.btn_disable) { _, _ -> store.setLogFolderPath(null) }
            .setNegativeButton(R.string.btn_cancel, null)
            .show()
    }

    private fun confirmDelete(dest: Destination) {
        AlertDialog.Builder(this)
            .setTitle(dest.name)
            .setPositiveButton(R.string.btn_delete) { _, _ ->
                store.removeDestination(dest.id)
                refreshList()
            }
            .setNegativeButton(R.string.btn_cancel, null)
            .show()
    }

    private fun requestUsageAccess() {
        try {
            val intent = Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)
            intent.data = Uri.parse("package:$packageName")
            startActivity(intent)
        } catch (e: Exception) {
            try {
                startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
            } catch (e2: Exception) {
                Toast.makeText(this, e2.message ?: "?", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun requestAllFilesAccess() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION)
                intent.data = Uri.parse("package:$packageName")
                startActivity(intent)
            } catch (e: Exception) {
                startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
            }
        }
    }
}
