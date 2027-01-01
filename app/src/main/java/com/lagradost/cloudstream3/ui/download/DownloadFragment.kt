package com.lagradost.cloudstream3.ui.download

import android.app.Activity
import android.app.Dialog
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
import android.os.Build
import android.text.format.Formatter.formatShortFileSize
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.appcompat.app.AlertDialog
import androidx.core.content.edit
import androidx.core.view.isGone
import androidx.core.view.isVisible
import androidx.core.widget.doOnTextChanged
import androidx.fragment.app.activityViewModels
import androidx.preference.PreferenceManager
import com.lagradost.cloudstream3.CommonActivity.showToast
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.databinding.FragmentDownloadsBinding
import com.lagradost.cloudstream3.databinding.StreamInputBinding
import com.lagradost.cloudstream3.isEpisodeBased
import com.lagradost.cloudstream3.mvvm.Resource
import com.lagradost.cloudstream3.mvvm.safe
import com.lagradost.cloudstream3.mvvm.observe
import com.lagradost.cloudstream3.mvvm.observeNullable
import com.lagradost.cloudstream3.ui.BaseFragment
import com.lagradost.cloudstream3.ui.download.DownloadButtonSetup.handleDownloadClick
import com.lagradost.cloudstream3.ui.download.queue.DownloadQueueViewModel
import com.lagradost.cloudstream3.ui.player.BasicLink
import com.lagradost.cloudstream3.ui.player.GeneratorPlayer
import com.lagradost.cloudstream3.ui.player.LinkGenerator
import com.lagradost.cloudstream3.ui.player.OfflinePlaybackHelper.playUri
import com.lagradost.cloudstream3.ui.result.FOCUS_SELF
import com.lagradost.cloudstream3.ui.result.setLinearListLayout
import com.lagradost.cloudstream3.ui.settings.Globals.EMULATOR
import com.lagradost.cloudstream3.ui.settings.Globals.TV
import com.lagradost.cloudstream3.ui.settings.Globals.isLandscape
import com.lagradost.cloudstream3.ui.settings.Globals.isLayout
import com.lagradost.cloudstream3.ui.settings.SettingsFragmentScreen.launchSafe
import com.lagradost.cloudstream3.utils.AppContextUtils.loadResult
import com.lagradost.cloudstream3.utils.BackPressedCallbackHelper.attachBackPressedCallback
import com.lagradost.cloudstream3.utils.BackPressedCallbackHelper.detachBackPressedCallback
import com.lagradost.cloudstream3.utils.DOWNLOAD_EPISODE_CACHE
import com.lagradost.cloudstream3.utils.DataStore.getFolderName
import com.lagradost.cloudstream3.utils.UIHelper.dismissSafe
import com.lagradost.cloudstream3.utils.UIHelper.fixSystemBarsPadding
import com.lagradost.cloudstream3.utils.UIHelper.hideKeyboard
import com.lagradost.cloudstream3.utils.UIHelper.navigate
import com.lagradost.cloudstream3.utils.UIHelper.setAppBarNoScrollFlagsOnTV
import java.net.URI

const val DOWNLOAD_NAVIGATE_TO = "downloadpage"

