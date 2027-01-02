import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.util.LruCache
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import dev.sparkynox.sparkytube.plugins.api.PluginHooks
import dev.sparkynox.sparkytube.plugins.api.PluginHost
import dev.sparkynox.sparkytube.plugins.api.SparkyPlugin
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * Channel BlackList — Native DEX plugin for SparkyTube.
 * - Adds "Block Channel" inside Settings → Player.
 * - Shows Blocked count vs Available count (Subscribed & Normal channels).
 * - Displays Channel Name, @handle, and circular channel avatar image.
 * - Hides blocked channels and their videos from Home, Trending, Shorts, Subs, Up Next, Mix, Channel, and Search.
 * - Lets you unhide/unblock channels anytime from the same manager dialog.
 */
class SparkyPluginMain : SparkyPlugin() {

    private companion object {
        const val PLUGIN_ID = "channel-blacklist"
        const val STORAGE_KEY = "blocked_v1"
        const val SETTING_ID = "block_channel"
        const val FILTER_ID = "blacklist_filter"
        const val MAX_ROWS_RENDERED = 140
        const val MAX_STORAGE_CHARS = 60000
    }

    private class BlockedChannel(
        val id: String,
        val name: String,
        val handle: String,
        val avatarUrl: String,
        val subscribed: Boolean,
    )

    private class DisplayChannel(
        val id: String,
        val name: String,
        val handle: String,
        val avatarUrl: String,
        val subscribed: Boolean,
        val blocked: Boolean,
    )

    private var host: PluginHost? = null
    private val lock = Any()
    private val blockedByKey = LinkedHashMap<String, BlockedChannel>()
    private val blockedIds = HashSet<String>()
    private val blockedHandles = HashSet<String>()
    private val blockedNames = HashSet<String>()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val imgExecutor = Executors.newFixedThreadPool(4)
    private val avatarCache = LruCache<String, Bitmap>(64)

    override fun onLoad(host: PluginHost) {
        this.host = host
        loadBlocked()

        PluginHooks.addChannelFilter(
            PLUGIN_ID,
            FILTER_ID,
            100,
            PluginHooks.ChannelPredicate { channelId, channelName, handle ->
                isBlocked(channelId, channelName, handle)
            },
        )

        PluginHooks.addActionSetting(
            PLUGIN_ID,
            SETTING_ID,
            "Block Channel",
            PluginHooks.TextProvider {
                val blockedCount = synchronized(lock) { blockedByKey.size }
                val known = runCatching { PluginHooks.knownChannels() }.getOrElse { emptyList() }
                val available = countAvailable(known)
                "$blockedCount blocked • $available available • Tap to manage"
            },
            "player",
            PluginHooks.ContextAction { ctx ->
                mainHandler.post {
                    try {
                        PluginHooks.openChannelManagerCompose(ctx, "Channel BlackList", makeCallbacks())
                    } catch (_: LinkageError) {
                        openManagerDialog(ctx)
                    } catch (t: Throwable) {
                        host?.log("compose manager failed, using fallback dialog: ${t.message}")
                        openManagerDialog(ctx)
                    }
                }
            },
        )

        PluginHooks.refreshSubscribedChannelsAsync(null)
    }

    private fun makeCallbacks(): PluginHooks.ChannelManagerCallbacks = object : PluginHooks.ChannelManagerCallbacks {
        override fun getBlocked(): List<PluginHooks.ChannelEntry> = synchronized(lock) {
            blockedByKey.values.map {
                PluginHooks.ChannelEntry(it.id, it.name, it.handle, it.avatarUrl, it.subscribed)
            }
        }

        override fun block(entry: PluginHooks.ChannelEntry) {
            blockChannel(DisplayChannel(entry.id, entry.name, entry.handle, entry.avatarUrl, entry.subscribed, blocked = false))
        }

        override fun unblock(entry: PluginHooks.ChannelEntry) {
            unblockChannel(DisplayChannel(entry.id, entry.name, entry.handle, entry.avatarUrl, entry.subscribed, blocked = true))
        }
    }

