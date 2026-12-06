package com.sofstos.sharecopy

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView

class RemoteBrowserActivity : AppCompatActivity() {

    private lateinit var store: SettingsStore
    private lateinit var instance: DestinationInstance
    private lateinit var currentPathView: TextView
    private lateinit var statusView: TextView
    private lateinit var upButton: Button
    private lateinit var adapter: RemoteEntryAdapter

    private lateinit var basePath: String
    private var currentPath: String = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_remote_browser)

        val instanceId = intent.getStringExtra(EXTRA_INSTANCE_ID)
        if (instanceId.isNullOrBlank()) {
            finishWithError("Не указан инстанс подключения")
            return
        }
        store = SettingsStore(this)
        instance = store.getInstance(instanceId) ?: run {
            finishWithError("Инстанс подключения не найден")
            return
        }

        basePath = normalizePath(intent.getStringExtra(EXTRA_START_PATH) ?: instance.basePath.orEmpty())
        currentPath = basePath
        currentPathView = findViewById(R.id.textRemoteCurrentPath)
        statusView = findViewById(R.id.textRemoteBrowserStatus)
        upButton = findViewById(R.id.btnRemoteUp)
        adapter = RemoteEntryAdapter(mutableListOf()) { name -> openDirectory(name) }

        findViewById<RecyclerView>(R.id.recyclerRemoteEntries).apply {
            layoutManager = LinearLayoutManager(this@RemoteBrowserActivity)
            adapter = this@RemoteBrowserActivity.adapter
        }
        findViewById<Button>(R.id.btnRemoteRefresh).setOnClickListener { loadCurrentPath() }
        findViewById<Button>(R.id.btnRemoteSelect).setOnClickListener { selectCurrentPath() }
        upButton.setOnClickListener { goUp() }

        loadCurrentPath()
    }

    private fun loadCurrentPath() {
        currentPathView.text = displayPath(currentPath)
        upButton.isEnabled = currentPath != basePath
        statusView.visibility = View.VISIBLE
        statusView.text = getString(R.string.remote_browser_loading)

        Thread {
            try {
                val primary = instance.primary
                val remoteName: String
                val backend: Triple<String, Map<String, String>, String>?
                if (primary.type == DestType.SFTP) {
                    val route = RcloneHelper.selectSftpRoute(applicationContext, primary)
                    if (route == null) throw IllegalStateException("Нет доступного SFTP-маршрута")
                    backend = FileCopyEngine.rcloneBackendInfo(primary, route)
                    remoteName = RcloneHelper.routeRemoteName(primary.instanceId, route.id)
                } else {
                    backend = FileCopyEngine.rcloneBackendInfo(primary)
                    remoteName = RcloneHelper.remoteName(primary.instanceId)
                }
                if (backend == null) throw IllegalStateException("Не настроены параметры подключения")
                val (type, params, _) = backend
                val ready = RcloneHelper.ensureRemote(applicationContext, remoteName, type, params)
                if (!ready.success) throw IllegalStateException(ready.message)
                val entries = RcloneHelper.listRemoteEntries(
                    applicationContext,
                    RcloneHelper.fsSpec(remoteName, remotePathForBackend(primary.type, currentPath))
                )
                runOnUiThread {
                    adapter.updateItems(entries)
                    statusView.text = if (entries.isEmpty()) getString(R.string.remote_browser_empty) else ""
                    statusView.visibility = if (entries.isEmpty()) View.VISIBLE else View.GONE
                }
            } catch (e: Exception) {
                Logger.log(applicationContext, "remote-browser", "listing '$currentPath' failed: ${e.message}")
                runOnUiThread {
                    adapter.updateItems(emptyList())
                    statusView.visibility = View.VISIBLE
                    statusView.text = getString(R.string.remote_browser_error, e.message ?: "неизвестная ошибка")
                }
            }
        }.start()
    }

    private fun openDirectory(name: String) {
        currentPath = appendPath(currentPath, name, instance.type)
        loadCurrentPath()
    }

    private fun goUp() {
        if (currentPath == basePath) return
        currentPath = parentPath(currentPath, instance.type, basePath)
        loadCurrentPath()
    }

    private fun selectCurrentPath() {
        setResult(Activity.RESULT_OK, Intent().putExtra(EXTRA_SELECTED_PATH, currentPath))
        finish()
    }

    private fun normalizePath(path: String): String = when (instance.type) {
        DestType.SFTP -> {
            val p = path.trim()
            if (p.isBlank()) "/" else "/" + p.trim('/').let { if (it.isBlank()) "" else it }
        }
        DestType.MEGA -> path.trim('/')
        else -> path
    }

    private fun remotePathForBackend(type: DestType, path: String): String =
        if (type == DestType.SFTP) {
            if (path == "/") "/" else "/${path.trim('/')}"
        } else path.trim('/')

    private fun appendPath(path: String, name: String, type: DestType): String = if (type == DestType.SFTP) {
        if (path == "/") "/${name.trim('/')}" else "${path.trimEnd('/')}/${name.trim('/')}"
    } else {
        if (path.isBlank()) name.trim('/') else "${path.trimEnd('/')}/${name.trim('/')}"
    }

    private fun parentPath(path: String, type: DestType, root: String): String {
        if (path == root) return root
        val trimmed = path.trimEnd('/')
        val slash = trimmed.lastIndexOf('/')
        val parent = if (slash <= 0) if (type == DestType.SFTP) "/" else "" else trimmed.substring(0, slash)
        return if (parent.length < root.length || (type == DestType.SFTP && !parent.startsWith(root))) root else parent
    }

    private fun displayPath(path: String): String =
        if (path.isBlank()) "/" else path

    private fun finishWithError(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        finish()
    }

    companion object {
        const val EXTRA_INSTANCE_ID = "instance_id"
        const val EXTRA_START_PATH = "start_path"
        const val EXTRA_SELECTED_PATH = "selected_path"
    }
}
