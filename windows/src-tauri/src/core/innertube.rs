use serde::{Deserialize, Serialize};
use serde_json::{json, Value};

const INNERTUBE_BASE: &str = "https://www.youtube.com/youtubei/v1";
const CLIENT_VERSION: &str = "2.20260805.01.00";

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct VideoCard {
    pub video_id: String,
    pub title: String,
    pub channel: String,
    pub channel_id: Option<String>,
    pub channel_avatar: Option<String>,
    pub views: String,
    pub published: String,
    pub duration: String,
    pub thumbnail: String,
    pub is_live: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct WatchInfo {
    pub video_id: String,
    pub title: String,
    pub channel: String,
    pub channel_id: Option<String>,
    pub channel_avatar: Option<String>,
    pub subscribers: String,
    pub views: String,
    pub published: String,
    pub like_count: Option<String>,
    pub description: String,
    pub related: Vec<VideoCard>,
    pub comments_token: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct CommentItem {
    pub author: String,
    pub avatar: Option<String>,
    pub text: String,
    pub likes: String,
    pub published: String,
}

fn context_body(extra: Value) -> Value {
    let mut obj = match extra {
        Value::Object(m) => m,
        _ => serde_json::Map::new(),
    };
    obj.insert(
        "context".to_string(),
        json!({
            "client": {
                "clientName": "WEB",
                "clientVersion": CLIENT_VERSION,
                "hl": "en",
                "gl": "US"
            }
        }),
    );
    Value::Object(obj)
}

async fn post(client: &reqwest::Client, path: &str, extra: Value) -> Result<Value, String> {
    let url = format!("{}/{path}?prettyPrint=false", INNERTUBE_BASE);
    let resp = client
        .post(&url)
        .header("Content-Type", "application/json")
        .header("X-YouTube-Client-Name", "1")
        .header("X-YouTube-Client-Version", CLIENT_VERSION)
        .header("Origin", "https://www.youtube.com")
        .header("Referer", "https://www.youtube.com/")
        .header("Cookie", "SOCS=CAI")
        .json(&context_body(extra))
        .send()
        .await
        .map_err(|e| format!("Network error: {e}"))?;

    if !resp.status().is_success() {
        return Err(format!("YouTube returned HTTP {}", resp.status()));
    }
    resp.json::<Value>()
        .await
        .map_err(|e| format!("Invalid response JSON: {e}"))
}

fn read_text(v: Option<&Value>) -> String {
    let Some(v) = v else { return String::new() };
    if let Some(s) = v.get("simpleText").and_then(|x| x.as_str()) {
        return s.to_string();
    }
    if let Some(runs) = v.get("runs").and_then(|x| x.as_array()) {
        let mut out = String::new();
        for r in runs {
            if let Some(t) = r.get("text").and_then(|x| x.as_str()) {
                out.push_str(t);
            }
        }
        return out;
    }
    if let Some(s) = v.get("content").and_then(|x| x.as_str()) {
        return s.to_string();
    }
    String::new()
}

fn last_thumb(v: Option<&Value>) -> Option<String> {
    let obj = v?;
    let arr = obj
        .get("thumbnails")
        .or_else(|| obj.get("sources"))
        .and_then(|x| x.as_array())?;
    let raw = arr.last()?.get("url")?.as_str()?;
    if raw.is_empty() {
        return None;
    }
    if raw.starts_with("//") {
        Some(format!("https:{raw}"))
    } else {
        Some(raw.to_string())
    }
}

fn find_first<'a>(node: &'a Value, key: &str) -> Option<&'a Value> {
    match node {
        Value::Object(map) => {
            if let Some(found) = map.get(key) {
                return Some(found);
            }
            for v in map.values() {
                if let Some(found) = find_first(v, key) {
                    return Some(found);
                }
            }
            None
        }
        Value::Array(arr) => {
            for v in arr {
                if let Some(found) = find_first(v, key) {
                    return Some(found);
                }
            }
            None
        }
        _ => None,
    }
}

fn channel_id_of(r: &Value) -> Option<String> {
    for field in ["ownerText", "longBylineText", "shortBylineText", "title"] {
        if let Some(id) = r
            .get(field)
            .and_then(|x| x.get("runs"))
            .and_then(|x| x.as_array())
            .and_then(|arr| arr.first())
            .and_then(|x| x.get("navigationEndpoint"))
            .and_then(|x| x.get("browseEndpoint"))
            .and_then(|x| x.get("browseId"))
            .and_then(|x| x.as_str())
        {
            if !id.is_empty() {
                return Some(id.to_string());
            }
        }
    }
    r.get("navigationEndpoint")
        .and_then(|x| x.get("browseEndpoint"))
        .and_then(|x| x.get("browseId"))
        .and_then(|x| x.as_str())
        .filter(|s| !s.is_empty())
        .map(|s| s.to_string())
}

