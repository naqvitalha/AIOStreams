package io.github.viren070.aiostreams.tv.ui.auth

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.LinearLayout
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import io.github.viren070.aiostreams.tv.R
import io.github.viren070.aiostreams.tv.api.PickableUser
import io.github.viren070.aiostreams.tv.api.SavedServer
import io.github.viren070.aiostreams.tv.data.ServerProbeState
import io.github.viren070.aiostreams.tv.data.ServerRowStatus
import io.github.viren070.aiostreams.tv.data.SessionManager
import io.github.viren070.aiostreams.tv.data.SessionPhase
import io.github.viren070.aiostreams.tv.databinding.ItemProfileCardBinding
import io.github.viren070.aiostreams.tv.databinding.ItemServerCardBinding
import io.github.viren070.aiostreams.tv.databinding.ViewLoadingBinding
import io.github.viren070.aiostreams.tv.databinding.ViewProfilesBinding
import io.github.viren070.aiostreams.tv.databinding.ViewServersBinding
import io.github.viren070.aiostreams.tv.databinding.ViewSignInBinding
import io.github.viren070.aiostreams.tv.databinding.ViewSignedInBinding
import io.github.viren070.aiostreams.tv.databinding.ViewUnreachableBinding

private fun View.dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

class LoadingView(inflater: LayoutInflater, parent: ViewGroup) {
    val binding = ViewLoadingBinding.inflate(inflater, parent, false)
    fun bind(phase: SessionPhase.Loading) {
        binding.loadingMessage.text = phase.message
    }
}

class ServersView(
    inflater: LayoutInflater,
    parent: ViewGroup,
    private val session: SessionManager,
) {
    val binding = ViewServersBinding.inflate(inflater, parent, false)
    private var focusedOnce = false
    private var hadSavedServers = false

    private val adapter = ServerCardsAdapter(
        onClick = { session.selectServer(it) },
        onLongClick = { session.removeServer(it) },
    )

    init {
        binding.savedServersList.apply {
            layoutManager = LinearLayoutManager(parent.context, RecyclerView.VERTICAL, false)
            this.adapter = this@ServersView.adapter
            itemAnimator = null
            setHasFixedSize(true)
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        val submit = {
            session.addServer(binding.serverUrlInput.text?.toString().orEmpty())
        }
        binding.btnConnectServer.setOnClickListener { submit() }
        binding.serverUrlInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_GO || actionId == EditorInfo.IME_ACTION_DONE) {
                submit()
                true
            } else {
                false
            }
        }
    }

    fun bind(phase: SessionPhase.Servers) {
        // Keep button focusable while busy so Fire TV doesn't kick focus into the EditText/IME.
        binding.btnConnectServer.alpha = if (phase.busy) 0.55f else 1.0f
        binding.btnConnectServer.text = if (phase.busy) "Connecting…" else "Connect"
        binding.serversError.text = phase.error.orEmpty()
        val hasSaved = phase.rows.isNotEmpty()
        binding.savedServersHeader.visibility = if (hasSaved) View.VISIBLE else View.GONE
        binding.savedServersList.visibility = if (hasSaved) View.VISIBLE else View.GONE
        val emptied = hadSavedServers && !hasSaved
        hadSavedServers = hasSaved
        adapter.submitList(phase.rows) {
            if (!focusedOnce) {
                focusedOnce = true
                if (hasSaved) {
                    binding.savedServersList.post {
                        binding.savedServersList.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus()
                    }
                } else {
                    binding.btnConnectServer.requestFocus()
                }
            } else if (emptied) {
                binding.btnConnectServer.requestFocus()
            }
        }
    }
}

