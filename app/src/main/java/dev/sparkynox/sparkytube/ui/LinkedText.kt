package dev.sparkynox.sparkytube.ui

import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withLink
import dev.sparkynox.sparkytube.homefeed.HomeFeedItem

private val URL_REGEX = Regex("""(?i)\b(?:https?://|www\.)[^\s<>"]+""")
private val TIMESTAMP_REGEX = Regex("""(?<!\S)(?:(\d{1,2}):)?([0-5]?\d):([0-5]\d)(?=$|[\s).,;:!?\-])""")
private val YT_VIDEO_REGEX = Regex("""(?i)(?:youtu\.be/|youtube\.com/(?:watch\?.*?v=|shorts/|live/))([A-Za-z0-9_-]{11})""")
private val TRAILING_PUNCT = charArrayOf('.', ',', ')', ';', ':', '!', '?', '\'', ']')

private fun trimUrl(raw: String): Pair<String, String> {
    var url = raw
    var tail = ""
    while (url.isNotEmpty() && url.last() in TRAILING_PUNCT) {
        if (url.last() == ')' && url.count { it == '(' } >= url.count { it == ')' }) break
        tail = url.last() + tail
        url = url.dropLast(1)
    }
    return url to tail
}

private fun parseTimestampMs(h: String?, m: String, s: String): Long {
    val hours = h?.toLongOrNull() ?: 0L
    val mins = m.toLongOrNull() ?: 0L
    val secs = s.toLongOrNull() ?: 0L
    return (hours * 3600L + mins * 60L + secs) * 1000L
}

private fun youtubeVideoIdOf(url: String): String? =
    YT_VIDEO_REGEX.find(url)?.groupValues?.getOrNull(1)

/**
 * Text renderer with tappable URLs (opens YouTube video/short links in-app, others in browser)
 * and tappable timestamps (e.g. 1:23, 1:02:05). Safe inside [androidx.compose.foundation.text.selection.SelectionContainer].
 */
@Composable
fun LinkedText(
    text: String,
    style: TextStyle,
    modifier: Modifier = Modifier,
    maxLines: Int = Int.MAX_VALUE,
    overflow: TextOverflow = TextOverflow.Clip,
    enableTimestamps: Boolean = true,
) {
    val ctx = LocalContext.current
    val openItem = LocalOpenItem.current
    val seekTo = LocalSeekTo.current
    val linkColor = MaterialTheme.colorScheme.primary
    val linkStyles = remember(linkColor) {
        TextLinkStyles(
            style = SpanStyle(
                color = linkColor,
                textDecoration = TextDecoration.Underline,
            ),
        )
    }

    val annotated = remember(text, linkStyles, enableTimestamps) {
        buildAnnotatedString {
            data class SpanMatch(val range: IntRange, val isUrl: Boolean, val raw: String, val tsMs: Long = 0L)
            val hits = ArrayList<SpanMatch>()
            for (m in URL_REGEX.findAll(text)) {
                val (clean, _) = trimUrl(m.value)
                if (clean.isNotEmpty()) {
                    hits += SpanMatch(m.range.first until (m.range.first + clean.length), isUrl = true, raw = clean)
                }
            }
            if (enableTimestamps) {
                for (m in TIMESTAMP_REGEX.findAll(text)) {
                    if (hits.any { m.range.first in it.range || m.range.last in it.range }) continue
                    val ms = parseTimestampMs(m.groupValues[1].ifEmpty { null }, m.groupValues[2], m.groupValues[3])
                    hits += SpanMatch(m.range, isUrl = false, raw = m.value, tsMs = ms)
                }
            }
            hits.sortBy { it.range.first }

            var cursor = 0
            for (h in hits) {
                if (h.range.first < cursor) continue
                if (h.range.first > cursor) append(text.substring(cursor, h.range.first))
                if (h.isUrl) {
                    val fullUrl = if (h.raw.startsWith("http", ignoreCase = true)) h.raw else "https://${h.raw}"
                    val link = LinkAnnotation.Clickable(
                        tag = "url",
                        styles = linkStyles,
                        linkInteractionListener = {
                            val ytId = youtubeVideoIdOf(fullUrl)
                            if (ytId != null) {
                                openItem(
                                    HomeFeedItem(
                                        videoId = ytId,
                                        playlistId = null,
                                        title = "Video",
                                        channelName = "",
                                        thumbnailUrl = "https://i.ytimg.com/vi/$ytId/hqdefault.jpg",
                                        durationText = "",
                                        viewCountText = "",
                                        isShort = fullUrl.contains("/shorts/", ignoreCase = true),
                                    ),
                                )
                            } else {
                                runCatching {
                                    ctx.startActivity(
                                        Intent(Intent.ACTION_VIEW, Uri.parse(fullUrl))
                                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                                    )
                                }.onFailure {
                                    Toast.makeText(ctx, "Couldn't open link", Toast.LENGTH_SHORT).show()
                                }
                            }
                        },
                    )
                    withLink(link) { append(h.raw) }
                } else {
                    val targetMs = h.tsMs
                    val link = LinkAnnotation.Clickable(
                        tag = "ts",
                        styles = linkStyles,
                        linkInteractionListener = { seekTo(targetMs) },
                    )
                    withLink(link) { append(h.raw) }
                }
                cursor = h.range.last + 1
            }
            if (cursor < text.length) append(text.substring(cursor))
        }
    }

    Text(
        text = annotated,
        style = style,
        modifier = modifier,
        maxLines = maxLines,
        overflow = overflow,
    )
}
