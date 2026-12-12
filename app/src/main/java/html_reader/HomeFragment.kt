package com.html_reader

import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.html_reader.files.NetworkDisplayHelper
import core.common.NetworkHostValidator
import core.common.UrlCredentialSanitizer
import core.data.repo.NetworkConfigRepository
import core.database.entity.NetworkConfigEntity
import core.database.entity.enums.NetworkProtocol
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

class HomeFragment : Fragment(R.layout.fragment_home) {
    private lateinit var recentsButton: Button
    private lateinit var favoritesButton: Button
    private lateinit var actionsContainer: LinearLayout
    private lateinit var homeRoot: View
    private lateinit var localList: ListView
    private lateinit var sdCardList: ListView
    private lateinit var networkList: ListView
    private val listHeightControllers = mutableListOf<HomeListHeightController>()
    private var actionLayoutListener: View.OnLayoutChangeListener? = null
    private var pendingQuickLayoutRunnable: Runnable? = null
    
    private lateinit var networkConfigRepository: NetworkConfigRepository
    
    private val localDirs = mutableListOf<String>()
    private val sdCardDirs = mutableListOf<String>()
    private val networkConfigs = mutableListOf<NetworkConfigEntity>()

    private val safPicker = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            val resolver = requireContext().contentResolver
            val readWriteFlags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            if (runCatching { resolver.takePersistableUriPermission(uri, readWriteFlags) }.isFailure) {
                runCatching { resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            }
            (activity as? MainActivity)?.showDirectoryModeWithSafTree(uri.toString())
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        homeRoot = view
        val context = requireContext()
        networkConfigRepository = FilesRuntime.networkConfigRepository(context)

        recentsButton = view.findViewById(R.id.home_recents_button)
        favoritesButton = view.findViewById(R.id.home_favorites_button)
        actionsContainer = view.findViewById(R.id.home_actions_container)
        localList = view.findViewById(R.id.home_local_list)
        sdCardList = view.findViewById(R.id.home_sd_list)
        networkList = view.findViewById(R.id.home_network_list)
        bindQuickActionLayout(view)

        recentsButton.setOnClickListener {
            (activity as? MainActivity)?.showRecentsPage()
        }
        
        favoritesButton.setOnClickListener {
            (activity as? MainActivity)?.showFavoritesPage()
        }

        // Initialize Local List (Standard directories)
        val defaultLocal = android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS).absolutePath
        localDirs.clear()
        localDirs.add(getString(R.string.home_local_downloads))
        localList.adapter = ArrayAdapter(context, R.layout.item_home_rect, localDirs)
        listHeightControllers += HomeListHeightController(localList, localList.adapter, maxVisibleRows = 1)
        localList.setOnItemClickListener { _, _, _, _ ->
            (activity as? MainActivity)?.showDirectoryModeWithPath(defaultLocal)
        }

        checkAndRequestStoragePermission()

        // Initialize SD Card List (Check external storage)
        val externalDirs = context.getExternalFilesDirs(null)
        sdCardDirs.clear()
        if (externalDirs.size > 1) {
            // Usually index 1 is SD card
            externalDirs.drop(1).filterNotNull().forEach { file ->
                // Try to find root of SD card from app private dir
                // Path usually: /storage/XXXX-XXXX/Android/data/pkg/files
                val root = file.absolutePath.substringBefore("/Android/data")
                sdCardDirs.add(root)
            }
        }
        val addSdCardLabel = getString(R.string.home_sd_add_saf)
        val sdCardRows = HomeSourceEntries.includeSdAuthorizationEntry(sdCardDirs.toList(), addSdCardLabel)
        sdCardDirs.clear()
        sdCardDirs.addAll(sdCardRows)
        sdCardList.adapter = ArrayAdapter(context, R.layout.item_home_rect, sdCardDirs)
        listHeightControllers += HomeListHeightController(sdCardList, sdCardList.adapter, maxVisibleRows = 3)
        sdCardList.setOnItemClickListener { _, _, position, _ ->
            val path = sdCardDirs[position]
            if (path == addSdCardLabel) {
                safPicker.launch(null)
            } else {
                (activity as? MainActivity)?.showDirectoryModeWithPath(path)
            }
        }

        // Initialize Network List
        val netAdapter = ArrayAdapter(context, R.layout.item_home_rect, mutableListOf<String>())
        networkList.adapter = netAdapter
        listHeightControllers += HomeListHeightController(networkList, netAdapter, maxVisibleRows = 4)
        networkList.setOnItemClickListener { _, _, position, _ ->
            if (position == networkConfigs.size) {
                // Add new
                showAddNetworkDialog()
            } else {
                val config = networkConfigs[position]
                (activity as? MainActivity)?.showDirectoryModeWithNetwork(config.id)
            }
        }
        