fn parse_video_renderer(r: &Value) -> Option<VideoCard> {
    let vid = r.get("videoId")?.as_str()?.trim();
    if vid.is_empty() {
        return None;
    }
    let title = read_text(r.get("title"));
    if title.is_empty() {
        return None;
    }
    let channel = {
        let a = read_text(r.get("ownerText"));
        if !a.is_empty() {
            a
        } else {
            let b = read_text(r.get("longBylineText"));
            if !b.is_empty() {
                b
            } else {
                read_text(r.get("shortBylineText"))
            }
        }
    };
    let views = {
        let s = read_text(r.get("shortViewCountText"));
        if !s.is_empty() {
            s
        } else {
            read_text(r.get("viewCountText"))
        }
    };
    let published = read_text(r.get("publishedTimeText"));
    let duration = read_text(r.get("lengthText"));
    let is_live = duration.is_empty() && (views.to_lowercase().contains("watching") || r.to_string().contains("BADGE_STYLE_TYPE_LIVE_NOW"));
    let thumb = last_thumb(r.get("thumbnail"))
        .unwrap_or_else(|| format!("https://i.ytimg.com/vi/{vid}/hqdefault.jpg"));
    let avatar = last_thumb(
        r.get("channelThumbnailSupportedRenderers")
            .and_then(|x| x.get("channelThumbnailWithLinkRenderer"))
            .and_then(|x| x.get("thumbnail")),
    );

    Some(VideoCard {
        video_id: vid.to_string(),
        title,
        channel,
        channel_id: channel_id_of(r),
        channel_avatar: avatar,
        views,
        published,
        duration: if is_live { "LIVE".to_string() } else { duration },
        thumbnail: thumb,
        is_live,
    })
}

fn collect_videos(node: &Value, out: &mut Vec<VideoCard>, seen: &mut std::collections::HashSet<String>) {
    match node {
        Value::Object(map) => {
            if let Some(vr) = map.get("videoRenderer") {
                if let Some(card) = parse_video_renderer(vr) {
                    if seen.insert(card.video_id.clone()) {
                        out.push(card);
                    }
                }
            }
            if let Some(cvr) = map.get("compactVideoRenderer") {
                if let Some(card) = parse_video_renderer(cvr) {
                    if seen.insert(card.video_id.clone()) {
                        out.push(card);
                    }
                }
            }
            for v in map.values() {
                collect_videos(v, out, seen);
            }
        }
        Value::Array(arr) => {
            for v in arr {
                collect_videos(v, out, seen);
            }
        }
        _ => {}
    }
}

fn find_like_count(root: &Value) -> Option<String> {
    if let Some(vm) = find_first(root, "segmentedLikeDislikeButtonViewModel") {
        let toggle = vm
            .get("likeButtonViewModel")
            .and_then(|x| x.get("likeButtonViewModel"))
            .and_then(|x| x.get("toggleButtonViewModel"))
            .and_then(|x| x.get("toggleButtonViewModel"));
        for branch in ["defaultButtonViewModel", "toggledButtonViewModel"] {
            if let Some(title) = toggle
                .and_then(|x| x.get(branch))
                .and_then(|x| x.get("buttonViewModel"))
                .and_then(|x| x.get("title"))
                .and_then(|x| x.as_str())
                .map(str::trim)
            {
                if !title.is_empty()
                    && title != "0"
                    && !title.eq_ignore_ascii_case("like")
                    && title.chars().any(|c| c.is_ascii_digit())
                {
                    return Some(title.to_string());
                }
            }
        }
    }
    if let Some(seg) = find_first(root, "segmentedLikeDislikeButtonRenderer") {
        let title = read_text(
            seg.get("likeButton")
                .and_then(|x| x.get("toggleButtonRenderer"))
                .and_then(|x| x.get("defaultText")),
        );
        let t = title.trim();
        if !t.is_empty() && t != "0" && !t.eq_ignore_ascii_case("like") && t.chars().any(|c| c.is_ascii_digit()) {
            return Some(t.to_string());
        }
    }
    None
}

fn find_comments_token(root: &Value) -> Option<String> {
    let panels = root.get("engagementPanels")?.as_array()?;
    for p in panels {
        let renderer = p.get("engagementPanelSectionListRenderer")?;
        let id = renderer.get("panelIdentifier").and_then(|x| x.as_str()).unwrap_or("");
        if id.to_lowercase().contains("comment") {
            if let Some(cont) = find_first(renderer, "continuationCommand") {
                if let Some(tok) = cont.get("token").and_then(|x| x.as_str()) {
                    if !tok.is_empty() {
                        return Some(tok.to_string());
                    }
                }
            }
        }
    }
    None
}

