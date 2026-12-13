package io.github.viren070.aiostreams.tv.ui.home

import android.app.AlertDialog
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import android.widget.Toast
import io.github.viren070.aiostreams.tv.data.HomeRepository
import io.github.viren070.aiostreams.tv.data.SessionManager
import io.github.viren070.aiostreams.tv.data.SessionPhase
import io.github.viren070.aiostreams.tv.databinding.ViewTvShellBinding
import kotlinx.coroutines.CoroutineScope

class TvShellView(
    inflater: LayoutInflater,
    parent: ViewGroup,
    private val phase: SessionPhase.Ready,
    private val session: SessionManager,
    scope: CoroutineScope,
) {
    val binding = ViewTvShellBinding.inflate(inflater, parent, false)
    private val context = parent.context
    private val collapsedWidthPx = (60 * context.resources.displayMetrics.density).toInt()
    private val expandedWidthPx = (196 * context.resources.displayMetrics.density).toInt()
    private var railExpanded = false
    private var activeDialog: AlertDialog? = null

    private val homeScreen: HomeScreenView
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
            parentScope = scope,
            isRailFocused = { binding.navRail.hasFocus() },
            onOpenItem = { item ->
                Toast.makeText(
                    context,
                    "${item.displayTitle} (Details screen arrives in Checkpoint 3)",
                    Toast.LENGTH_SHORT,
                ).show()
            },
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

    /** Back from Home rows jumps focus to the TV rail; Back from the rail lets the Activity exit. */
    fun handleBack(): Boolean {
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
        homeScreen.destroy()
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
}