        viewLifecycleOwner.lifecycleScope.launch {
            networkConfigRepository.observeAll().collect { configs ->
                networkConfigs.clear()
                networkConfigs.addAll(configs)
                val display = configs.map {
                    val meaningful = NetworkDisplayHelper.meaningfulName(it.name, it.protocol)
                    if (meaningful == null) {
                        "${it.protocol.name} (${it.host})"
                    } else {
                        "${it.protocol.name}: $meaningful (${it.host})"
                    }
                }.toMutableList()
                display.add(getString(R.string.home_network_add_hint))
                netAdapter.clear()
                netAdapter.addAll(display)
                netAdapter.notifyDataSetChanged()
            }
        }
    }

    override fun onDestroyView() {
        listHeightControllers.forEach(HomeListHeightController::close)
        listHeightControllers.clear()
        pendingQuickLayoutRunnable?.let(homeRoot::removeCallbacks)
        pendingQuickLayoutRunnable = null
        actionLayoutListener?.let(homeRoot::removeOnLayoutChangeListener)
        actionLayoutListener = null
        super.onDestroyView()
    }

    private fun bindQuickActionLayout(root: View) {
        val listener = View.OnLayoutChangeListener { _, left, _, right, _, _, _, _, _ ->
            updateQuickActionLayout(right - left)
        }
        actionLayoutListener = listener
        root.addOnLayoutChangeListener(listener)
        val runnable = Runnable { updateQuickActionLayout(root.width) }
        pendingQuickLayoutRunnable = runnable
        root.post(runnable)
    }

    private fun updateQuickActionLayout(widthPx: Int) {
        if (!isAdded || view == null || !::actionsContainer.isInitialized || widthPx <= 0) return
        val availableWidth = actionsContainer.width.takeIf { it > 0 }
            ?: (widthPx - homeRoot.paddingLeft - homeRoot.paddingRight)
        HomeQuickActionLayoutHelper.apply(
            container = actionsContainer,
            recentButton = recentsButton,
            favoritesButton = favoritesButton,
            availableWidthPx = availableWidth,
            density = resources.displayMetrics.density,
            fontScale = resources.configuration.fontScale
        )
    }

    private fun showAddNetworkDialog() {
        val view = LayoutInflater.from(requireContext()).inflate(R.layout.dialog_add_network, null)
        val nameInput = view.findViewById<EditText>(R.id.net_name)
        val hostInput = view.findViewById<EditText>(R.id.net_host)
        val portInput = view.findViewById<EditText>(R.id.net_port)
        val userInput = view.findViewById<EditText>(R.id.net_user)
        val passInput = view.findViewById<EditText>(R.id.net_pass)
        val typeSpinner = view.findViewById<Spinner>(R.id.net_type)
        val ftpWarning = view.findViewById<TextView>(R.id.net_ftp_warning)
        
        typeSpinner.adapter = ArrayAdapter(
            requireContext(),
            android.R.layout.simple_spinner_dropdown_item,
            listOf(
                getString(R.string.home_network_type_smb),
                getString(R.string.home_network_type_ftp)
            )
        )
        typeSpinner.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, itemView: View?, position: Int, id: Long) {
                ftpWarning.visibility = if (position == 1) View.VISIBLE else View.GONE
            }

            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) = Unit
        }

        AlertDialog.Builder(requireContext())
            .setTitle(R.string.home_network_add_title)
            .setView(view)
            .setPositiveButton(R.string.home_action_save) { _, _ ->
                saveNetworkConfigFromDialog(
                    name = nameInput.text.toString().trim(),
                    host = hostInput.text.toString().trim(),
                    portText = portInput.text.toString().trim(),
                    user = userInput.text.toString().trim(),
                    pass = passInput.text.toString(),
                    protocol = if (typeSpinner.selectedItemPosition == 0) NetworkProtocol.SMB else NetworkProtocol.FTP
                )
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun saveNetworkConfigFromDialog(
        name: String,
        host: String,
        portText: String,
        user: String,
        pass: String,
        protocol: NetworkProtocol
    ) {
        val resolvedPort = if (portText.isEmpty()) {
            if (protocol == NetworkProtocol.FTP) 21 else 445
        } else {
            portText.toIntOrNull()?.takeIf(NetworkHostValidator::isValidPort)
        } ?: run {
            Toast.makeText(requireContext(), getString(R.string.home_network_input_invalid), Toast.LENGTH_SHORT).show()
            return
        }
        val valid = name.isNotBlank() &&
            NetworkHostValidator.isValidHost(host) &&
            !NetworkHostValidator.containsControlChars(user) &&
            !NetworkHostValidator.containsControlChars(pass)
        if (!valid) {
            Toast.makeText(requireContext(), getString(R.string.home_network_input_invalid), Toast.LENGTH_SHORT).show()
            return
        }
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                networkConfigRepository.add(
                    NetworkConfigEntity(
                        name = name,
                        protocol = protocol,
                        host = host,
                        port = resolvedPort,
                        username = user,
                        password = pass,
                        defaultPath = "/"
                    )
                )
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (e: android.database.sqlite.SQLiteConstraintException) {
                Toast.makeText(requireContext(), getString(R.string.home_network_duplicate), Toast.LENGTH_SHORT).show()
            } catch (t: Throwable) {
                val safeMsg = UrlCredentialSanitizer.sanitizeText(t.message.orEmpty())
                    .ifBlank { getString(R.string.common_unknown_error) }
                Toast.makeText(requireContext(), safeMsg, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun checkAndRequestStoragePermission() {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
            if (!android.os.Environment.isExternalStorageManager()) {
                AlertDialog.Builder(requireContext())
                    .setTitle(R.string.home_permission_required_title)
                    .setMessage(R.string.home_permission_required_message)
                    .setPositiveButton(android.R.string.ok) { _, _ ->
                        val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION)
                        intent.data = Uri.parse("package:${requireContext().packageName}")
                        startActivity(intent)
                    }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
            }
        }
    }
}
