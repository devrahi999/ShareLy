package com.sharely.share.ui.main

import android.app.Dialog
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.doOnAttach
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import androidx.core.view.updatePadding
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.sharely.share.R
import com.sharely.share.ShareLyApp
import com.sharely.share.data.repository.FileQueueRepository
import com.sharely.share.data.repository.InstalledApp
import com.sharely.share.data.repository.InstalledAppsRepository
import com.sharely.share.data.repository.QueueTarget
import com.sharely.share.databinding.SheetInstalledAppsBinding
import com.sharely.share.ui.view.onBouncyClick
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

class InstalledAppsBottomSheet : BottomSheetDialogFragment() {
    private var binding: SheetInstalledAppsBinding? = null
    private val appsAdapter = InstalledAppsAdapter(::toggleSelection)
    private var installedApps: List<InstalledApp>? = null
    private var loadFailed = false
    private val selected = linkedSetOf<String>()
    private var query = ""

    override fun getTheme() = R.style.ThemeOverlay_ShareLy_InstalledApps

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        query = savedInstanceState?.getString(SEARCH_STATE).orEmpty()
        selected.addAll(savedInstanceState?.getStringArrayList(SELECTION_STATE).orEmpty())
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(SEARCH_STATE, query)
        outState.putStringArrayList(SELECTION_STATE, ArrayList(selected))
    }

    @Suppress("DEPRECATION") // Pre-30 uses a fitted window and the platform's IME resize path.
    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog =
        (super.onCreateDialog(savedInstanceState) as BottomSheetDialog).apply {
            window?.apply {
                val adjust = if (Build.VERSION.SDK_INT >= 30) {
                    // The edge-to-edge content handles IME insets itself; don't resize or pan it as well.
                    WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING
                } else {
                    navigationBarColor = if (Build.VERSION.SDK_INT < 26) Color.BLACK else context.getColor(R.color.color_surface)
                    WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                }
                setSoftInputMode(adjust or WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN)
            }
            behavior.apply {
                skipCollapsed = true
                isDraggable = false
                state = BottomSheetBehavior.STATE_EXPANDED
                maxHeight = (resources.displayMetrics.heightPixels * 0.88f).toInt()
                maxWidth = resources.getDimensionPixelSize(R.dimen.dashboard_max_width)
            }
        }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View =
        SheetInstalledAppsBinding.inflate(inflater, container, false).root

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) = with(SheetInstalledAppsBinding.bind(view)) {
        binding = this
        loadFailed = false
        ViewCompat.setAccessibilityPaneTitle(root, getString(R.string.app_transfer))
        root.requestFocus()
        if (Build.VERSION.SDK_INT >= 30) {
            (dialog as? BottomSheetDialog)?.behavior?.let { fitKeyboardInsets(root, it) }
        }
        appList.adapter = appsAdapter
        appList.itemAnimator = null
        searchInput.setText(query)
        searchInput.setSelection(query.length)
        searchInput.doAfterTextChanged {
            val next = it?.toString().orEmpty()
            if (query != next) {
                query = next
                render(scrollToTop = true)
            }
        }
        searchInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId != EditorInfo.IME_ACTION_SEARCH) return@setOnEditorActionListener false
            dialog?.window?.let { WindowCompat.getInsetsController(it, root).hide(WindowInsetsCompat.Type.ime()) }
            true
        }
        closeButton.onBouncyClick { dismiss() }
        clearSearchButton.onBouncyClick { searchInput.text?.clear() }
        addAppsButton.onBouncyClick(::enqueue)
        render()

        val repository = InstalledAppsRepository(requireContext())
        loadApps(repository)
    }

    private fun fitKeyboardInsets(root: View, behavior: BottomSheetBehavior<*>) {
        val left = root.paddingLeft
        val right = root.paddingRight
        val bottom = root.paddingBottom
        val restingHeight = behavior.maxHeight
        ViewCompat.setOnApplyWindowInsetsListener(root) { content, insets ->
            val safe = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            val imeBottom = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
            // Give back the space above the sheet while typing. Only the weighted list changes height.
            val maxHeight = if (imeBottom > safe.bottom) NO_HEIGHT_LIMIT else restingHeight
            if (behavior.maxHeight != maxHeight) {
                behavior.maxHeight = maxHeight
                content.requestLayout()
            }
            content.updatePadding(left = left + safe.left, right = right + safe.right, bottom = bottom + maxOf(safe.bottom, imeBottom))
            insets
        }
        root.doOnAttach { it.requestApplyInsets() }
    }

    private fun loadApps(repository: InstalledAppsRepository) {
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val apps = repository.load()
                installedApps = apps
                selected.retainAll(apps.mapTo(HashSet(), InstalledApp::packageName))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: RuntimeException) {
                Log.w("ShareLyApps", "Could not load installed apps", error)
                loadFailed = true
            }
            render()
        }
    }

    override fun onStart() {
        super.onStart()
        (dialog as? BottomSheetDialog)?.apply {
            findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)?.updateLayoutParams {
                height = ViewGroup.LayoutParams.MATCH_PARENT
            }
            behavior.state = BottomSheetBehavior.STATE_EXPANDED
        }
    }

    override fun onDestroyView() {
        binding?.appList?.adapter = null
        binding = null
        super.onDestroyView()
    }

    private fun render(scrollToTop: Boolean = false) {
        val ui = binding ?: return
        val apps = installedApps.orEmpty()
        val filter = query.trim()
        val rows = apps.filter { it.appName.contains(filter, ignoreCase = true) }
            .map { AppPickerRow(it, it.packageName in selected) }
        appsAdapter.submitList(rows) { if (scrollToTop) ui.appList.scrollToPosition(0) }
        val loading = installedApps == null && !loadFailed
        ui.clearSearchButton.isVisible = query.isNotEmpty()
        ui.appSkeleton.isVisible = loading
        ui.appList.isVisible = rows.isNotEmpty()
        ui.appListMessage.isVisible = !loading && rows.isEmpty()
        if (ui.appListMessage.isVisible) {
            ui.appListMessage.setText(when {
                loadFailed -> R.string.app_transfer_load_error
                apps.isEmpty() -> R.string.app_transfer_empty
                else -> R.string.app_transfer_no_matches
            })
        }

        val count = if (installedApps == null) 0 else selected.size
        val bytes = apps.sumOf { if (it.packageName in selected) it.totalSizeBytes else 0L }
        val size = getString(R.string.app_transfer_size, bytes / 1_000_000.0)
        ui.selectedCount.text = getString(R.string.app_transfer_selected, count)
        ui.addAppsButton.text = getString(R.string.app_transfer_queue, count, size)
        ui.addAppsButton.isEnabled = count > 0
    }

    private fun toggleSelection(app: InstalledApp) {
        if (!app.appName.contains(query.trim(), ignoreCase = true)) return
        if (!selected.add(app.packageName)) selected.remove(app.packageName)
        render()
    }

    private fun enqueue() {
        val picked = installedApps.orEmpty().filter { it.packageName in selected }
        if (picked.isEmpty()) return
        val target = QueueTarget.entries.firstOrNull { it.name == arguments?.getString(QueueTarget.ARG_TARGET) }
            ?: return dismiss()
        val queue = (requireActivity().application as ShareLyApp).fileQueues.forTarget(target)
        if (!queue.stage(picked.map(InstalledApp::toStagedFile))) {
            Toast.makeText(requireContext(), getString(R.string.queue_limit, FileQueueRepository.MAX_FILES), Toast.LENGTH_SHORT).show()
        }
        dismiss()
    }

    internal companion object {
        const val TAG = "installed_apps"
        private const val NO_HEIGHT_LIMIT = -1
        private const val SEARCH_STATE = "app_search"
        private const val SELECTION_STATE = "app_selection"

        fun newInstance(target: QueueTarget) = InstalledAppsBottomSheet().apply {
            arguments = Bundle().apply { putString(QueueTarget.ARG_TARGET, target.name) }
        }
    }
}