class SignInView(
    inflater: LayoutInflater,
    parent: ViewGroup,
    private val session: SessionManager,
) {
    val binding = ViewSignInBinding.inflate(inflater, parent, false)
    private var lastNeedPin: Boolean? = null
    private var lastPublicUsers: List<String> = emptyList()
    private var focusedOnce = false

    init {
        val submit = {
            val cur = session.phase.value as? SessionPhase.SignIn
            if (cur?.needPinFor != null) {
                session.submitSecondStepPin(binding.inputPin.text?.toString().orEmpty())
            } else {
                session.signInWithPassword(
                    binding.inputUsername.text?.toString().orEmpty(),
                    binding.inputPassword.text?.toString().orEmpty(),
                )
            }
        }
        binding.btnSignIn.setOnClickListener { submit() }
        binding.btnQcNewCode.setOnClickListener { session.startQuickConnect() }
        binding.inputPassword.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_GO || actionId == EditorInfo.IME_ACTION_DONE) {
                submit()
                true
            } else {
                false
            }
        }
        binding.inputPin.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_GO || actionId == EditorInfo.IME_ACTION_DONE) {
                submit()
                true
            } else {
                false
            }
        }
        binding.btnChangeServer.setOnClickListener { session.showServers() }
    }

    fun bind(phase: SessionPhase.SignIn) {
        binding.signInServerName.text = phase.server.name
        binding.signInHelp.text = when {
            phase.needPinFor != null -> "Enter your profile PIN to continue."
            phase.info.personal && phase.info.pinSignIn -> "Use Quick Connect or your PIN."
            phase.info.hasFeature("configSignIn") -> "Use Quick Connect, or your username / UUID and password."
            else -> "Sign in with Quick Connect or your account credentials."
        }
        binding.qcPanel.visibility = if (phase.quickConnectEnabled) View.VISIBLE else View.GONE
        binding.qcCode.text = if (phase.quickConnectExpired) "EXPIRED" else (phase.quickConnectCode ?: "------")
        binding.qcHelp.text = if (phase.quickConnectExpired) {
            "This Quick Connect code expired. Request a new code to sign in."
        } else {
            "Open Settings → Account → Quick Connect on another signed-in device and enter this code."
        }
        binding.btnQcNewCode.visibility = if (phase.quickConnectExpired) View.VISIBLE else View.GONE

        val needPin = phase.needPinFor != null
        val publicIds = phase.publicUsers.map { it.id }
        if (publicIds != lastPublicUsers) {
            lastPublicUsers = publicIds
            val row = binding.publicUsersRow
            row.removeAllViews()
            val padH = row.dp(14)
            val padV = row.dp(6)
            val gap = row.dp(8)
            for (user in phase.publicUsers) {
                val btn = Button(row.context).apply {
                    text = user.name
                    isAllCaps = false
                    setBackgroundResource(R.drawable.bg_tv_button)
                    setTextColor(row.context.getColorStateList(R.color.tv_button_text))
                    textSize = 13f
                    setPadding(padH, padV, padH, padV)
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { marginEnd = gap }
                    setOnClickListener {
                        if (!user.hasPassword) {
                            session.signInWithPassword(user.name, "")
                        } else {
                            binding.inputUsername.setText(user.name)
                            binding.inputPassword.requestFocus()
                        }
                    }
                }
                row.addView(btn)
            }
        }
        binding.publicUsersScroll.visibility =
            if (phase.publicUsers.isNotEmpty() && !needPin) View.VISIBLE else View.GONE

        binding.inputUsername.visibility = if (needPin || phase.info.personal) View.GONE else View.VISIBLE
        binding.inputPassword.visibility = if (needPin) View.GONE else View.VISIBLE
        binding.inputPin.visibility = if (needPin) View.VISIBLE else View.GONE
        if (lastNeedPin != needPin) {
            lastNeedPin = needPin
            if (needPin) {
                binding.inputPin.text?.clear()
                binding.btnSignIn.requestFocus()
            } else {
                binding.btnSignIn.requestFocus()
            }
        } else if (needPin && !phase.error.isNullOrEmpty() && !phase.busy) {
            binding.inputPin.text?.clear()
        }

        binding.inputPassword.hint =
            if (phase.info.pinSignIn && phase.info.personal) "PIN" else "Password"
        binding.btnSignIn.alpha = if (phase.busy) 0.55f else 1.0f
        binding.btnSignIn.text = if (phase.busy) "Signing in…" else if (needPin) "Continue" else "Sign In"
        binding.signInError.text = phase.error.orEmpty()

        if (!focusedOnce) {
            focusedOnce = true
            // Focus Sign In button (not EditText) so Fire TV keyboard doesn't pop up automatically.
            binding.btnSignIn.requestFocus()
        }
    }
}