pub async fn fetch_feed(client: &reqwest::Client, category: &str) -> Result<Vec<VideoCard>, String> {
    let cat = category.trim();
    if cat.is_empty() || cat.eq_ignore_ascii_case("All") {
        if let Ok(root) = post(client, "browse", json!({ "browseId": "FEwhat_to_watch" })).await {
            let mut items = Vec::new();
            let mut seen = std::collections::HashSet::new();
            collect_videos(&root, &mut items, &mut seen);
            if items.len() >= 6 {
                return Ok(items);
            }
        }
        return search_videos(client, "popular music gaming tech 2026").await;
    }

    let cat_lower = cat.to_lowercase();
    let query = match cat_lower.as_str() {
        "music" => "official music videos trending",
        "gaming" => "gaming highlights gameplay trending",
        "tech" => "technology review gadgets coding",
        "anime" => "anime trailers openings amv",
        "news" => "world news tech news today",
        "live" => "live stream music gaming news",
        "podcasts" => "podcast interview full episode",
        other => other,
    };
    search_videos(client, query).await
}

pub async fn search_videos(client: &reqwest::Client, query: &str) -> Result<Vec<VideoCard>, String> {
    let q = query.trim();
    if q.is_empty() {
        return Ok(Vec::new());
    }
    let root = post(client, "search", json!({ "query": q })).await?;
    let mut items = Vec::new();
    let mut seen = std::collections::HashSet::new();
    collect_videos(&root, &mut items, &mut seen);
    Ok(items)
}

fn collect_shorts(node: &Value, out: &mut Vec<VideoCard>, seen: &mut std::collections::HashSet<String>) {
    match node {
        Value::Object(map) => {
            if let Some(reel) = map.get("reelItemRenderer") {
                if let Some(vid) = reel.get("videoId").and_then(|x| x.as_str()).filter(|s| !s.is_empty()) {
                    if seen.insert(vid.to_string()) {
                        let title = read_text(reel.get("headline"));
                        let views = read_text(reel.get("viewCountText"));
                        let thumb = last_thumb(reel.get("thumbnail"))
                            .unwrap_or_else(|| format!("https://i.ytimg.com/vi/{vid}/hqdefault.jpg"));
                        out.push(VideoCard {
                            video_id: vid.to_string(),
                            title: if title.is_empty() { "YouTube Short".to_string() } else { title },
                            channel: "Shorts".to_string(),
                            channel_id: None,
                            channel_avatar: None,
                            views,
                            published: String::new(),
                            duration: "SHORT".to_string(),
                            thumbnail: thumb,
                            is_live: false,
                        });
                    }
                }
            }
            if let Some(svm) = map.get("shortsLockupViewModel") {
                let vid = svm
                    .get("onTap")
                    .and_then(|x| x.get("innertubeCommand"))
                    .and_then(|x| x.get("reelWatchEndpoint"))
                    .and_then(|x| x.get("videoId"))
                    .and_then(|x| x.as_str())
                    .unwrap_or("");
                if !vid.is_empty() && seen.insert(vid.to_string()) {
                    let meta = svm.get("overlayMetadata");
                    let title = read_text(meta.and_then(|m| m.get("primaryText")));
                    let views = read_text(meta.and_then(|m| m.get("secondaryText")));
                    let thumb = last_thumb(svm.get("thumbnail"))
                        .unwrap_or_else(|| format!("https://i.ytimg.com/vi/{vid}/hqdefault.jpg"));
                    out.push(VideoCard {
                        video_id: vid.to_string(),
                        title: if title.is_empty() { "YouTube Short".to_string() } else { title },
                        channel: "Shorts".to_string(),
                        channel_id: None,
                        channel_avatar: None,
                        views,
                        published: String::new(),
                        duration: "SHORT".to_string(),
                        thumbnail: thumb,
                        is_live: false,
                    });
                }
            }
            if let Some(vr) = map.get("videoRenderer") {
                if let Some(mut card) = parse_video_renderer(vr) {
                    if seen.insert(card.video_id.clone()) {
                        if card.duration.is_empty() {
                            card.duration = "SHORT".to_string();
                        }
                        out.push(card);
                    }
                }
            }
            for v in map.values() {
                collect_shorts(v, out, seen);
            }
        }
        Value::Array(arr) => {
            for v in arr {
                collect_shorts(v, out, seen);
            }
        }
        _ => {}
    }
}

pub async fn fetch_shorts(client: &reqwest::Client) -> Result<Vec<VideoCard>, String> {
    let mut items = Vec::new();
    let mut seen = std::collections::HashSet::new();
    if let Ok(root) = post(client, "search", json!({ "query": "#shorts trending gaming music anime" })).await {
        collect_shorts(&root, &mut items, &mut seen);
    }
    if items.len() < 8 {
        if let Ok(root) = post(client, "browse", json!({ "browseId": "FEwhat_to_watch" })).await {
            collect_shorts(&root, &mut items, &mut seen);
        }
    }
    items.truncate(30);
    Ok(items)
}

