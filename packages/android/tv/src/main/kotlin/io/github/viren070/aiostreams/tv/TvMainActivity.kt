package io.github.viren070.aiostreams.tv

import android.os.Bundle
import android.os.SystemClock
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import io.github.viren070.aiostreams.tv.data.SessionManager
import io.github.viren070.aiostreams.tv.data.SessionPhase
import io.github.viren070.aiostreams.tv.data.SessionStore
import io.github.viren070.aiostreams.tv.databinding.ActivityTvMainBinding
import io.github.viren070.aiostreams.tv.ui.auth.LoadingView
import io.github.viren070.aiostreams.tv.ui.auth.ProfilesView
import io.github.viren070.aiostreams.tv.ui.auth.ServersView
import io.github.viren070.aiostreams.tv.ui.auth.SignInView
import io.github.viren070.aiostreams.tv.ui.auth.SignedInView
import io.github.viren070.aiostreams.tv.ui.auth.UnreachableView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class TvMainActivity : ComponentActivity() {

    private lateinit var binding: ActivityTvMainBinding
    private lateinit var uiScope: CoroutineScope
    private lateinit var session: SessionManager

    private var activeScreen: Any? = null
    private var lastBackPressMs = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityTvMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        // ui_container paints the solid background; drop windowBackground to avoid full-screen 2x overdraw.
        window.setBackgroundDrawable(null)

        uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val app = application as TvApp
        session = SessionManager(
            http = app.httpClient,
            store = SessionStore(applicationContext),
            scope = uiScope,
        )

        uiScope.launch {
            session.phase.collect(::renderPhase)
        }
        session.start()

        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    val phase = session.phase.value
                    when {
                        phase is SessionPhase.SignIn && phase.needPinFor != null -> {
                            session.cancelSecondStepPin()
                        }
                        phase is SessionPhase.SignIn && session.store.hasSavedServers() -> {
                            session.showServers()
                        }
                        phase is SessionPhase.ProfilePicker -> {
                            val profiles = activeScreen as? ProfilesView
                            if (profiles?.handleBack() == true) return
                            session.cancelProfilePicker()
                        }
                        else -> {
                            val now = SystemClock.uptimeMillis()
                            if (now - lastBackPressMs <= 2000L) {
                                moveTaskToBack(true)
                            } else {
                                lastBackPressMs = now
                                Toast.makeText(
                                    this@TvMainActivity,
                                    "Press Back again to exit",
                                    Toast.LENGTH_SHORT,
                                ).show()
                            }
                        }
                    }
                }
            },
        )
    }

    override fun onStart() {
        super.onStart()
        session.onForeground()
    }

    override fun onStop() {
        session.onBackground()
        super.onStop()
    }

    override fun onDestroy() {
        session.destroy()
        uiScope.cancel()
        super.onDestroy()
    }

    private fun renderPhase(phase: SessionPhase) {
        val host = binding.uiContainer
        when (phase) {
            is SessionPhase.Loading -> {
                val view = (activeScreen as? LoadingView) ?: LoadingView(layoutInflater, host).also {
                    swapContent(it, it.binding.root)
                }
                view.bind(phase)
            }
            is SessionPhase.Servers -> {
                val view = (activeScreen as? ServersView) ?: ServersView(layoutInflater, host, session).also {
                    swapContent(it, it.binding.root)
                }
                view.bind(phase)
            }
            is SessionPhase.SignIn -> {
                val view = (activeScreen as? SignInView) ?: SignInView(layoutInflater, host, session).also {
                    swapContent(it, it.binding.root)
                }
                view.bind(phase)
            }
            is SessionPhase.ProfilePicker -> {
                val view = (activeScreen as? ProfilesView) ?: ProfilesView(layoutInflater, host, session).also {
                    swapContent(it, it.binding.root)
                }
                view.bind(phase)
            }
            is SessionPhase.Unreachable -> {
                val view = (activeScreen as? UnreachableView) ?: UnreachableView(layoutInflater, host, session).also {
                    swapContent(it, it.binding.root)
                }
                view.bind(phase)
            }
            is SessionPhase.Ready -> {
                val view = (activeScreen as? SignedInView) ?: SignedInView(layoutInflater, host, session).also {
                    swapContent(it, it.binding.root)
                }
                view.bind(phase)
            }
        }
    }

    private fun swapContent(holder: Any, view: android.view.View) {
        activeScreen = holder
        binding.uiContainer.removeAllViews()
        binding.uiContainer.addView(view)
    }
}
