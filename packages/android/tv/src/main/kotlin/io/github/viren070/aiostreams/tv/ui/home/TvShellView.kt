package io.github.viren070.aiostreams.tv.ui.home

import android.app.AlertDialog
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import android.widget.Toast
import io.github.viren070.aiostreams.tv.api.BaseItemDto
import io.github.viren070.aiostreams.tv.data.HomeRepository
import io.github.viren070.aiostreams.tv.data.SessionManager
import io.github.viren070.aiostreams.tv.data.SessionPhase
import io.github.viren070.aiostreams.tv.data.StreamPrefetchCache
import io.github.viren070.aiostreams.tv.databinding.ViewTvShellBinding
import io.github.viren070.aiostreams.tv.ui.details.ItemDetailsView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import java.lang.ref.WeakReference

class TvShellView(
    private val inflater: LayoutInflater,
    parent: ViewGroup,
    private val phase: SessionPhase.Ready,
    private val session: SessionManager,
    parentScope: CoroutineScope,
) {
    val binding = ViewTvShellBinding.inflate(inflater, parent, false)
    private val context = parent.context
    private val shellScope = CoroutineScope(SupervisorJob(parentScope.coroutineContext[Job]) + Dispatchers.Main.immediate)
    private val collapsedWidthPx = (60 * context.resources.displayMetrics.density).toInt()
    private val expandedWidthPx = (196 * context.resources.displayMetrics.density).toInt()
    private var railExpanded = false
    private var activeDialog: AlertDialog? = null

    private val prefetchCache = StreamPrefetchCache(
        client = phase.client,
        userId = phase.user.id,
        scope = shellScope,
    )

    private val homeScreen: HomeScreenView

    /** Lightweight DTO backstack: keeps at most ONE live ItemDetailsView mounted to protect 1.63 GB RAM. */
    private val detailsHistory = ArrayList<BaseItemDto>()
    private var activeDetails: ItemDetailsView? = null
    private var homeReturnFocus: WeakReference<View>? = null

    private val navEntries: List<Pair<TextView, Pair<String, String>>>
    private val syncRailFocusRunnable = Runnable {
        setRailExpanded(binding.navRail.hasFocus())
    }

    init {
        val rawMerge = phase.syncedPrefs["mergeNextUp"]
        val mergeNextUp = rawMerge != "0" && !rawMerge.equals("false", ignoreCase = true)
        val repo = HomeRepository(
            client = phase.client,
            info = phase.info,
            userId = phase.user.id,
            mergeNextUp = mergeNextUp,
        )
        homeScreen = HomeScreenView(
            inflater = inflater,
            parent = binding.shellContent,
            repo = repo,
            parentScope = shellScope,
            isRailFocused = { binding.navRail.hasFocus() || activeDetails != null },
            onOpenItem = ::openDetails,
        )
        binding.shellContent.addView(homeScreen.binding.root)

        val initial = phase.user.name.firstOrNull()?.uppercase() ?: "U"
        navEntries = listOf(
            binding.navHome to ("⌂" to "⌂   Home"),
            binding.navSearch to ("⌕" to "⌕   Search"),
            binding.navDiscover to ("◈" to "◈   Discover"),
            binding.navFavourites to ("♥" to "♥   Favourites"),
            binding.navProfile to (initial to "$initial   ${phase.user.name}"),
            binding.navSettings to ("⚙" to "⚙   Settings"),
        )
        binding.navHome.isSelected = true
        updateRailLabels(expanded = false)

        val focusListener = View.OnFocusChangeListener { _, _ ->
            binding.navRail.removeCallbacks(syncRailFocusRunnable)
            binding.navRail.post(syncRailFocusRunnable)
        }
        val dpadRightToContent = View.OnKeyListener { _, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_DPAD_RIGHT && event.action == KeyEvent.ACTION_DOWN) {
                homeScreen.focusCurrentContent()
                true
            } else {
                false
            }
        }
        for ((view, _) in navEntries) {
            view.onFocusChangeListener = focusListener
            view.setOnKeyListener(dpadRightToContent)
        }

        binding.navHome.setOnClickListener {
            closeAllDetails()
            homeScreen.focusCurrentContent()
        }
        binding.navSearch.setOnClickListener {
            Toast.makeText(context, "Search arrives in Checkpoint 6", Toast.LENGTH_SHORT).show()
        }
        binding.navDiscover.setOnClickListener {
            Toast.makeText(context, "Discover arrives in Checkpoint 6", Toast.LENGTH_SHORT).show()
        }
        binding.navFavourites.setOnClickListener {
            Toast.makeText(context, "Favourites arrives in Checkpoint 6", Toast.LENGTH_SHORT).show()
        }
        binding.navProfile.setOnClickListener {
            if (phase.info.hasFeature("users")) {
                session.openProfilePicker()
            } else {
                openQuickAccountMenu()
            }
        }
        binding.navSettings.setOnClickListener { openQuickAccountMenu() }
    }

    /** Back pops Details -> jumps focus to TV rail -> lets Activity exit. */
    fun handleBack(): Boolean {
        if (activeDetails != null) {
            popTopDetails()
            return true
        }
        if (!binding.navRail.hasFocus()) {
            binding.navHome.requestFocus()
            return true
        }
        return false
    }

    fun destroy() {
        binding.navRail.removeCallbacks(syncRailFocusRunnable)
        activeDialog?.dismiss()
        activeDialog = null
        detachActiveDetails()
        detailsHistory.clear()
        homeReturnFocus = null
        prefetchCache.clear()
        homeScreen.destroy()
        shellScope.cancel()
    }

    private fun openDetails(item: BaseItemDto) {
        if (activeDetails == null) {
            homeReturnFocus = WeakReference(binding.shellRoot.findFocus())
            homeScreen.binding.root.visibility = View.GONE
            binding.navRail.visibility = View.GONE
            binding.railScrim.visibility = View.INVISIBLE
        } else {
            detachActiveDetails()
        }
        if (detailsHistory.size >= MAX_DETAILS_HISTORY) {
            detailsHistory.removeAt(0)
        }
        detailsHistory.add(item)
        mountDetails(item)
    }

    private fun mountDetails(item: BaseItemDto) {
        val details = ItemDetailsView(
            inflater = inflater,
            parent = binding.shellRoot,
            initialItem = item,
            client = phase.client,
            userId = phase.user.id,
            prefetchCache = prefetchCache,
            parentScope = shellScope,
            onPlayItem = { target, startMs ->
                val cached = prefetchCache.peek(target.id)
                val count = cached?.mediaSources?.size
                val msg = if (count != null) {
                    "${target.displayTitle}: $count streams prefetched (Playback arrives in Checkpoint 4)"
                } else {
                    "${target.displayTitle} (Playback arrives in Checkpoint 4; start=${startMs / 1000}s)"
                }
                Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
            },
            onOpenItem = ::openDetails,
            onWatchStateChanged = { itemId, played, isFav ->
                homeScreen.applyWatchStateChange(itemId, played, isFav)
            },
        )
        activeDetails = details
        binding.shellRoot.addView(details.binding.root)
    }

    private fun detachActiveDetails() {
        val cur = activeDetails ?: return
        activeDetails = null
        binding.shellRoot.removeView(cur.binding.root)
        cur.destroy()
    }

    private fun popTopDetails() {
        detachActiveDetails()
        if (detailsHistory.isNotEmpty()) {
            detailsHistory.removeAt(detailsHistory.lastIndex)
        }
        val previous = detailsHistory.lastOrNull()
        if (previous != null) {
            mountDetails(previous)
        } else {
            homeScreen.binding.root.visibility = View.VISIBLE
            binding.navRail.visibility = View.VISIBLE
            val saved = homeReturnFocus?.get()?.takeIf { it.isAttachedToWindow }
            homeReturnFocus = null
            if (saved?.requestFocus() != true) {
                homeScreen.focusCurrentContent()
            }
        }
    }

    private fun closeAllDetails() {
        detachActiveDetails()
        detailsHistory.clear()
        homeReturnFocus = null
        homeScreen.binding.root.visibility = View.VISIBLE
        binding.navRail.visibility = View.VISIBLE
    }

    private fun setRailExpanded(expanded: Boolean) {
        if (railExpanded == expanded) return
        railExpanded = expanded
        val lp = binding.navRail.layoutParams
        lp.width = if (expanded) expandedWidthPx else collapsedWidthPx
        binding.navRail.layoutParams = lp
        binding.railScrim.visibility = if (expanded) View.VISIBLE else View.INVISIBLE
        binding.railBrand.text = if (expanded) "AIOSTREAMS" else "AIO"
        updateRailLabels(expanded)
    }

    private fun updateRailLabels(expanded: Boolean) {
        for ((view, labels) in navEntries) {
            view.text = if (expanded) labels.second else labels.first
        }
    }

    private fun openQuickAccountMenu() {
        val actions = ArrayList<Pair<String, () -> Unit>>()
        if (phase.info.hasFeature("users")) {
            actions += "Switch Profile" to { session.openProfilePicker() }
        }
        actions += "Change Server" to { session.showServers() }
        actions += "Sign Out (${phase.user.name})" to { session.signOut() }
        val labels = actions.map { it.first }.toTypedArray()
        activeDialog?.dismiss()
        activeDialog = AlertDialog.Builder(context, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("${phase.server.name} · ${phase.user.name}")
            .setItems(labels) { _, which -> actions[which].second() }
            .setOnDismissListener { activeDialog = null }
            .show()
    }

    companion object {
        private const val MAX_DETAILS_HISTORY = 10
    }
}