pub async fn fetch_watch(client: &reqwest::Client, video_id: &str) -> Result<WatchInfo, String> {
    let vid = video_id.trim();
    if vid.is_empty() {
        return Err("Missing video ID".to_string());
    }
    let root = post(client, "next", json!({ "videoId": vid })).await?;
    let primary = find_first(&root, "videoPrimaryInfoRenderer");
    let secondary = find_first(&root, "videoSecondaryInfoRenderer");
    let owner = secondary
        .and_then(|x| x.get("owner"))
        .and_then(|x| x.get("videoOwnerRenderer"));

    let title = read_text(primary.and_then(|x| x.get("title")));
    let views = read_text(
        primary
            .and_then(|x| x.get("viewCount"))
            .and_then(|x| x.get("videoViewCountRenderer"))
            .and_then(|x| x.get("viewCount")),
    );
    let published = read_text(primary.and_then(|x| x.get("dateText")));
    let description = read_text(secondary.and_then(|x| x.get("attributedDescription")))
        .if_empty_or(|| read_text(secondary.and_then(|x| x.get("description"))));

    let channel = read_text(owner.and_then(|x| x.get("title")));
    let channel_id = owner.and_then(channel_id_of);
    let channel_avatar = last_thumb(owner.and_then(|x| x.get("thumbnail")));
    let subscribers = read_text(owner.and_then(|x| x.get("subscriberCountText")));

    let mut related = Vec::new();
    let mut seen = std::collections::HashSet::new();
    seen.insert(vid.to_string());
    if let Some(sec) = find_first(&root, "secondaryResults") {
        collect_videos(sec, &mut related, &mut seen);
    }

    Ok(WatchInfo {
        video_id: vid.to_string(),
        title,
        channel,
        channel_id,
        channel_avatar,
        subscribers,
        views,
        published,
        like_count: find_like_count(&root),
        description,
        related,
        comments_token: find_comments_token(&root),
    })
}

fn collect_comments(node: &Value, out: &mut Vec<CommentItem>) {
    match node {
        Value::Object(map) => {
            if let Some(payload) = map.get("commentEntityPayload") {
                let props = payload.get("properties");
                let author_obj = payload.get("author");
                let toolbar = payload.get("toolbar");
                let text = read_text(props.and_then(|x| x.get("content")));
                let author = author_obj
                    .and_then(|x| x.get("displayName"))
                    .and_then(|x| x.as_str())
                    .unwrap_or("")
                    .to_string();
                if !text.is_empty() && !author.is_empty() {
                    let likes = toolbar
                        .and_then(|x| x.get("likeCountNotliked"))
                        .and_then(|x| x.as_str())
                        .filter(|s| !s.is_empty() && *s != "0")
                        .unwrap_or("")
                        .to_string();
                    let published = props
                        .and_then(|x| x.get("publishedTime"))
                        .and_then(|x| x.as_str())
                        .unwrap_or("")
                        .to_string();
                    let avatar = author_obj
                        .and_then(|x| x.get("avatarThumbnailUrl"))
                        .and_then(|x| x.as_str())
                        .filter(|s| !s.is_empty())
                        .map(|s| s.to_string());
                    out.push(CommentItem {
                        author,
                        avatar,
                        text,
                        likes,
                        published,
                    });
                }
            } else if let Some(cr) = map.get("commentRenderer") {
                let text = read_text(cr.get("contentText"));
                let author = read_text(cr.get("authorText"));
                if !text.is_empty() && !author.is_empty() {
                    let likes = read_text(cr.get("voteCount"));
                    out.push(CommentItem {
                        author,
                        avatar: last_thumb(cr.get("authorThumbnail")),
                        text,
                        likes: if likes == "0" { String::new() } else { likes },
                        published: read_text(cr.get("publishedTimeText")),
                    });
                }
            }
            for v in map.values() {
                collect_comments(v, out);
            }
        }
        Value::Array(arr) => {
            for v in arr {
                collect_comments(v, out);
            }
        }
        _ => {}
    }
}

pub async fn fetch_comments(client: &reqwest::Client, token: &str) -> Result<Vec<CommentItem>, String> {
    let tok = token.trim();
    if tok.is_empty() {
        return Ok(Vec::new());
    }
    let root = post(client, "next", json!({ "continuation": tok })).await?;
    let mut out = Vec::new();
    collect_comments(&root, &mut out);
    Ok(out)
}

trait StrFallback {
    fn if_empty_or<F: FnOnce() -> String>(self, f: F) -> String;
}

impl StrFallback for String {
    fn if_empty_or<F: FnOnce() -> String>(self, f: F) -> String {
        if self.is_empty() { f() } else { self }
    }
}
