package dev.sparkynox.sparkytube.homefeed

data class HomeFeedItem(
    val videoId: String?,
    val playlistId: String?,
    val title: String,
    val channelName: String,
    val thumbnailUrl: String,
    val channelAvatarUrl: String? = null,
    val durationText: String,
    val viewCountText: String,
    // Non-null only for Mix/Playlist cards -- "12 videos" style text,
    // shown as a badge over the thumbnail instead of a duration (a
    // playlist doesn't have a single duration the way one video does).
    val itemCountText: String? = null,
    // Shorts (9:16) -- only produced by InnerTubeClient.fetchShorts, never mixed into the normal feeds
    val isShort: Boolean = false,
    // channel page id (UC...), null when the renderer doesn't carry one
    val channelId: String? = null,
    // YouTube's "Not interested" token when the renderer carried one
    val feedbackToken: String? = null,
    // YouTube's "Don't recommend channel" token when the renderer carried one
    val dontRecommendToken: String? = null,
    // non-null only for a "Shorts" shelf row inside a feed: the shorts it holds
    val shortsShelf: List<HomeFeedItem>? = null,
    // how much of the video this account already watched (0-100), from YouTube's own progress overlay
    val watchedPercent: Int = 0,
    // the renderer itself said age-restricted (the local AgeRestrictedStore knows more)
    val ageRestricted: Boolean = false,
    // channel membership video ("Members only" / "Members first" badge)
    val membersOnly: Boolean = false,
    // a community post (text, images, poll) sitting in the feed
    val post: PostData? = null,
    // a titled shelf of videos ("Listen again", ...) shown as a horizontal row
    val shelf: ShelfData? = null
)

data class PostPoll(val choices: List<Pair<String, String?>>, val total: String?)

data class PostData(
    val postId: String,
    val author: String,
    val avatar: String?,
    val time: String,
    val text: String,
    val images: List<String>,
    val poll: PostPoll?,
    val likes: String,
    val channelId: String?,
)

data class ShelfData(val title: String, val subtitle: String?, val items: List<HomeFeedItem>)