class ProfilesView(
    inflater: LayoutInflater,
    parent: ViewGroup,
    private val session: SessionManager,
) {
    val binding = ViewProfilesBinding.inflate(inflater, parent, false)
    private var selectedLocked: PickableUser? = null
    private var lastSelectedPos = 0
    private var focusedOnce = false

    private val adapter = ProfileCardsAdapter { pos, user ->
        lastSelectedPos = pos
        if (user.needs == null) {
            selectedLocked = null
            binding.profileSecretPanel.visibility = View.GONE
            session.switchProfile(user)
        } else {
            selectedLocked = user
            showSecretPanel(user)
        }
    }

    init {
        binding.profilesList.apply {
            layoutManager = LinearLayoutManager(parent.context, RecyclerView.HORIZONTAL, false)
            this.adapter = this@ProfilesView.adapter
            itemAnimator = null
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        val submitSecret = {
            val target = selectedLocked
            if (target != null) {
                val askPassword = target.needs != "pin"
                val askPin = target.needs == "pin" || target.needs == "password-pin"
                val pw = binding.profilePasswordInput.text?.toString().orEmpty()
                val pin = binding.profilePinInput.text?.toString().orEmpty().trim()
                when {
                    askPassword && pw.isEmpty() ->
                        binding.profilesError.text = "Enter the configuration password."
                    askPin && pin.length < 4 ->
                        binding.profilesError.text = "Enter your PIN."
                    else -> {
                        val secret = when (target.needs) {
                            "pin" -> pin
                            "password-pin" -> "$pw/$pin"
                            else -> pw
                        }
                        session.switchProfile(target, secret)
                    }
                }
            }
        }
        binding.btnProfileContinue.setOnClickListener { submitSecret() }
        binding.profilePasswordInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_GO || actionId == EditorInfo.IME_ACTION_DONE) {
                submitSecret()
                true
            } else {
                false
            }
        }
        binding.profilePinInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_GO || actionId == EditorInfo.IME_ACTION_DONE) {
                submitSecret()
                true
            } else {
                false
            }
        }
        binding.btnProfilesBack.setOnClickListener {
            if (!handleBack()) {
                session.cancelProfilePicker()
            }
        }
    }

    fun handleBack(): Boolean {
        if (selectedLocked != null) {
            selectedLocked = null
            binding.profileSecretPanel.visibility = View.GONE
            binding.profilesError.text = ""
            binding.profilesList.post {
                binding.profilesList.findViewHolderForAdapterPosition(lastSelectedPos)?.itemView?.requestFocus()
            }
            return true
        }
        return false
    }

    fun bind(phase: SessionPhase.ProfilePicker) {
        binding.profilesError.text = phase.error.orEmpty()
        binding.btnProfileContinue.alpha = if (phase.busy) 0.55f else 1.0f
        binding.btnProfileContinue.text = if (phase.busy) "Switching…" else "Continue"
        adapter.submitList(phase.users) {
            if (!focusedOnce) {
                focusedOnce = true
                binding.profilesList.post {
                    binding.profilesList.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus()
                }
            }
        }
    }

    private fun showSecretPanel(user: PickableUser) {
        val askPassword = user.needs != "pin"
        val askPin = user.needs == "pin" || user.needs == "password-pin"
        binding.profileSecretLabel.text = "Unlock ${user.user.name}"
        binding.profilePasswordInput.text?.clear()
        binding.profilePinInput.text?.clear()
        binding.profilePasswordInput.visibility = if (askPassword) View.VISIBLE else View.GONE
        binding.profilePasswordInput.imeOptions =
            if (askPin) EditorInfo.IME_ACTION_NEXT else EditorInfo.IME_ACTION_GO
        binding.profilePinInput.visibility = if (askPin) View.VISIBLE else View.GONE
        binding.profileSecretPanel.visibility = View.VISIBLE
        binding.profilesError.text = ""
        binding.btnProfileContinue.requestFocus()
    }
}

class UnreachableView(
    inflater: LayoutInflater,
    parent: ViewGroup,
    private val session: SessionManager,
) {
    val binding = ViewUnreachableBinding.inflate(inflater, parent, false)
    private var focusedOnce = false

    init {
        binding.btnRetry.setOnClickListener { session.retryCurrentServer() }
        binding.btnUnreachableServers.setOnClickListener { session.showServers() }
    }

    fun bind(phase: SessionPhase.Unreachable) {
        binding.unreachableTitle.text = "Can't reach ${phase.server.name}"
        binding.unreachableDetail.text = phase.reason
        if (!focusedOnce) {
            focusedOnce = true
            binding.btnRetry.requestFocus()
        }
    }
}

