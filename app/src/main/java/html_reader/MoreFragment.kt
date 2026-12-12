package com.html_reader

import android.app.AlertDialog
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.CheckBox
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.html_reader.backup.BackupStreamIo
import com.html_reader.backup.BackupTooLargeException
import com.html_reader.files.NetworkDisplayHelper
import core.common.NetworkHostValidator
import core.database.entity.FavoriteEntity
import core.database.entity.HistoryEntity
import core.database.entity.NetworkConfigEntity
import core.database.entity.TitleCacheEntity
import core.database.entity.enums.FavoriteType
import core.database.entity.enums.FileType
import core.database.entity.enums.NetworkProtocol
import core.database.entity.enums.SourceType
import java.io.IOException
import androidx.room.withTransaction
import core.backup.BackupTransactionRunner
import core.backup.JsonBackupManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MoreFragment : Fragment() {
    private val jsonBackupManager: JsonBackupManager by lazy {
        JsonBackupManager(
            favoritesRepo = FilesRuntime.favoritesRepository(requireContext()),
            historyRepo = ReaderRuntime.historyRepository(requireContext()),
            networkRepo = FilesRuntime.networkConfigRepository(requireContext()),
            titleCacheRepo = FilesRuntime.titleCacheRepository(requireContext()),
            transactionRunner = object : BackupTransactionRunner {
                override suspend fun <T> run(block: suspend () -> T): T =
                    CoreRuntime.database.withTransaction { block() }
            }
        )
    }
    private lateinit var addButton: Button
    private lateinit var editButton: Button
    private lateinit var deleteButton: Button
    private lateinit var openFavoritesButton: Button
    private lateinit var openSettingsButton: Button
    private lateinit var exportMetaButton: Button
    private lateinit var importMetaButton: Button
    private lateinit var statusLabel: TextView
    private lateinit var listView: ListView
    private lateinit var adapter: ArrayAdapter<String>
    private var statusDefaultColor: Int = 0
    private val configs = mutableListOf<NetworkConfigEntity>()
    private var selectedId: Long? = null
    private var backupOperationInProgress = false
    private val settingsPrefsName = "app_settings"
    private val themeModeKey = "theme_mode"
    private val backupSchemaVersion = 1
    private val exportLauncher = registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) {
            exportToUri(uri)
        }
    }
    private val importLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            importFromUri(uri)
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View = inflater.inflate(R.layout.fragment_more, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        addButton = view.findViewById(R.id.more_network_add)
        editButton = view.findViewById(R.id.more_network_edit)
        deleteButton = view.findViewById(R.id.more_network_delete)
        openFavoritesButton = view.findViewById(R.id.more_open_favorites)
        openSettingsButton = view.findViewById(R.id.more_open_settings)
        exportMetaButton = view.findViewById(R.id.more_export_meta)
        importMetaButton = view.findViewById(R.id.more_import_meta)
        statusLabel = view.findViewById(R.id.more_network_status)
        statusDefaultColor = statusLabel.currentTextColor
        listView = view.findViewById(R.id.more_network_list)
        adapter = ArrayAdapter(requireContext(), R.layout.item_home_rect, mutableListOf())
        listView.adapter = adapter
        showStatus(R.string.more_network_ready)

        listView.setOnItemClickListener { _, _, position, _ ->
            selectedId = configs.getOrNull(position)?.id
            renderList()
        }
        addButton.setOnClickListener { showEditDialog(null) }
        editButton.setOnClickListener {
            val selected = configs.firstOrNull { it.id == selectedId } ?: return@setOnClickListener
            showEditDialog(selected)
        }
        deleteButton.setOnClickListener {
            val id = selectedId ?: return@setOnClickListener
            viewLifecycleOwner.lifecycleScope.launch {
                FilesRuntime.networkConfigRepository(requireContext()).delete(id)
                selectedId = null
                showStatus(R.string.more_network_deleted, isSuccess = true)
            }
        }
        openFavoritesButton.setOnClickListener {
            (activity as? MainActivity)?.showFavoritesPage()
        }
        openSettingsButton.setOnClickListener {
            showSettingsDialog()
        }
        exportMetaButton.setOnClickListener {
            val fileName = "metadata_export_${System.currentTimeMillis()}.json"
            exportLauncher.launch(fileName)
        }
        importMetaButton.setOnClickListener {
            importLauncher.launch(arrayOf("application/json", "text/plain"))
        }
        viewLifecycleOwner.lifecycleScope.launch {
            FilesRuntime.networkConfigRepository(requireContext()).observeAll().collect { list ->
                configs.clear()
                configs.addAll(list.sortedBy { it.name.lowercase() })
                if (selectedId == null || configs.none { it.id == selectedId }) {
                    selectedId = configs.firstOrNull()?.id
                }
                renderList()
            }
        }
    }

    private data class NetworkDialogViews(
        val root: LinearLayout,
        val protocolSpinner: Spinner,
        val nameInput: EditText,
        val hostInput: EditText,
        val portInput: EditText,
        val userInput: EditText,
        val passwordInput: EditText,
        val pathInput: EditText,
        val anonymousCheck: CheckBox,
        val ftpWarning: TextView,
        val encodingSpinner: Spinner,
        val protocolValues: List<NetworkProtocol>,
        val encodingValues: List<String>
    )

    private fun showEditDialog(existing: NetworkConfigEntity?) {
        val decryptFailed = existing?.decryptFailed == true
        val views = buildNetworkDialogViews(decryptFailed)
        bindNetworkDialogState(views, existing, decryptFailed)
        val scrollContainer = ScrollView(requireContext()).apply { addView(views.root) }
        AlertDialog.Builder(requireContext())
            .setTitle(if (existing == null) R.string.more_network_add_title else R.string.more_network_edit_title)
            .setView(scrollContainer)
            .setPositiveButton(android.R.string.ok) { _, _ -> submitNetworkDialog(views, existing, decryptFailed) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun buildNetworkDialogViews(decryptFailed: Boolean): NetworkDialogViews {
        val context = requireContext()
        val errorColor = ContextCompat.getColor(context, R.color.colorError)
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (16 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad, pad, pad)
        }
        val protocolValues = listOf(NetworkProtocol.SMB, NetworkProtocol.FTP)
        val encodingValues = listOf("Auto", "UTF-8", "GBK", "Big5", "ISO-8859-1", "Shift_JIS", "Windows-1251")
        val protocolSpinner = Spinner(context).apply {
            adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, protocolValues.map { it.name })
        }
        val encodingSpinner = Spinner(context).apply {
            adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, encodingValues)
        }
        val nameInput = EditText(context).apply { hint = getString(R.string.more_network_name_hint) }
        val hostInput = EditText(context).apply { hint = getString(R.string.more_network_host_hint) }
        val portInput = EditText(context).apply {
            hint = getString(R.string.more_network_port_hint)
            inputType = InputType.TYPE_CLASS_NUMBER
        }
        val userInput = EditText(context).apply { hint = getString(R.string.more_network_user_hint) }
        val passwordInput = EditText(context).apply {
            hint = getString(R.string.more_network_password_hint)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val pathInput = EditText(context).apply { hint = getString(R.string.more_network_path_hint) }
        val anonymousCheck = CheckBox(context).apply { text = getString(R.string.more_network_ftp_anonymous) }
        val ftpWarning = TextView(context).apply {
            text = getString(R.string.network_ftp_cleartext_warning)
            setTextColor(errorColor)
            textSize = 12f
            setPadding(0, 4, 0, 4)
        }
        root.addView(protocolSpinner)
        root.addView(ftpWarning)
        root.addView(nameInput)
        root.addView(hostInput)
        root.addView(portInput)
        root.addView(anonymousCheck)
        if (decryptFailed) {
            root.addView(TextView(context).apply {
                text = getString(R.string.more_network_password_undecryptable)
                setTextColor(errorColor)
                textSize = 14f
                setPadding(0, 8, 0, 8)
            })
        }
        root.addView(userInput)
        root.addView(passwordInput)
        root.addView(pathInput)
        root.addView(encodingSpinner)
        return NetworkDialogViews(
            root, protocolSpinner, nameInput, hostInput, portInput,
            userInput, passwordInput, pathInput, anonymousCheck, ftpWarning,
            encodingSpinner, protocolValues, encodingValues
        )
    }

    private fun bindNetworkDialogState(
        views: NetworkDialogViews,
        existing: NetworkConfigEntity?,
        decryptFailed: Boolean
    ) {
        fun currentProtocol(): NetworkProtocol = views.protocolValues[views.protocolSpinner.selectedItemPosition]
        fun applyAuthUiState(protocol: NetworkProtocol, anonymous: Boolean) {
            val ftpMode = protocol == NetworkProtocol.FTP
            views.anonymousCheck.visibility = if (ftpMode) View.VISIBLE else View.GONE
            views.ftpWarning.visibility = if (ftpMode) View.VISIBLE else View.GONE
            val disableCredentialInput = ftpMode && anonymous
            views.userInput.isEnabled = !disableCredentialInput
            views.passwordInput.isEnabled = !disableCredentialInput
            if (disableCredentialInput) {
                views.userInput.setText("")
                views.passwordInput.setText("")
            }
        }
        if (existing != null) {
            views.protocolSpinner.setSelection(views.protocolValues.indexOf(existing.protocol).coerceAtLeast(0))
            views.nameInput.setText(existing.name)
            views.hostInput.setText(existing.host)
            views.portInput.setText(existing.port.toString())
            views.userInput.setText(existing.username)
            if (!decryptFailed) views.passwordInput.setText(existing.password)
            views.pathInput.setText(existing.defaultPath)
            views.anonymousCheck.isChecked = existing.protocol == NetworkProtocol.FTP && existing.username.isBlank()
            views.encodingSpinner.setSelection(views.encodingValues.indexOf(existing.encoding).coerceAtLeast(0))
        } else {
            views.protocolSpinner.setSelection(0)
            views.portInput.setText("445")
            views.pathInput.setText("/")
            views.anonymousCheck.isChecked = false
            views.encodingSpinner.setSelection(0)
        }
        applyAuthUiState(currentProtocol(), views.anonymousCheck.isChecked)
        views.protocolSpinner.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                val protocol = currentProtocol()
                val currentPort = views.portInput.text?.toString()?.trim().orEmpty()
                if (protocol == NetworkProtocol.FTP && (currentPort.isBlank() || currentPort == "445")) views.portInput.setText("21")
                if (protocol == NetworkProtocol.SMB && (currentPort.isBlank() || currentPort == "21")) views.portInput.setText("445")
                applyAuthUiState(protocol, views.anonymousCheck.isChecked)
            }

            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) = Unit
        }
        views.anonymousCheck.setOnCheckedChangeListener { _, isChecked -> applyAuthUiState(currentProtocol(), isChecked) }
    }

    private fun submitNetworkDialog(
        views: NetworkDialogViews,
        existing: NetworkConfigEntity?,
        decryptFailed: Boolean
    ) {
        val protocol = views.protocolValues[views.protocolSpinner.selectedItemPosition]
        val name = views.nameInput.text?.toString()?.trim().orEmpty()
        val host = views.hostInput.text?.toString()?.trim().orEmpty()
        val validPort = views.portInput.text?.toString()?.trim().orEmpty().toIntOrNull()
            ?.takeIf(NetworkHostValidator::isValidPort) ?: run {
                showStatus(R.string.more_network_invalid, isError = true)
                return
            }
        val useAnonymous = protocol == NetworkProtocol.FTP && views.anonymousCheck.isChecked
        val username = if (useAnonymous) "" else views.userInput.text?.toString()?.trim().orEmpty()
        val password = if (useAnonymous) "" else views.passwordInput.text?.toString().orEmpty()
        val path = views.pathInput.text?.toString()?.trim().orEmpty().ifBlank { "/" }
        val encoding = views.encodingValues[views.encodingSpinner.selectedItemPosition]
        val invalidInput = name.isBlank() ||
            !NetworkHostValidator.isValidHost(host) ||
            NetworkHostValidator.containsControlChars(username) ||
            NetworkHostValidator.containsControlChars(password) ||
            NetworkHostValidator.containsControlChars(path)
        if (invalidInput) {
            showStatus(R.string.more_network_invalid, isError = true)
            return
        }
        if (decryptFailed && password.isBlank() && !useAnonymous) {
            showStatus(R.string.more_network_password_undecryptable, isError = true)
            return
        }
        val entity = NetworkConfigEntity(
            id = existing?.id ?: 0L,
            name = name,
            protocol = protocol,
            host = host,
            port = validPort,
            username = username,
            password = password,
            defaultPath = path,
            encoding = encoding
        )
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                if (existing == null) {
                    selectedId = FilesRuntime.networkConfigRepository(requireContext()).add(entity)
                    showStatus(R.string.more_network_added, isSuccess = true)
                } else {
                    FilesRuntime.networkConfigRepository(requireContext()).update(entity)
                    selectedId = existing.id
                    showStatus(R.string.more_network_updated, isSuccess = true)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: android.database.sqlite.SQLiteConstraintException) {
                showStatus(R.string.more_network_duplicate, isError = true)
            } catch (t: Throwable) {
                android.util.Log.w("MoreFragment", "network_config_save_failed err=${t.javaClass.simpleName}")
                showStatus(R.string.common_unknown_error, isError = true)
            }
        }
    }

    private fun renderList() {
        adapter.clear()
        adapter.addAll(
            configs.map {
                val selected = if (it.id == selectedId) "▶ " else ""
                val authLabel = if (it.protocol == NetworkProtocol.FTP && it.username.isBlank()) {
                    getString(R.string.more_network_auth_anonymous)
                } else if (it.username.isBlank()) {
                    "-"
                } else {
                    it.username
                }
                val meaningful = NetworkDisplayHelper.meaningfulName(it.name, it.protocol)
                val cleanPath = NetworkDisplayHelper.trimProtocolPrefix(it.defaultPath, it.protocol)
                val nameSegment = meaningful?.let { "$it  •  " } ?: ""
                "$selected${it.protocol.name}  •  $nameSegment${it.host}:${it.port}  •  $authLabel  •  ${it.encoding}  •  $cleanPath"
            }
        )
        adapter.notifyDataSetChanged()
        val selectedIndex = configs.indexOfFirst { it.id == selectedId }
        if (selectedIndex >= 0) {
            listView.setItemChecked(selectedIndex, true)
        } else {
            listView.clearChoices()
        }
    }

    private fun showSettingsDialog() {
        val prefs = requireContext().getSharedPreferences(settingsPrefsName, android.content.Context.MODE_PRIVATE)
        val currentMode = prefs.getInt(themeModeKey, AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM)
        val options = arrayOf(
            getString(R.string.more_theme_system),
            getString(R.string.more_theme_light),
            getString(R.string.more_theme_dark)
        )
        val modeValues = intArrayOf(
            AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM,
            AppCompatDelegate.MODE_NIGHT_NO,
            AppCompatDelegate.MODE_NIGHT_YES
        )
        val checkedIndex = modeValues.indexOf(currentMode).takeIf { it >= 0 } ?: 0
        AlertDialog.Builder(requireContext())
            .setTitle(R.string.more_settings_theme_title)
            .setSingleChoiceItems(options, checkedIndex) { dialog, which ->
                val newMode = modeValues[which]
                prefs.edit().putInt(themeModeKey, newMode).apply()
                AppCompatDelegate.setDefaultNightMode(newMode)
                dialog.dismiss()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun exportToUri(uri: Uri) {
        if (!beginBackupOperation()) return
        val appContext = requireContext().applicationContext
        val manager = jsonBackupManager
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                if (view != null) showStatus(R.string.more_backup_working)
                val jsonText = manager.exportAll()
                withContext(Dispatchers.IO) {
                    val output = appContext.contentResolver.openOutputStream(uri)
                        ?: throw IOException("open output stream failed")
                    BackupStreamIo.writeUtf8(output, jsonText)
                }
                if (view != null) showStatus(R.string.more_export_success, isSuccess = true)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                if (view != null) showStatus(R.string.more_export_failed, isError = true)
            } finally {
                endBackupOperation()
            }
        }
    }

    private fun importFromUri(uri: Uri) {
        AlertDialog.Builder(requireContext())
            .setTitle(R.string.more_import_confirm_title)
            .setMessage(R.string.more_import_confirm_message)
            .setPositiveButton(android.R.string.ok) { _, _ -> performImport(uri) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun performImport(uri: Uri) {
        if (!beginBackupOperation()) return
        val appContext = requireContext().applicationContext
        val manager = jsonBackupManager
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                if (view != null) showStatus(R.string.more_backup_working)
                val text = withContext(Dispatchers.IO) {
                    val input = appContext.contentResolver.openInputStream(uri)
                        ?: throw IOException("open input stream failed")
                    BackupStreamIo.readUtf8(input, maxBackupBytes)
                }
                manager.importAll(text).getOrThrow()
                if (view != null) showStatus(R.string.more_import_success, isSuccess = true)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                if (view != null) {
                    val messageRes = if (t is BackupTooLargeException) {
                        R.string.more_backup_too_large
                    } else {
                        R.string.more_import_failed
                    }
                    showStatus(messageRes, isError = true)
                }
            } finally {
                endBackupOperation()
            }
        }
    }

    private fun beginBackupOperation(): Boolean {
        if (backupOperationInProgress) {
            showStatus(R.string.more_backup_busy, isError = true)
            return false
        }
        backupOperationInProgress = true
        return true
    }

    private fun endBackupOperation() {
        backupOperationInProgress = false
    }

    internal companion object {
        /**
         * 用户已确认的导入上限：20 MiB。
         * 测试可覆盖为更小值；生产默认使用 [BackupStreamIo.PROPOSED_MAX_BYTES]。
         */
        internal var maxBackupBytes: Long = BackupStreamIo.PROPOSED_MAX_BYTES
    }

    private fun showStatus(messageRes: Int, isSuccess: Boolean = false, isError: Boolean = false) {
        statusLabel.text = getString(messageRes)
        statusLabel.setTextColor(
            when {
                isError -> ContextCompat.getColor(requireContext(), R.color.colorError)
                isSuccess -> ContextCompat.getColor(requireContext(), R.color.colorSuccess)
                else -> statusDefaultColor
            }
        )
    }


}