class DownloadFragment : BaseFragment<FragmentDownloadsBinding>(
    BaseFragment.BindingCreator.Inflate(FragmentDownloadsBinding::inflate)
) {

    private val downloadViewModel: DownloadViewModel by activityViewModels()
    private val downloadQueueViewModel: DownloadQueueViewModel by activityViewModels()
    private var openFolderType: TvType? = null
    private var lastHeaderCards: List<VisualDownloadCached.Header> = emptyList()

    private fun View.setLayoutWidth(weight: Long) {
        val param = LinearLayout.LayoutParams(
            0,
            LinearLayout.LayoutParams.MATCH_PARENT,
            maxOf((weight / 1000000000f), 0.1f) // 100mb
        )
        this.layoutParams = param
    }

    override fun onDestroyView() {
        activity?.detachBackPressedCallback("Downloads")
        activity?.detachBackPressedCallback("DownloadsFolder")
        super.onDestroyView()
    }

    override fun fixLayout(view: View) {
        fixSystemBarsPadding(
            view,
            padBottom = isLandscape(),
            padLeft = isLayout(TV or EMULATOR)
        )
    }

    override fun onBindingCreated(binding: FragmentDownloadsBinding) {
        hideKeyboard()
        binding.downloadAppbar.setAppBarNoScrollFlagsOnTV()
        binding.downloadDeleteAppbar.setAppBarNoScrollFlagsOnTV()

        observe(downloadViewModel.headerCards) { cards ->
            when (cards) {
                is Resource.Success -> {
                    lastHeaderCards = cards.value
                    renderFolderOrItems(binding)
                    binding.downloadLoading.isVisible = false
                    binding.downloadList.isVisible = true
                }

                is Resource.Loading -> {
                    binding.downloadList.isVisible = false
                    binding.downloadLoading.isVisible = true
                }

                is Resource.Failure -> {
                    binding.downloadList.isVisible = true
                    binding.downloadLoading.isVisible = false
                }
            }
        }

        observe(downloadViewModel.availableBytes) {
            updateStorageInfo(
                binding.root.context,
                it,
                R.string.free_storage,
                binding.downloadFreeTxt,
                binding.downloadFree
            )
        }
        observe(downloadViewModel.usedBytes) {
            updateStorageInfo(
                binding.root.context,
                it,
                R.string.used_storage,
                binding.downloadUsedTxt,
                binding.downloadUsed
            )

            val hasBytes = it > 0
            if (hasBytes) {
                binding.downloadLoadingBytes.stopShimmer()
            } else binding.downloadLoadingBytes.startShimmer()

            binding.downloadBytesBar.isVisible = hasBytes
            binding.downloadLoadingBytes.isGone = hasBytes
        }
        observe(downloadViewModel.downloadBytes) {
            updateStorageInfo(
                binding.root.context,
                it,
                R.string.app_storage,
                binding.downloadAppTxt,
                binding.downloadApp
            )
        }
        observe(downloadQueueViewModel.childCards) { cards ->
            val size = cards.currentDownloads.size + cards.queue.size
            val context = binding.root.context
            val baseText = context.getString(R.string.download_queue)
            binding.downloadQueueText.text = if (size > 0) {
                "$baseText (${cards.currentDownloads.size}/$size)"
            } else {
                baseText
            }
        }

        observe(downloadViewModel.selectedBytes) {
            updateDeleteButton(downloadViewModel.selectedItemIds.value?.count() ?: 0, it)
        }

        binding.apply {
            btnDelete.setOnClickListener { view ->
                downloadViewModel.handleMultiDelete(view.context ?: return@setOnClickListener)
            }

            btnCancel.setOnClickListener {
                downloadViewModel.cancelSelection()
            }

            btnToggleAll.setOnClickListener {
                val allSelected = downloadViewModel.isAllHeadersSelected()
                if (allSelected) {
                    downloadViewModel.clearSelectedItems()
                } else {
                    downloadViewModel.selectAllHeaders()
                }
            }
        }

        observeNullable(downloadViewModel.selectedItemIds) { selection ->
            val isMultiDeleteState = selection != null
            val adapter = binding.downloadList.adapter as? DownloadAdapter
            adapter?.setIsMultiDeleteState(isMultiDeleteState)
            binding.downloadDeleteAppbar.isVisible = isMultiDeleteState
            binding.downloadAppbar.isGone = isMultiDeleteState

            if (selection == null) {
                activity?.detachBackPressedCallback("Downloads")
                return@observeNullable
            }
            activity?.attachBackPressedCallback("Downloads") {
                downloadViewModel.cancelSelection()
            }
            updateDeleteButton(selection.count(), downloadViewModel.selectedBytes.value ?: 0L)

            binding.btnDelete.isVisible = selection.isNotEmpty()
            binding.selectItemsText.isVisible = selection.isEmpty()

            val allSelected = downloadViewModel.isAllHeadersSelected()
            if (allSelected) {
                binding.btnToggleAll.setText(R.string.deselect_all)
            } else binding.btnToggleAll.setText(R.string.select_all)
        }

        val adapter = DownloadAdapter(
            { click -> handleItemClick(click) },
            { click ->
                if (click.action == DOWNLOAD_ACTION_DELETE_FILE) {
                    context?.let { ctx ->
                        downloadViewModel.handleSingleDelete(ctx, click.data.id)
                    }
                } else handleDownloadClick(click)
            },
            { itemId, isChecked ->
                if (isChecked) {
                    downloadViewModel.addSelected(itemId)
                } else downloadViewModel.removeSelected(itemId)
            },
            { folderType ->
                openFolderType = folderType
                renderFolderOrItems(binding)
            }
        )

        binding.downloadFolderBack.setOnClickListener {
            openFolderType = null
            renderFolderOrItems(binding)
        }

        binding.downloadList.apply {
            setHasFixedSize(true)
            setItemViewCacheSize(20)
            this.adapter = adapter
            setLinearListLayout(
                isHorizontal = false,
                nextRight = FOCUS_SELF,
                nextDown = R.id.download_queue_button,
            )
        }

        binding.apply {
            openLocalVideoButton.isGone = true
            downloadStreamButton.apply {
                isGone = isLayout(TV)
                setOnClickListener { showStreamInputDialog(it.context) }
            }

            downloadSortButton.setOnClickListener {
                showFilterDialog(it.context)
            }

            downloadQueueButton.setOnClickListener {
                activity?.navigate(R.id.action_navigation_global_to_navigation_download_queue)
            }

            downloadStreamButtonTv.isFocusableInTouchMode = isLayout(TV)
            downloadAppbar.isFocusableInTouchMode = isLayout(TV)

            downloadStreamButtonTv.setOnClickListener { showStreamInputDialog(it.context) }
            steamImageviewHolder.isVisible = isLayout(TV)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            binding.downloadList.setOnScrollChangeListener { _, _, scrollY, _, oldScrollY ->
                handleScroll(scrollY - oldScrollY)
            }
        }

        context?.let { downloadViewModel.updateHeaderList(it) }
    }

    private fun handleItemClick(click: DownloadHeaderClickEvent) {
        when (click.action) {
            DOWNLOAD_ACTION_GO_TO_CHILD -> {
                if (click.data.type.isEpisodeBased()) {
                    val folder =
                        getFolderName(DOWNLOAD_EPISODE_CACHE, click.data.id.toString())
                    activity?.navigate(
                        R.id.action_navigation_downloads_to_navigation_download_child,
                        DownloadChildFragment.newInstance(click.data.name, folder)
                    )
                }
            }

            DOWNLOAD_ACTION_LOAD_RESULT -> {
                activity?.loadResult(click.data.url, click.data.apiName, click.data.name)
            }
        }
    }

    private fun updateDeleteButton(count: Int, selectedBytes: Long) {
        val formattedSize = formatShortFileSize(context, selectedBytes)
        binding?.btnDelete?.text =
            getString(R.string.delete_format).format(count, formattedSize)
    }

    private fun updateStorageInfo(
        context: Context,
        bytes: Long,
        @StringRes stringRes: Int,
        textView: TextView?,
        view: View?
    ) {
        textView?.text = getString(R.string.storage_size_format).format(
            getString(stringRes),
            formatShortFileSize(context, bytes)
        )
        view?.setLayoutWidth(bytes)
    }

    private fun openLocalVideo() {
        val intent = Intent()
            .setAction(Intent.ACTION_GET_CONTENT)
            .setType("video/*")
            .addCategory(Intent.CATEGORY_OPENABLE)
            .addFlags(FLAG_GRANT_READ_URI_PERMISSION) // Request temporary access
        safe {
            videoResultLauncher.launchSafe(
                Intent.createChooser(
                    intent,
                    getString(R.string.open_local_video)
                )
            )
        }
    }

    private fun showStreamInputDialog(context: Context) {
        val dialog = Dialog(context, R.style.AlertDialogCustom)
        val binding = StreamInputBinding.inflate(dialog.layoutInflater)
        dialog.setContentView(binding.root)
        dialog.show()

        var preventAutoSwitching = false
        binding.hlsSwitch.setOnClickListener { preventAutoSwitching = true }

        binding.streamReferer.doOnTextChanged { text, _, _, _ ->
            if (!preventAutoSwitching) activateSwitchOnHls(text?.toString(), binding)
        }

        (activity?.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager)?.primaryClip?.getItemAt(
            0
        )?.text?.toString()?.let { copy ->
            val fixedText = copy.trim()
            binding.streamUrl.setText(fixedText)
            activateSwitchOnHls(fixedText, binding)
        }

        binding.applyBtt.setOnClickListener {
            val url = binding.streamUrl.text?.toString()
            if (url.isNullOrEmpty()) {
                showToast(R.string.error_invalid_url, Toast.LENGTH_SHORT)
            } else {
                val referer = binding.streamReferer.text?.toString()
                activity?.navigate(
                    R.id.global_to_navigation_player,
                    GeneratorPlayer.newInstance(
                        LinkGenerator(
                            listOf(BasicLink(url)),
                            extract = true,
                            refererUrl = referer,
                            id = url.hashCode()
                        ), 0
                    )
                )
                dialog.dismissSafe(activity)
            }
        }

        binding.cancelBtt.setOnClickListener {
            dialog.dismissSafe(activity)
        }
    }

    private fun activateSwitchOnHls(text: String?, binding: StreamInputBinding) {
        binding.hlsSwitch.isChecked = safe {
            URI(text).path?.substringAfterLast(".")?.contains("m3u")
        } == true
    }

    private fun handleScroll(dy: Int) {
        if (dy > 0) {
            binding?.downloadStreamButton?.shrink()
        } else if (dy < -5) {
            binding?.downloadStreamButton?.extend()
        }
    }

    private fun renderFolderOrItems(binding: FragmentDownloadsBinding) {
        val adapter = binding.downloadList.adapter as? DownloadAdapter ?: return
        val prefs = PreferenceManager.getDefaultSharedPreferences(binding.root.context)
        val hiddenFolders = prefs.getStringSet("hidden_download_folders", emptySet()).orEmpty()
        val hiddenSources = prefs.getStringSet("hidden_download_sources", emptySet()).orEmpty()
        val visibleCards = lastHeaderCards.filter {
            it.data.type.name !in hiddenFolders && it.data.apiName !in hiddenSources
        }

        val folderType = openFolderType
        if (folderType != null) {
            val itemsInFolder = visibleCards.filter { it.data.type == folderType }
            if (itemsInFolder.isEmpty()) {
                openFolderType = null
            } else {
                binding.downloadFolderHeader.isVisible = true
                binding.downloadFolderTitle.text = folderType.name
                activity?.attachBackPressedCallback("DownloadsFolder") {
                    openFolderType = null
                    renderFolderOrItems(binding)
                }
                adapter.submitList(itemsInFolder)
                binding.textNoDownloads.isVisible = false
                return
            }
        }

        binding.downloadFolderHeader.isVisible = false
        activity?.detachBackPressedCallback("DownloadsFolder")

        val folders = visibleCards
            .groupBy { it.data.type }
            .map { (type, items) ->
                VisualDownloadCached.Folder(
                    type = type,
                    folderName = type.name,
                    itemCount = items.size,
                    poster = null,
                    currentBytes = items.sumOf { it.currentBytes },
                    totalBytes = items.sumOf { it.totalBytes },
                )
            }
        adapter.submitList(folders)
        binding.textNoDownloads.isVisible = folders.isEmpty()
    }

    private fun showFilterDialog(context: Context) {
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        val hiddenFolders = prefs.getStringSet("hidden_download_folders", emptySet()).orEmpty().toMutableSet()
        val hiddenSources = prefs.getStringSet("hidden_download_sources", emptySet()).orEmpty().toMutableSet()

        val folderNames = lastHeaderCards.map { it.data.type.name }.distinct().sorted()
        val sourceNames = lastHeaderCards.mapNotNull { it.data.apiName.takeIf { s -> s.isNotBlank() } }.distinct().sorted()

        if (folderNames.isEmpty() && sourceNames.isEmpty()) {
            showToast(R.string.downloads_empty, Toast.LENGTH_SHORT)
            return
        }

        val entries = mutableListOf<Pair<Boolean, String>>()
        folderNames.forEach { entries.add(true to it) }
        sourceNames.forEach { entries.add(false to it) }

        val labels = entries.map { (isFolder, name) ->
            if (isFolder) "Folder: $name" else "Source: $name"
        }.toTypedArray()

        val checked = entries.map { (isFolder, name) ->
            if (isFolder) name !in hiddenFolders else name !in hiddenSources
        }.toBooleanArray()

        AlertDialog.Builder(context)
            .setTitle(R.string.sort)
            .setMultiChoiceItems(labels, checked) { _, which, isChecked ->
                val (isFolder, name) = entries[which]
                val targetSet = if (isFolder) hiddenFolders else hiddenSources
                if (isChecked) targetSet.remove(name) else targetSet.add(name)
            }
            .setNeutralButton(R.string.all) { _, _ ->
                prefs.edit {
                    remove("hidden_download_folders")
                    remove("hidden_download_sources")
                }
                binding?.let { renderFolderOrItems(it) }
            }
            .setPositiveButton(android.R.string.ok) { _, _ ->
                prefs.edit {
                    putStringSet("hidden_download_folders", hiddenFolders)
                    putStringSet("hidden_download_sources", hiddenSources)
                }
                binding?.let { renderFolderOrItems(it) }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    // Open local video from files using content provider x safeFile
    private val videoResultLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode != Activity.RESULT_OK) return@registerForActivityResult
        val selectedVideoUri = result.data?.data ?: return@registerForActivityResult
        playUri(activity ?: return@registerForActivityResult, selectedVideoUri)
    }
}