class SignedInView(
    inflater: LayoutInflater,
    parent: ViewGroup,
    private val session: SessionManager,
) {
    val binding = ViewSignedInBinding.inflate(inflater, parent, false)
    private var focusedOnce = false

    init {
        binding.btnSwitchProfile.setOnClickListener { session.openProfilePicker() }
        binding.btnReadyServers.setOnClickListener { session.showServers() }
        binding.btnSignOut.setOnClickListener { session.signOut() }
    }

    fun bind(phase: SessionPhase.Ready) {
        binding.readyTitle.text = "Signed in as ${phase.user.name}"
        val ver = phase.info.version?.let { " · $it" }.orEmpty()
        binding.readyDetails.text = buildString {
            append(phase.server.name).append(ver).append('\n')
            append(phase.server.base.removePrefix("https://").removePrefix("http://")).append('\n')
            append("Synced settings loaded: ${phase.syncedPrefs.size}  ·  Hero mode (device-only): ${session.store.heroMode()}")
        }
        val canSwitch = phase.info.hasFeature("users")
        binding.btnSwitchProfile.visibility = if (canSwitch) View.VISIBLE else View.GONE
        if (!focusedOnce) {
            focusedOnce = true
            if (canSwitch) binding.btnSwitchProfile.requestFocus()
            else binding.btnReadyServers.requestFocus()
        }
    }
}

private class ServerCardsAdapter(
    private val onClick: (SavedServer) -> Unit,
    private val onLongClick: (SavedServer) -> Unit,
) : ListAdapter<ServerRowStatus, ServerCardsAdapter.Holder>(Diff) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val binding = ItemServerCardBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return Holder(binding, onClick, onLongClick)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        holder.bind(getItem(position))
    }

    class Holder(
        private val binding: ItemServerCardBinding,
        private val onClick: (SavedServer) -> Unit,
        private val onLongClick: (SavedServer) -> Unit,
    ) : RecyclerView.ViewHolder(binding.root) {
        private var current: SavedServer? = null

        init {
            binding.serverCardRoot.setOnClickListener { current?.let(onClick) }
            binding.serverCardRoot.setOnLongClickListener {
                current?.let(onLongClick)
                true
            }
        }

        fun bind(row: ServerRowStatus) {
            current = row.server
            binding.serverName.text = row.server.name
            binding.serverAddress.text = row.server.base.removePrefix("https://").removePrefix("http://")
            binding.serverStatus.text = when (row.state) {
                ServerProbeState.CHECKING -> "Checking…"
                ServerProbeState.SIGNED_IN -> row.signedInUser?.let { "Signed in · $it" } ?: "Signed in"
                ServerProbeState.SIGNED_OUT -> "Sign in"
                ServerProbeState.UNREACHABLE -> "Offline"
            }
        }
    }

    private object Diff : DiffUtil.ItemCallback<ServerRowStatus>() {
        override fun areItemsTheSame(a: ServerRowStatus, b: ServerRowStatus): Boolean =
            a.server.base == b.server.base

        override fun areContentsTheSame(a: ServerRowStatus, b: ServerRowStatus): Boolean = a == b
    }
}

private class ProfileCardsAdapter(
    private val onClick: (Int, PickableUser) -> Unit,
) : ListAdapter<PickableUser, ProfileCardsAdapter.Holder>(Diff) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val binding = ItemProfileCardBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return Holder(binding, onClick)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        holder.bind(getItem(position))
    }

    class Holder(
        private val binding: ItemProfileCardBinding,
        private val onClick: (Int, PickableUser) -> Unit,
    ) : RecyclerView.ViewHolder(binding.root) {
        private var current: PickableUser? = null

        init {
            binding.profileCardRoot.setOnClickListener {
                val pos = bindingAdapterPosition
                val user = current
                if (pos != RecyclerView.NO_POSITION && user != null) {
                    onClick(pos, user)
                }
            }
        }

        fun bind(user: PickableUser) {
            current = user
            binding.profileName.text = user.user.name
            binding.profileInitial.text = user.user.name.firstOrNull()?.uppercase() ?: "?"
            binding.profileLock.text = if (user.needs != null) "Locked" else ""
        }
    }

    private object Diff : DiffUtil.ItemCallback<PickableUser>() {
        override fun areItemsTheSame(a: PickableUser, b: PickableUser): Boolean =
            a.user.id == b.user.id

        override fun areContentsTheSame(a: PickableUser, b: PickableUser): Boolean = a == b
    }
}
