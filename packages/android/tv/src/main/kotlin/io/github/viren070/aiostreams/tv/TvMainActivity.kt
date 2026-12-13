package io.github.viren070.aiostreams.tv

import android.os.Bundle
import android.os.SystemClock
import android.view.View
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import io.github.viren070.aiostreams.tv.databinding.ActivityTvMainBinding
import io.github.viren070.aiostreams.tv.ui.CatalogRowsAdapter
import io.github.viren070.aiostreams.tv.ui.FocusMemory
import io.github.viren070.aiostreams.tv.ui.PosterCardModel
import io.github.viren070.aiostreams.tv.ui.SampleCatalogs

class TvMainActivity : ComponentActivity() {

    private lateinit var binding: ActivityTvMainBinding
    private val focusMemory = FocusMemory()
    private var lastBackPressMs = 0L
    private var lastHeroId: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityTvMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        // ui_container paints the solid background; drop windowBackground to avoid full-screen 2x overdraw.
        window.setBackgroundDrawable(null)

        binding.heroBadge.text = "AIOSTREAMS CUSTOM 2  ·  PURE NATIVE CHECKPOINT 0"

        val rows = SampleCatalogs.build()
        val adapter = CatalogRowsAdapter(
            focusMemory = focusMemory,
            onCardFocused = { _, card -> updateHero(card) },
            onCardClicked = { card ->
                Toast.makeText(this, "Selected ${card.title}", Toast.LENGTH_SHORT).show()
            },
        )

        binding.rowsList.apply {
            layoutManager = LinearLayoutManager(this@TvMainActivity, RecyclerView.VERTICAL, false)
            this.adapter = adapter
            itemAnimator = null
            overScrollMode = View.OVER_SCROLL_NEVER
            setHasFixedSize(true)
        }
        adapter.submitList(rows) {
            binding.rowsList.post {
                val firstRow = binding.rowsList.findViewHolderForAdapterPosition(0)
                val firstCards = firstRow?.itemView?.findViewById<RecyclerView>(R.id.row_cards)
                firstCards?.post {
                    firstCards.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus()
                }
            }
        }
        rows.firstOrNull()?.items?.firstOrNull()?.let(::updateHero)

        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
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
            },
        )
    }

    private fun updateHero(card: PosterCardModel) {
        if (lastHeroId == card.id) return
        lastHeroId = card.id
        binding.heroTitle.text = card.title
        binding.heroMeta.text = card.meta
        binding.heroOverview.text = card.overview
        binding.heroBackdrop.setBackgroundColor(card.accentColor)
    }
}