    override fun onUnload() {
        PluginHooks.unregisterAll(PLUGIN_ID)
        try {
            imgExecutor.shutdownNow()
        } catch (_: Throwable) {
        }
        host = null
    }

    private fun countAvailable(known: List<PluginHooks.ChannelEntry>): Int {
        var count = 0
        for (c in known) {
            if (!isBlocked(c.id, c.name, c.handle)) count++
        }
        return count
    }

    private fun normHandle(raw: String?): String {
        val h = raw?.trim().orEmpty().lowercase()
        if (h.isEmpty()) return ""
        return if (h.startsWith("@")) h else "@$h"
    }

    private fun normName(raw: String?): String = raw?.trim().orEmpty().lowercase()

    private fun keyFor(id: String, name: String, handle: String): String {
        val cid = id.trim()
        if (cid.isNotEmpty()) return "id:$cid"
        val h = normHandle(handle)
        if (h.isNotEmpty()) return "h:$h"
        return "n:${normName(name)}"
    }

    private fun rebuildIndexesLocked() {
        blockedIds.clear()
        blockedHandles.clear()
        blockedNames.clear()
        for (c in blockedByKey.values) {
            val cid = c.id.trim()
            if (cid.isNotEmpty()) blockedIds.add(cid)
            val h = normHandle(c.handle)
            if (h.isNotEmpty()) blockedHandles.add(h)
            val n = normName(c.name)
            if (n.length >= 2) blockedNames.add(n)
        }
    }

    private fun isBlocked(channelId: String?, channelName: String?, handle: String?): Boolean {
        synchronized(lock) {
            if (blockedByKey.isEmpty()) return false
            val cid = channelId?.trim().orEmpty()
            if (cid.isNotEmpty() && cid in blockedIds) return true
            val h = normHandle(handle)
            if (h.isNotEmpty() && h in blockedHandles) return true
            val n = normName(channelName)
            if (n.length >= 2 && n in blockedNames) return true
            return false
        }
    }

