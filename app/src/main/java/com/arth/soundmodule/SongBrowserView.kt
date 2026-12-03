package com.arth.soundmodule

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.GridView
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView

/** A song in the Learn library (built-in lesson or the user's own MIDI file). */
data class LibrarySong(
    val key: String,
    val title: String,
    val composer: String,
    val category: String,
    val level: String, // easy | medium | hard | custom
)

/**
 * Full-screen song picker for Learn mode: search, level and category filters,
 * and a grid of song cards.
 */
class SongBrowserView(
    ctx: Context,
    private val onPick: (LibrarySong) -> Unit,
    private val onOpenFile: () -> Unit,
    private val onClose: () -> Unit,
    private val onNoteGame: () -> Unit = {},
) : LinearLayout(ctx) {

    private var all = listOf<LibrarySong>()
    private var recent = listOf<String>()
    private var currentKey: String? = null
    private var best = mapOf<String, Int>()

    private var levelFilter = "all"
    private var categoryFilter = "All"
    private var query = ""

    private val levelChips = linkedMapOf(
        "all" to "All levels", "easy" to "● Easy", "medium" to "● Medium", "hard" to "● Hard",
    )
    private val categories = listOf("All", "Recent", "Exercises", "Kids & Folk", "Classical", "Hymns & Gospel", "My files")
    private val categoryIcons = mapOf(
        "All" to "", "Recent" to "⭐ ", "Exercises" to "🎯 ", "Kids & Folk" to "🧸 ", "Classical" to "🎼 ",
        "Hymns & Gospel" to "⛪ ", "My files" to "📁 ",
    )

    private val levelRow = LinearLayout(ctx).apply { orientation = HORIZONTAL }
    private val categoryRow = LinearLayout(ctx).apply { orientation = HORIZONTAL }
    private val countText = TextView(ctx)
    private val statsText = TextView(ctx)
    private val emptyText = TextView(ctx)
    private val grid = GridView(ctx)
    private val adapter = Adapter()
    private var shown = listOf<LibrarySong>()

    private fun dp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)
    private fun dpi(v: Float) = dp(v).toInt()

    companion object {
        val BG = Color.rgb(10, 10, 18)
        val CARD = Color.rgb(28, 26, 52)
        val CYAN = Color.rgb(41, 182, 246)
        fun levelColor(level: String) = when (level) {
            "easy" -> Color.rgb(102, 187, 106)
            "medium" -> Color.rgb(255, 202, 40)
            "hard" -> Color.rgb(239, 83, 80)
            else -> Color.rgb(171, 71, 188)
        }
        fun levelLabel(level: String) = when (level) {
            "easy" -> "EASY"; "medium" -> "MEDIUM"; "hard" -> "HARD"; else -> "MY FILE"
        }
    }

    init {
        orientation = VERTICAL
        setBackgroundColor(BG)
        isClickable = true
        setPadding(dpi(16f), dpi(10f), dpi(16f), 0)

        // ---- header: title, search, open file, close
        val header = LinearLayout(ctx).apply { orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        header.addView(TextView(ctx).apply {
            text = "Choose a song"
            setTextColor(Color.WHITE)
            textSize = 22f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 0, dpi(16f), 0)
        })
        val search = EditText(ctx).apply {
            hint = "🔍  Search songs or composers"
            setHintTextColor(Color.GRAY)
            setTextColor(Color.WHITE)
            textSize = 15f
            setSingleLine()
            background = GradientDrawable().apply { cornerRadius = dp(22f); setColor(CARD) }
            setPadding(dpi(16f), dpi(8f), dpi(16f), dpi(8f))
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: Editable?) { query = s.toString().trim().lowercase(); refresh() }
            })
        }
        header.addView(search, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        statsText.apply { setTextColor(Color.rgb(255, 202, 40)); textSize = 13f; setPadding(dpi(12f), 0, dpi(4f), 0) }
        header.addView(statsText)
        header.addView(pill("🎯 Note game", Color.rgb(255, 202, 40), filled = false) { onNoteGame() }.apply {
            (layoutParams as? MarginLayoutParams)?.leftMargin = dpi(10f)
        })
        header.addView(pill("+ Open MIDI file", CYAN, filled = false) { onOpenFile() }.apply {
            (layoutParams as? MarginLayoutParams)?.leftMargin = dpi(10f)
        })
        header.addView(pill("✕", Color.LTGRAY, filled = false) { onClose() })
        addView(header, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        // ---- filter chips
        addView(HorizontalScrollView(ctx).apply { isHorizontalScrollBarEnabled = false; addView(levelRow) },
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dpi(8f) })
        addView(HorizontalScrollView(ctx).apply { isHorizontalScrollBarEnabled = false; addView(categoryRow) },
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dpi(4f) })

        countText.apply { setTextColor(Color.GRAY); textSize = 12f; setPadding(dpi(4f), dpi(6f), 0, dpi(4f)) }
        addView(countText)

        // ---- grid + empty state
        val body = FrameLayout(ctx)
        grid.apply {
            numColumns = GridView.AUTO_FIT
            columnWidth = dpi(210f)
            stretchMode = GridView.STRETCH_COLUMN_WIDTH
            horizontalSpacing = dpi(10f)
            verticalSpacing = dpi(10f)
            selector = GradientDrawable().apply { setColor(Color.TRANSPARENT) }
            clipToPadding = false
            setPadding(0, 0, 0, dpi(16f))
            adapter = this@SongBrowserView.adapter
            setOnItemClickListener { _, _, pos, _ -> shown.getOrNull(pos)?.let(onPick) }
        }
        body.addView(grid)
        emptyText.apply {
            setTextColor(Color.GRAY)
            textSize = 16f
            gravity = Gravity.CENTER
            visibility = View.GONE
        }
        body.addView(emptyText, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        addView(body, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))

        buildChips()
    }

    fun show(songs: List<LibrarySong>, recentKeys: List<String>, current: String?, bestStars: Map<String, Int> = emptyMap(), stats: String = "") {
        best = bestStars
        statsText.text = stats
        all = songs
        recent = recentKeys
        currentKey = current
        buildChips()
        refresh()
    }

    // ---------------------------------------------------------------- chips

    private fun pill(text: String, color: Int, filled: Boolean, onClick: () -> Unit) = TextView(context).apply {
        this.text = text
        textSize = 14f
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(if (filled) BG else color)
        setPadding(dpi(14f), dpi(7f), dpi(14f), dpi(7f))
        background = GradientDrawable().apply {
            cornerRadius = dp(20f)
            if (filled) setColor(color) else { setColor(Color.TRANSPARENT); setStroke(dpi(1.5f), color) }
        }
        layoutParams = MarginLayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { rightMargin = dpi(8f) }
        setOnClickListener { onClick() }
    }

    private fun buildChips() {
        levelRow.removeAllViews()
        for ((key, label) in levelChips) {
            val col = if (key == "all") Color.LTGRAY else levelColor(key)
            levelRow.addView(pill(label, col, filled = key == levelFilter) { levelFilter = key; buildChips(); refresh() })
        }
        categoryRow.removeAllViews()
        for (c in categories) {
            if (c == "Recent" && recent.isEmpty()) continue
            if (c == "My files" && all.none { it.level == "custom" }) continue
            categoryRow.addView(pill(categoryIcons[c] + c, CYAN, filled = c == categoryFilter) {
                categoryFilter = c; buildChips(); refresh()
            })
        }
    }

    private fun refresh() {
        var list = all.asSequence()
        if (levelFilter != "all") list = list.filter { it.level == levelFilter }
        list = when (categoryFilter) {
            "All" -> list
            "Recent" -> list.filter { it.key in recent }.sortedBy { recent.indexOf(it.key) }
            else -> list.filter { it.category == categoryFilter }
        }
        if (query.isNotEmpty()) list = list.filter {
            it.title.lowercase().contains(query) || it.composer.lowercase().contains(query) || it.category.lowercase().contains(query)
        }
        shown = list.toList()
        countText.text = "${shown.size} song${if (shown.size == 1) "" else "s"}"
        emptyText.visibility = if (shown.isEmpty()) View.VISIBLE else View.GONE
        emptyText.text = if (all.isEmpty()) "No songs yet" else "No songs match. Try another filter or search."
        adapter.notifyDataSetChanged()
    }

    // ---------------------------------------------------------------- cards

    private inner class Adapter : BaseAdapter() {
        override fun getCount() = shown.size
        override fun getItem(position: Int) = shown[position]
        override fun getItemId(position: Int) = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val card = (convertView as? Card) ?: Card(context)
            card.bind(shown[position], shown[position].key == currentKey, best[shown[position].key])
            return card
        }
    }

    private inner class Card(ctx: Context) : LinearLayout(ctx) {
        private val badge = TextView(ctx)
        private val title = TextView(ctx)
        private val composer = TextView(ctx)
        private val category = TextView(ctx)

        init {
            orientation = VERTICAL
            setPadding(dpi(14f), dpi(12f), dpi(14f), dpi(12f))
            minimumHeight = dpi(118f)
            badge.apply { textSize = 11f; typeface = Typeface.DEFAULT_BOLD; letterSpacing = 0.08f }
            title.apply {
                setTextColor(Color.WHITE); textSize = 16f; typeface = Typeface.DEFAULT_BOLD
                maxLines = 2; ellipsize = TextUtils.TruncateAt.END
                setPadding(0, dpi(6f), 0, dpi(2f))
            }
            composer.apply { setTextColor(Color.rgb(170, 170, 190)); textSize = 12f; maxLines = 1; ellipsize = TextUtils.TruncateAt.END }
            category.apply { setTextColor(Color.rgb(130, 130, 150)); textSize = 12f; setPadding(0, dpi(6f), 0, 0) }
            addView(badge); addView(title); addView(composer); addView(category)
        }

        fun bind(s: LibrarySong, isCurrent: Boolean, stars: Int?) {
            val lc = levelColor(s.level)
            val starText = if (stars != null) "   " + "★".repeat(stars) + "☆".repeat(3 - stars) else ""
            badge.text = "● " + levelLabel(s.level) + starText + if (isCurrent) "   ▶ LOADED" else ""
            badge.setTextColor(lc)
            title.text = s.title
                .replace(Regex("\\s*\\((Hymn|Gospel|Traditional)\\)"), "")
                .replace(Regex("\\s*\\((Beethoven|Bach|Petzold|Pachelbel)\\)"), "")
            composer.text = s.composer.ifEmpty { " " }
            category.text = (categoryIcons[s.category] ?: "") + s.category
            background = GradientDrawable().apply {
                cornerRadius = dp(14f)
                setColor(CARD)
                setStroke(dpi(if (isCurrent) 2.5f else 1f), if (isCurrent) CYAN else Color.argb(90, Color.red(lc), Color.green(lc), Color.blue(lc)))
            }
        }
    }
}