    private fun loadBlocked() {
        val raw = runCatching { host?.storageGet(STORAGE_KEY) }.getOrNull().orEmpty()
        synchronized(lock) {
            blockedByKey.clear()
            if (raw.isNotEmpty()) {
                runCatching {
                    val arr = JSONArray(raw)
                    for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        val id = o.optString("i").trim()
                        val name = o.optString("n").trim()
                        val handle = o.optString("h").trim()
                        val avatar = o.optString("a").trim()
                        val sub = o.optBoolean("s", false)
                        if (id.isEmpty() && name.isEmpty() && handle.isEmpty()) continue
                        val displayName = name.ifEmpty { handle.ifEmpty { id } }
                        val entry = BlockedChannel(id, displayName, handle, avatar, sub)
                        blockedByKey[keyFor(id, displayName, handle)] = entry
                    }
                }
            }
            rebuildIndexesLocked()
        }
    }

    private fun saveBlocked() {
        val h = host ?: return
        val payload = synchronized(lock) {
            val arr = JSONArray()
            for (c in blockedByKey.values) {
                arr.put(
                    JSONObject()
                        .put("i", c.id)
                        .put("n", c.name)
                        .put("h", c.handle)
                        .put("a", if (c.avatarUrl.length <= 1024) c.avatarUrl else "")
                        .put("s", c.subscribed),
                )
            }
            var str = arr.toString()
            if (str.length > MAX_STORAGE_CHARS) {
                // Fallback without avatar URLs if the list grows huge
                val compact = JSONArray()
                for (c in blockedByKey.values) {
                    compact.put(
                        JSONObject()
                            .put("i", c.id)
                            .put("n", c.name)
                            .put("h", c.handle)
                            .put("s", c.subscribed),
                    )
                }
                str = compact.toString()
            }
            str
        }
        runCatching { h.storageSet(STORAGE_KEY, payload) }
        PluginHooks.notifyDataChanged()
    }

    private fun blockChannel(ch: DisplayChannel) {
        synchronized(lock) {
            val k = keyFor(ch.id, ch.name, ch.handle)
            blockedByKey[k] = BlockedChannel(ch.id, ch.name, ch.handle, ch.avatarUrl, ch.subscribed)
            rebuildIndexesLocked()
        }
        saveBlocked()
        host?.toast("Blocked ${ch.name}")
    }

    private fun unblockChannel(ch: DisplayChannel) {
        synchronized(lock) {
            val direct = keyFor(ch.id, ch.name, ch.handle)
            blockedByKey.remove(direct)
            val cid = ch.id.trim()
            val h = normHandle(ch.handle)
            val n = normName(ch.name)
            val it = blockedByKey.entries.iterator()
            while (it.hasNext()) {
                val e = it.next().value
                val sameId = cid.isNotEmpty() && e.id.trim() == cid
                val sameHandle = h.isNotEmpty() && normHandle(e.handle) == h
                val sameName = cid.isEmpty() && h.isEmpty() && n.isNotEmpty() && normName(e.name) == n
                if (sameId || sameHandle || sameName) it.remove()
            }
            rebuildIndexesLocked()
        }
        saveBlocked()
        host?.toast("Unhid ${ch.name}")
    }

    private fun dp(ctx: Context, v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), ctx.resources.displayMetrics).toInt()

    private fun isDark(ctx: Context): Boolean =
        (ctx.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

    private fun pillDrawable(color: Int, radiusPx: Float, strokeColor: Int = Color.TRANSPARENT, strokePx: Int = 0): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusPx
            setColor(color)
            if (strokePx > 0) setStroke(strokePx, strokeColor)
        }
    }

    private fun isActivityAlive(ctx: Context): Boolean {
        val act = ctx as? Activity ?: return true
        return !act.isFinishing && !act.isDestroyed
    }

    private fun openManagerDialog(ctx: Context) {
        try {
            if (!isActivityAlive(ctx)) return
            val dark = isDark(ctx)
            val bg = if (dark) Color.parseColor("#14161C") else Color.parseColor("#F8F9FC")
            val cardBg = if (dark) Color.parseColor("#1E222B") else Color.WHITE
            val textPrimary = if (dark) Color.parseColor("#F1F3F8") else Color.parseColor("#14161C")
            val textSecondary = if (dark) Color.parseColor("#9DA5B4") else Color.parseColor("#5C6473")
            val strokeColor = if (dark) Color.parseColor("#2E3442") else Color.parseColor("#E1E5EE")
            val accent = if (dark) Color.parseColor("#7AB8FF") else Color.parseColor("#2563EB")
            val dangerBg = if (dark) Color.parseColor("#472026") else Color.parseColor("#FEE2E2")
            val dangerFg = if (dark) Color.parseColor("#FF8A96") else Color.parseColor("#B91C1C")
            val okBg = if (dark) Color.parseColor("#1C3B2B") else Color.parseColor("#DCFCE7")
            val okFg = if (dark) Color.parseColor("#7CE4A6") else Color.parseColor("#15803D")
            val subBadgeBg = if (dark) Color.parseColor("#1E314D") else Color.parseColor("#DBEAFE")
            val subBadgeFg = if (dark) Color.parseColor("#8CC3FF") else Color.parseColor("#1D4ED8")

            val root = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(bg)
                setPadding(dp(ctx, 16), dp(ctx, 14), dp(ctx, 16), dp(ctx, 8))
            }

            // Stats card
            val statsCard = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                background = pillDrawable(cardBg, dp(ctx, 16).toFloat(), strokeColor, dp(ctx, 1))
                setPadding(dp(ctx, 14), dp(ctx, 12), dp(ctx, 14), dp(ctx, 12))
            }
            val statsTitle = TextView(ctx).apply {
                setTextColor(textPrimary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                setTypeface(null, Typeface.BOLD)
            }
            val statsSub = TextView(ctx).apply {
                setTextColor(textSecondary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setPadding(0, dp(ctx, 3), 0, 0)
            }
            statsCard.addView(statsTitle)
            statsCard.addView(statsSub)
            root.addView(
                statsCard,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(ctx, 10)
                },
            )

            // Search input + Add manual button
            val searchRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val searchInput = EditText(ctx).apply {
                hint = "Filter by name or @handle…"
                setHintTextColor(textSecondary)
                setTextColor(textPrimary)
                setSingleLine(true)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                background = pillDrawable(cardBg, dp(ctx, 14).toFloat(), strokeColor, dp(ctx, 1))
                setPadding(dp(ctx, 12), dp(ctx, 10), dp(ctx, 12), dp(ctx, 10))
            }
            val addManualBtn = Button(ctx).apply {
                text = "+ @Handle"
                isAllCaps = false
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setTextColor(Color.WHITE)
                background = pillDrawable(accent, dp(ctx, 14).toFloat())
                setPadding(dp(ctx, 12), dp(ctx, 8), dp(ctx, 12), dp(ctx, 8))
                minHeight = 0
                minimumHeight = 0
            }
            searchRow.addView(
                searchInput,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(ctx, 8)
                },
            )
            searchRow.addView(
                addManualBtn,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT),
            )
            root.addView(
                searchRow,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(ctx, 10)
                },
            )

            // Filter tabs
            val tabsScroll = HorizontalScrollView(ctx).apply {
                isHorizontalScrollBarEnabled = false
            }
            val tabsRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
            }
            tabsScroll.addView(tabsRow)
            root.addView(
                tabsScroll,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(ctx, 10)
                },
            )

            // Scrollable channel list
            val maxListHeight = (ctx.resources.displayMetrics.heightPixels * 0.48f).toInt().coerceAtLeast(dp(ctx, 220))
            val scroll = ScrollView(ctx)
            val listContainer = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
            }
            scroll.addView(listContainer)
            root.addView(
                scroll,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, maxListHeight),
            )

            var activeTab = "all" // all | blocked | subscribed | normal
            var query = ""

            fun collectChannels(): List<DisplayChannel> {
                val merged = LinkedHashMap<String, DisplayChannel>()
                // Add blocked entries first so they're always visible & unhideable even if not in current feeds
                synchronized(lock) {
                    for (b in blockedByKey.values) {
                        val k = keyFor(b.id, b.name, b.handle)
                        merged[k] = DisplayChannel(b.id, b.name, b.handle, b.avatarUrl, b.subscribed, true)
                    }
                }
                val known = runCatching { PluginHooks.knownChannels() }.getOrElse { emptyList() }
                for (c in known) {
                    val blocked = isBlocked(c.id, c.name, c.handle)
                    val k = keyFor(c.id, c.name, c.handle)
                    val prev = merged[k]
                    if (prev != null) {
                        merged[k] = DisplayChannel(
                            id = prev.id.ifEmpty { c.id },
                            name = prev.name.ifEmpty { c.name },
                            handle = c.handle.ifEmpty { prev.handle },
                            avatarUrl = c.avatarUrl.ifEmpty { prev.avatarUrl },
                            subscribed = c.subscribed || prev.subscribed,
                            blocked = blocked || prev.blocked,
                        )
                    } else {
                        merged[k] = DisplayChannel(c.id, c.name, c.handle, c.avatarUrl, c.subscribed, blocked)
                    }
                }
                return merged.values.sortedWith(
                    compareByDescending<DisplayChannel> { it.blocked }
                        .thenByDescending { it.subscribed }
                        .thenBy { it.name.lowercase() },
                )
            }

            lateinit var render: () -> Unit

            fun tabChip(id: String, label: String): TextView = TextView(ctx).apply {
                text = label
                val selected = activeTab == id
                setTextColor(if (selected) Color.WHITE else textSecondary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
                background = pillDrawable(
                    if (selected) accent else cardBg,
                    dp(ctx, 18).toFloat(),
                    if (selected) accent else strokeColor,
                    dp(ctx, 1),
                )
                setPadding(dp(ctx, 12), dp(ctx, 6), dp(ctx, 12), dp(ctx, 6))
                setOnClickListener {
                    activeTab = id
                    render()
                }
            }

            fun makeChannelRow(ch: DisplayChannel): View {
                val row = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    background = pillDrawable(cardBg, dp(ctx, 16).toFloat(), strokeColor, dp(ctx, 1))
                    setPadding(dp(ctx, 10), dp(ctx, 10), dp(ctx, 10), dp(ctx, 10))
                }

                // Avatar container (placeholder initial + circular fetched image)
                val avatarSize = dp(ctx, 44)
                val avatarFrame = FrameLayout(ctx)
                val initialBgColors = intArrayOf(
                    Color.parseColor("#3B82F6"), Color.parseColor("#8B5CF6"),
                    Color.parseColor("#EC4899"), Color.parseColor("#10B981"),
                    Color.parseColor("#F59E0B"), Color.parseColor("#06B6D4"),
                )
                val hashIdx = (ch.name.hashCode() and 0x7fffffff) % initialBgColors.size
                val placeholder = TextView(ctx).apply {
                    text = ch.name.trim().take(1).uppercase().ifEmpty { "?" }
                    gravity = Gravity.CENTER
                    setTextColor(Color.WHITE)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                    setTypeface(null, Typeface.BOLD)
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(initialBgColors[hashIdx])
                    }
                }
                val img = ImageView(ctx).apply {
                    scaleType = ImageView.ScaleType.CENTER_CROP
                }
                avatarFrame.addView(placeholder, FrameLayout.LayoutParams(avatarSize, avatarSize))
                avatarFrame.addView(img, FrameLayout.LayoutParams(avatarSize, avatarSize))
                if (ch.avatarUrl.startsWith("http")) {
                    loadCircularAvatar(ch.avatarUrl, img, placeholder, avatarSize)
                }
                row.addView(
                    avatarFrame,
                    LinearLayout.LayoutParams(avatarSize, avatarSize).apply {
                        marginEnd = dp(ctx, 10)
                    },
                )

                // Middle info: Channel name, @handle, badge
                val metaCol = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                }
                val nameView = TextView(ctx).apply {
                    text = ch.name
                    setTextColor(textPrimary)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                    setTypeface(null, Typeface.BOLD)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                }
                val handleText = when {
                    ch.handle.isNotBlank() -> if (ch.handle.startsWith("@")) ch.handle else "@${ch.handle}"
                    ch.id.isNotBlank() -> "@${ch.name.replace(Regex("\\s+"), "").take(18)} • ${ch.id.take(10)}…"
                    else -> "Channel"
                }
                val handleView = TextView(ctx).apply {
                    text = handleText
                    setTextColor(textSecondary)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                }
                val badgesRow = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    setPadding(0, dp(ctx, 3), 0, 0)
                }
                val kindBadge = TextView(ctx).apply {
                    text = if (ch.subscribed) "Subscribed" else "Normal"
                    setTextColor(if (ch.subscribed) subBadgeFg else textSecondary)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                    setTypeface(null, Typeface.BOLD)
                    background = pillDrawable(
                        if (ch.subscribed) subBadgeBg else (if (dark) Color.parseColor("#2A2F3B") else Color.parseColor("#EEF0F5")),
                        dp(ctx, 8).toFloat(),
                    )
                    setPadding(dp(ctx, 7), dp(ctx, 2), dp(ctx, 7), dp(ctx, 2))
                }
                badgesRow.addView(kindBadge)
                if (ch.blocked) {
                    val blkBadge = TextView(ctx).apply {
                        text = "Blocked"
                        setTextColor(dangerFg)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                        setTypeface(null, Typeface.BOLD)
                        background = pillDrawable(dangerBg, dp(ctx, 8).toFloat())
                        setPadding(dp(ctx, 7), dp(ctx, 2), dp(ctx, 7), dp(ctx, 2))
                    }
                    badgesRow.addView(
                        blkBadge,
                        LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                            marginStart = dp(ctx, 6)
                        },
                    )
                }

                metaCol.addView(nameView)
                metaCol.addView(handleView)
                metaCol.addView(badgesRow)
                row.addView(
                    metaCol,
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginEnd = dp(ctx, 8)
                    },
                )

                // Block / Unhide button
                val actionBtn = Button(ctx).apply {
                    text = if (ch.blocked) "Unhide" else "Block"
                    isAllCaps = false
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(if (ch.blocked) okFg else dangerFg)
                    background = pillDrawable(if (ch.blocked) okBg else dangerBg, dp(ctx, 14).toFloat())
                    setPadding(dp(ctx, 12), dp(ctx, 6), dp(ctx, 12), dp(ctx, 6))
                    minHeight = 0
                    minimumHeight = 0
                    minWidth = 0
                    minimumWidth = 0
                    setOnClickListener {
                        if (ch.blocked) unblockChannel(ch) else blockChannel(ch)
                        render()
                    }
                }
                row.addView(
                    actionBtn,
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT),
                )
                return row
            }

            render = {
                if (isActivityAlive(ctx)) {
                    val all = collectChannels()
                    val blockedList = all.filter { it.blocked }
                    val availableList = all.filter { !it.blocked }
                    val subAvail = availableList.count { it.subscribed }
                    val normAvail = availableList.count { !it.subscribed }

                    statsTitle.text = "Blocked: ${blockedList.size}   •   Can block: ${availableList.size}"
                    statsSub.text = "Subscribed: $subAvail   •   Normal: $normAvail  (hidden from Feed & Search)"

                    tabsRow.removeAllViews()
                    val chipDefs = listOf(
                        "all" to "All (${all.size})",
                        "blocked" to "Blocked (${blockedList.size})",
                        "subscribed" to "Subscribed (${all.count { it.subscribed }})",
                        "normal" to "Normal (${all.count { !it.subscribed }})",
                    )
                    for ((tid, tlabel) in chipDefs) {
                        tabsRow.addView(
                            tabChip(tid, tlabel),
                            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                                marginEnd = dp(ctx, 6)
                            },
                        )
                    }

                    val q = query.trim().lowercase()
                    val filtered = all.filter { ch ->
                        val tabOk = when (activeTab) {
                            "blocked" -> ch.blocked
                            "subscribed" -> ch.subscribed
                            "normal" -> !ch.subscribed
                            else -> true
                        }
                        if (!tabOk) return@filter false
                        if (q.isEmpty()) true
                        else ch.name.lowercase().contains(q) ||
                            ch.handle.lowercase().contains(q) ||
                            ch.id.lowercase().contains(q)
                    }

                    listContainer.removeAllViews()
                    if (filtered.isEmpty()) {
                        val emptyText = when {
                            activeTab == "blocked" -> "No channels blocked yet.\nTap Block on any Subscribed or Normal channel to hide it from Feed & Search."
                            q.isNotEmpty() -> "No channels match \"$query\"."
                            else -> "No channels discovered yet.\nBrowse Home, Subscriptions, or Search once and channels will appear here automatically."
                        }
                        listContainer.addView(
                            TextView(ctx).apply {
                                text = emptyText
                                setTextColor(textSecondary)
                                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                                gravity = Gravity.CENTER
                                setPadding(dp(ctx, 16), dp(ctx, 28), dp(ctx, 16), dp(ctx, 28))
                            },
                        )
                    } else {
                        val shown = filtered.take(MAX_ROWS_RENDERED)
                        for (ch in shown) {
                            listContainer.addView(
                                makeChannelRow(ch),
                                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                                    bottomMargin = dp(ctx, 8)
                                },
                            )
                        }
                        if (filtered.size > MAX_ROWS_RENDERED) {
                            listContainer.addView(
                                TextView(ctx).apply {
                                    text = "Showing first $MAX_ROWS_RENDERED of ${filtered.size}. Use the search bar to find more."
                                    setTextColor(textSecondary)
                                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                                    gravity = Gravity.CENTER
                                    setPadding(dp(ctx, 8), dp(ctx, 6), dp(ctx, 8), dp(ctx, 10))
                                },
                            )
                        }
                    }
                }
            }

            searchInput.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    query = s?.toString().orEmpty()
                    render()
                }
            })

            addManualBtn.setOnClickListener {
                openManualBlockDialog(ctx) { render() }
            }

            render()

            AlertDialog.Builder(ctx)
                .setTitle("Channel BlackList")
                .setView(root)
                .setPositiveButton("Done", null)
                .setNeutralButton("Refresh Subs") { _, _ ->
                    host?.toast("Refreshing subscribed channels…")
                    PluginHooks.refreshSubscribedChannelsAsync(
                        Runnable {
                            mainHandler.post { openManagerDialog(ctx) }
                        },
                    )
                }
                .show()

            // Also silently pull fresh subscribed channels while dialog is open
            PluginHooks.refreshSubscribedChannelsAsync(
                Runnable {
                    mainHandler.post { render() }
                },
            )
        } catch (t: Throwable) {
            host?.log("dialog error: ${t.message}")
            host?.toast("Channel BlackList error: ${t.message}")
        }
    }

    private fun openManualBlockDialog(ctx: Context, onChanged: () -> Unit) {
        if (!isActivityAlive(ctx)) return
        val col = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(ctx, 18), dp(ctx, 8), dp(ctx, 18), dp(ctx, 4))
        }
        val input = EditText(ctx).apply {
            hint = "@handle, channel name, or UC... ID"
            setSingleLine(true)
        }
        col.addView(input)
        AlertDialog.Builder(ctx)
            .setTitle("Block a channel")
            .setMessage("Enter a channel @handle (e.g. @example), exact channel name, or UC... channel ID.")
            .setView(col)
            .setPositiveButton("Block") { _, _ ->
                val raw = input.text.toString().trim()
                if (raw.isEmpty()) return@setPositiveButton
                val isId = raw.startsWith("UC") && raw.length >= 20
                val isHandle = raw.startsWith("@")
                val entry = DisplayChannel(
                    id = if (isId) raw else "",
                    name = if (isHandle) raw.removePrefix("@") else raw,
                    handle = if (isHandle) raw else "",
                    avatarUrl = "",
                    subscribed = false,
                    blocked = false,
                )
                blockChannel(entry)
                onChanged()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun loadCircularAvatar(rawUrl: String, target: ImageView, placeholder: View, sizePx: Int) {
        val url = if (rawUrl.startsWith("//")) "https:$rawUrl" else rawUrl
        target.tag = url
        val cached = avatarCache.get(url)
        if (cached != null && !cached.isRecycled) {
            target.setImageBitmap(cached)
            placeholder.visibility = View.INVISIBLE
            return
        }
        target.setImageDrawable(null)
        placeholder.visibility = View.VISIBLE
        try {
            imgExecutor.execute {
                val bmp = runCatching {
                    val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                        connectTimeout = 5000
                        readTimeout = 5000
                        instanceFollowRedirects = true
                        setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 13) SparkyTube")
                    }
                    try {
                        if (conn.responseCode in 200..299) {
                            conn.inputStream.use { raw ->
                                BitmapFactory.decodeStream(raw)?.let { decoded ->
                                    toCircle(decoded, sizePx).also {
                                        if (it !== decoded) decoded.recycle()
                                    }
                                }
                            }
                        } else null
                    } finally {
                        conn.disconnect()
                    }
                }.getOrNull() ?: return@execute
                avatarCache.put(url, bmp)
                mainHandler.post {
                    if (target.tag == url) {
                        target.setImageBitmap(bmp)
                        placeholder.visibility = View.INVISIBLE
                    }
                }
            }
        } catch (_: Throwable) {
        }
    }

    private fun toCircle(src: Bitmap, size: Int): Bitmap {
        val side = minOf(src.width, src.height)
        val x = (src.width - side) / 2
        val y = (src.height - side) / 2
        val sq = Bitmap.createBitmap(src, x, y, side, side)
        val out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        val r = size / 2f
        canvas.drawCircle(r, r, r, paint)
        paint.xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC_IN)
        canvas.drawBitmap(sq, Rect(0, 0, side, side), Rect(0, 0, size, size), paint)
        if (sq !== src) sq.recycle()
        return out
    }
}
