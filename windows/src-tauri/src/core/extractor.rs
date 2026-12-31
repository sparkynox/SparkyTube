use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use std::fs;
use std::path::PathBuf;
use std::sync::{Mutex, OnceLock};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

const REMOTE_CONFIG_URL: &str =
    "https://raw.githubusercontent.com/sparkynox/SparkyTube/main/remote_config.json";
const INNERTUBE_PLAYER_URL: &str = "https://www.youtube.com/youtubei/v1/player?prettyPrint=false";
const CONFIG_TTL_SECS: u64 = 30 * 60;

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct StreamQuality {
    pub label: String,
    pub height: u32,
    pub url: String,
    pub audio_url: Option<String>,
    pub is_muxed: bool,
    pub mime: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct CaptionTrack {
    pub lang: String,
    pub name: String,
    pub base_url: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ResolvedStream {
    pub video_id: String,
    pub title: String,
    pub duration_sec: u64,
    pub source: String,
    pub is_live: bool,
    pub qualities: Vec<StreamQuality>,
    pub captions: Vec<CaptionTrack>,
    pub note: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct TranscriptLine {
    pub start: f64,
    pub text: String,
}

#[derive(Clone)]
struct AriaServer {
    label: String,
    base_url: String,
    key: String,
}

struct CachedAria {
    fetched_at: u64,
    servers: Vec<AriaServer>,
}

static ARIA_CACHE: OnceLock<Mutex<Option<CachedAria>>> = OnceLock::new();

fn now_secs() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(0)
}

fn encode_uri_component(input: &str) -> String {
    let mut out = String::with_capacity(input.len());
    for b in input.bytes() {
        match b {
            b'A'..=b'Z' | b'a'..=b'z' | b'0'..=b'9' | b'-' | b'_' | b'.' | b'~' => {
                out.push(b as char);
            }
            _ => {
                out.push_str(&format!("%{b:02X}"));
            }
        }
    }
    out
}

fn absolutize(base: &str, raw: &str) -> String {
    let r = raw.trim();
    if r.starts_with("https://") || r.starts_with("http://") {
        r.to_string()
    } else if r.starts_with('/') {
        format!("{}{}", base.trim_end_matches('/'), r)
    } else {
        format!("{}/{}", base.trim_end_matches('/'), r)
    }
}

fn sanitize_filename(raw: &str) -> String {
    let mut out = String::with_capacity(raw.len().min(120));
    for c in raw.chars() {
        if c.is_ascii_alphanumeric() || matches!(c, ' ' | '-' | '_' | '.' | '(' | ')') {
            out.push(c);
        } else if matches!(c, '/' | '\\' | ':' | '*' | '?' | '"' | '<' | '>' | '|') {
            out.push('_');
        }
        if out.len() >= 100 {
            break;
        }
    }
    let trimmed = out.trim().trim_matches('.');
    if trimmed.is_empty() {
        "sparkytube-video.mp4".to_string()
    } else if trimmed.to_lowercase().ends_with(".mp4")
        || trimmed.to_lowercase().ends_with(".webm")
        || trimmed.to_lowercase().ends_with(".m4a")
    {
        trimmed.to_string()
    } else {
        format!("{trimmed}.mp4")
    }
}

fn decode_xml_entities(input: &str) -> String {
    input
        .replace("&amp;", "&")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&apos;", "'")
        .replace('\n', " ")
}

fn extract_captions(player_json: &Value) -> Vec<CaptionTrack> {
    let mut out = Vec::new();
    let Some(arr) = player_json
        .get("captions")
        .and_then(|c| c.get("playerCaptionsTracklistRenderer"))
        .and_then(|r| r.get("captionTracks"))
        .and_then(|t| t.as_array())
    else {
        return out;
    };
    for t in arr {
        let Some(base_url) = t.get("baseUrl").and_then(|x| x.as_str()) else {
            continue;
        };
        if !base_url.starts_with("https://") {
            continue;
        }
        let lang = t
            .get("languageCode")
            .and_then(|x| x.as_str())
            .unwrap_or("en")
            .to_string();
        let name = t
            .get("name")
            .and_then(|n| {
                n.get("simpleText").and_then(|s| s.as_str()).or_else(|| {
                    n.get("runs")
                        .and_then(|r| r.as_array())
                        .and_then(|a| a.first())
                        .and_then(|f| f.get("text"))
                        .and_then(|s| s.as_str())
                })
            })
            .unwrap_or(&lang)
            .to_string();
        out.push(CaptionTrack {
            lang,
            name,
            base_url: base_url.to_string(),
        });
    }
    out
}

/// Fetches only standard unencrypted direct `url` formats returned by public InnerTube player.
/// Intentionally does NOT perform PoToken/BotGuard attestation or signature/cipher decryption.
async fn try_innertube_direct(
    client: &reqwest::Client,
    video_id: &str,
) -> (Vec<StreamQuality>, Vec<CaptionTrack>, String, u64, bool) {
    let body = json!({
        "videoId": video_id,
        "context": {
            "client": {
                "clientName": "WEB",
                "clientVersion": "2.20260805.01.00",
                "hl": "en",
                "gl": "US"
            }
        }
    });
    let Ok(resp) = client
        .post(INNERTUBE_PLAYER_URL)
        .header("Content-Type", "application/json")
        .header("Origin", "https://www.youtube.com")
        .header("Referer", "https://www.youtube.com/")
        .header("Cookie", "SOCS=CAI")
        .timeout(Duration::from_secs(7))
        .json(&body)
        .send()
        .await
    else {
        return (Vec::new(), Vec::new(), String::new(), 0, false);
    };
    if !resp.status().is_success() {
        return (Vec::new(), Vec::new(), String::new(), 0, false);
    }
    let Ok(root) = resp.json::<Value>().await else {
        return (Vec::new(), Vec::new(), String::new(), 0, false);
    };

    let captions = extract_captions(&root);
    let details = root.get("videoDetails");
    let title = details
        .and_then(|d| d.get("title"))
        .and_then(|x| x.as_str())
        .unwrap_or("")
        .to_string();
    let duration_sec = details
        .and_then(|d| d.get("lengthSeconds"))
        .and_then(|x| x.as_str())
        .and_then(|s| s.parse::<u64>().ok())
        .unwrap_or(0);
    let is_live = details
        .and_then(|d| d.get("isLive"))
        .and_then(|x| x.as_bool())
        .unwrap_or(false);

    let mut qualities = Vec::new();
    let sd = root.get("streamingData");

    // 1. Progressive muxed MP4 streams (plain `url` only).
    if let Some(formats) = sd.and_then(|s| s.get("formats")).and_then(|f| f.as_array()) {
        for f in formats {
            let Some(url) = f.get("url").and_then(|x| x.as_str()) else {
                continue;
            };
            if !url.starts_with("https://") {
                continue;
            }
            let mime = f
                .get("mimeType")
                .and_then(|x| x.as_str())
                .unwrap_or("video/mp4")
                .to_string();
            let height = f.get("height").and_then(|x| x.as_u64()).unwrap_or(360) as u32;
            let label = f
                .get("qualityLabel")
                .and_then(|x| x.as_str())
                .map(str::to_string)
                .unwrap_or_else(|| format!("{height}p"));
            qualities.push(StreamQuality {
                label,
                height,
                url: url.to_string(),
                audio_url: None,
                is_muxed: true,
                mime,
            });
        }
    }

    // 2. Adaptive streams with plain `url` only (pair with best plain audio if present).
    if let Some(adaptive) = sd
        .and_then(|s| s.get("adaptiveFormats"))
        .and_then(|f| f.as_array())
    {
        let mut best_audio: Option<(u64, String)> = None;
        for f in adaptive {
            let mime = f.get("mimeType").and_then(|x| x.as_str()).unwrap_or("");
            if !mime.starts_with("audio/") {
                continue;
            }
            let Some(url) = f.get("url").and_then(|x| x.as_str()) else {
                continue;
            };
            if !url.starts_with("https://") {
                continue;
            }
            let br = f.get("bitrate").and_then(|x| x.as_u64()).unwrap_or(0);
            let is_mp4 = mime.starts_with("audio/mp4");
            let score = br + if is_mp4 { 500_000 } else { 0 };
            if best_audio.as_ref().map(|b| score > b.0).unwrap_or(true) {
                best_audio = Some((score, url.to_string()));
            }
        }
        if let Some((_, audio_url)) = best_audio {
            for f in adaptive {
                let mime = f.get("mimeType").and_then(|x| x.as_str()).unwrap_or("");
                if !mime.starts_with("video/mp4") {
                    continue;
                }
                let Some(url) = f.get("url").and_then(|x| x.as_str()) else {
                    continue;
                };
                if !url.starts_with("https://") {
                    continue;
                }
                let height = f.get("height").and_then(|x| x.as_u64()).unwrap_or(0) as u32;
                if height == 0 || qualities.iter().any(|q| q.height == height) {
                    continue;
                }
                qualities.push(StreamQuality {
                    label: format!("{height}p"),
                    height,
                    url: url.to_string(),
                    audio_url: Some(audio_url.clone()),
                    is_muxed: false,
                    mime: mime.to_string(),
                });
            }
        }
    }

    qualities.sort_by(|a, b| b.height.cmp(&a.height).then(b.is_muxed.cmp(&a.is_muxed)));
    (qualities, captions, title, duration_sec, is_live)
}

async fn load_remote_aria_servers(client: &reqwest::Client) -> Vec<AriaServer> {
    let cache = ARIA_CACHE.get_or_init(|| Mutex::new(None));
    let now = now_secs();
    if let Ok(g) = cache.lock() {
        if let Some(c) = g.as_ref() {
            if now.saturating_sub(c.fetched_at) < CONFIG_TTL_SECS && !c.servers.is_empty() {
                return c.servers.clone();
            }
        }
    }

    let Ok(resp) = client
        .get(REMOTE_CONFIG_URL)
        .header("Cache-Control", "no-cache")
        .timeout(Duration::from_secs(7))
        .send()
        .await
    else {
        return Vec::new();
    };
    if !resp.status().is_success() {
        return Vec::new();
    }
    let Ok(outer) = resp.json::<Value>().await else {
        return Vec::new();
    };
    let Some(payload_str) = outer.get("payload").and_then(|x| x.as_str()) else {
        return Vec::new();
    };
    let Ok(payload) = serde_json::from_str::<Value>(payload_str) else {
        return Vec::new();
    };
    let Some(cfg) = payload.get("lazyaria") else {
        return Vec::new();
    };
    let default_key = cfg
        .get("defaultKey")
        .and_then(|x| x.as_str())
        .unwrap_or("")
        .trim()
        .to_string();
    let Some(arr) = cfg.get("servers").and_then(|x| x.as_array()) else {
        return Vec::new();
    };

    let mut servers = Vec::new();
    for (idx, item) in arr.iter().enumerate() {
        let (raw_url, raw_key, raw_label) = if let Some(s) = item.as_str() {
            (s.trim().trim_end_matches('/').to_string(), default_key.clone(), format!("Server {}", idx + 1))
        } else if let Some(obj) = item.as_object() {
            let u = obj
                .get("url")
                .and_then(|x| x.as_str())
                .unwrap_or("")
                .trim()
                .trim_end_matches('/')
                .to_string();
            let k = match obj.get("key") {
                Some(Value::String(s)) => s.clone(),
                Some(Value::Null) | None => default_key.clone(),
                _ => default_key.clone(),
            };
            let lbl = obj
                .get("label")
                .and_then(|x| x.as_str())
                .filter(|s| !s.trim().is_empty())
                .map(str::to_string)
                .unwrap_or_else(|| format!("Server {}", idx + 1));
            (u, k, lbl)
        } else {
            continue;
        };

        if raw_url.starts_with("https://") || raw_url.starts_with("http://") {
            servers.push(AriaServer {
                label: raw_label,
                base_url: raw_url,
                key: raw_key,
            });
        }
    }

    if !servers.is_empty() {
        if let Ok(mut g) = cache.lock() {
            *g = Some(CachedAria {
                fetched_at: now,
                servers: servers.clone(),
            });
        }
    }
    servers
}

fn parse_aria_qualities(base_url: &str, json: &Value) -> Vec<StreamQuality> {
    let mut out = Vec::new();
    let Some(list) = json.get("qualities").and_then(|x| x.as_array()) else {
        return out;
    };
    for q in list {
        let Some(raw_url) = q.get("url").and_then(|x| x.as_str()) else {
            continue;
        };
        if raw_url.trim().is_empty() {
            continue;
        }
        let height = q.get("height").and_then(|x| x.as_u64()).unwrap_or(360) as u32;
        let full_url = absolutize(base_url, raw_url);
        let full_audio = q
            .get("audio")
            .and_then(|x| x.as_str())
            .filter(|s| !s.trim().is_empty())
            .map(|a| absolutize(base_url, a));
        let is_muxed = full_audio.is_none();
        out.push(StreamQuality {
            label: format!("{height}p"),
            height,
            url: full_url,
            audio_url: full_audio,
            is_muxed,
            mime: "video/mp4".to_string(),
        });
    }
    out
}

async fn query_aria_server(
    client: &reqwest::Client,
    srv: &AriaServer,
    video_id: &str,
    timeout_ms: u64,
) -> Option<(Vec<StreamQuality>, String, u64)> {
    let req_url = format!(
        "{}/resolve?v={}&key={}",
        srv.base_url.trim_end_matches('/'),
        encode_uri_component(video_id),
        encode_uri_component(&srv.key),
    );
    let resp = client
        .get(&req_url)
        .timeout(Duration::from_millis(timeout_ms.clamp(2_000, 12_000)))
        .send()
        .await
        .ok()?;
    if !resp.status().is_success() {
        return None;
    }
    let json = resp.json::<Value>().await.ok()?;
    let mut qualities = parse_aria_qualities(&srv.base_url, &json);
    if qualities.is_empty() {
        return None;
    }
    // If server indicates more qualities exist, attempt one fast follow-up so desktop immediately gets HD options.
    if json.get("more").and_then(|x| x.as_bool()).unwrap_or(false) {
        let full_url = format!("{req_url}&full=1");
        if let Ok(full_resp) = client
            .get(&full_url)
            .timeout(Duration::from_secs(8))
            .send()
            .await
        {
            if full_resp.status().is_success() {
                if let Ok(full_json) = full_resp.json::<Value>().await {
                    for extra in parse_aria_qualities(&srv.base_url, &full_json) {
                        if !qualities
                            .iter()
                            .any(|q| q.height == extra.height && q.is_muxed == extra.is_muxed)
                        {
                            qualities.push(extra);
                        }
                    }
                }
            }
        }
    }
    // Prefer muxed qualities at equal height for rock-solid single-element playback on WebView2 / PocketNT.
    qualities.sort_by(|a, b| b.height.cmp(&a.height).then(b.is_muxed.cmp(&a.is_muxed)));
    let title = json
        .get("title")
        .and_then(|x| x.as_str())
        .unwrap_or("")
        .to_string();
    let duration_sec = json.get("duration").and_then(|x| x.as_u64()).unwrap_or(0);
    Some((qualities, title, duration_sec))
}

pub async fn resolve_stream(
    client: &reqwest::Client,
    video_id: &str,
    custom_aria_url: Option<&str>,
    custom_aria_key: Option<&str>,
    prefer_aria_first: bool,
) -> Result<ResolvedStream, String> {
    let vid = video_id.trim();
    if vid.is_empty() {
        return Err("Missing video ID".to_string());
    }

    // 1. Custom LazyAria server configured in Settings (if set).
    if let Some(raw_url) = custom_aria_url.map(str::trim).filter(|s| !s.is_empty()) {
        if raw_url.starts_with("https://") || raw_url.starts_with("http://") {
            let custom = AriaServer {
                label: "Custom Aria".to_string(),
                base_url: raw_url.trim_end_matches('/').to_string(),
                key: custom_aria_key.unwrap_or("").trim().to_string(),
            };
            if let Some((qualities, title, duration_sec)) =
                query_aria_server(client, &custom, vid, 11_000).await
            {
                return Ok(ResolvedStream {
                    video_id: vid.to_string(),
                    title,
                    duration_sec,
                    source: "LazyAria Custom".to_string(),
                    is_live: false,
                    qualities,
                    captions: Vec::new(),
                    note: String::new(),
                });
            }
        }
    }

    // 2. Public unencrypted InnerTube direct streams + captions.
    let (direct_q, captions, direct_title, direct_dur, is_live) =
        try_innertube_direct(client, vid).await;

    if !prefer_aria_first && !direct_q.is_empty() {
        return Ok(ResolvedStream {
            video_id: vid.to_string(),
            title: direct_title,
            duration_sec: direct_dur,
            source: "Direct".to_string(),
            is_live,
            qualities: direct_q,
            captions,
            note: String::new(),
        });
    }

    // 3. SparkyTube LazyAria servers loaded dynamically from remote_config.json (never logged!).
    let mut servers = load_remote_aria_servers(client).await;
    if !servers.is_empty() {
        let rot = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map(|d| d.subsec_nanos() as usize)
            .unwrap_or(0)
            % servers.len();
        servers.rotate_left(rot);

        let started = Instant::now();
        let budget = Duration::from_secs(24);
        for srv in servers.into_iter().take(4) {
            let elapsed = started.elapsed();
            if elapsed >= budget {
                break;
            }
            let remaining_ms = budget.saturating_sub(elapsed).as_millis() as u64;
            if remaining_ms < 2_000 {
                break;
            }
            if let Some((qualities, title, duration_sec)) =
                query_aria_server(client, &srv, vid, remaining_ms.min(11_000)).await
            {
                return Ok(ResolvedStream {
                    video_id: vid.to_string(),
                    title: if title.is_empty() { direct_title } else { title },
                    duration_sec: if duration_sec > 0 { duration_sec } else { direct_dur },
                    source: format!("LazyAria {}", srv.label),
                    is_live: false,
                    qualities,
                    captions,
                    note: String::new(),
                });
            }
        }
    }

    if !direct_q.is_empty() {
        return Ok(ResolvedStream {
            video_id: vid.to_string(),
            title: direct_title,
            duration_sec: direct_dur,
            source: "Direct".to_string(),
            is_live,
            qualities: direct_q,
            captions,
            note: String::new(),
        });
    }

    Ok(ResolvedStream {
        video_id: vid.to_string(),
        title: direct_title,
        duration_sec: direct_dur,
        source: "Embed Fallback".to_string(),
        is_live,
        qualities: Vec::new(),
        captions,
        note: "Direct stream servers unavailable right now. Switched to YouTube embed fallback (or open in browser).".to_string(),
    })
}

pub async fn fetch_transcript(
    client: &reqwest::Client,
    base_url: &str,
) -> Result<Vec<TranscriptLine>, String> {
    let clean = base_url.trim();
    if !clean.starts_with("https://") {
        return Err("Invalid transcript URL".to_string());
    }
    let sep = if clean.contains('?') { "&" } else { "?" };
    let json3_url = if clean.contains("fmt=") {
        clean.to_string()
    } else {
        format!("{clean}{sep}fmt=json3")
    };

    let resp = client
        .get(&json3_url)
        .timeout(Duration::from_secs(10))
        .send()
        .await
        .map_err(|e| format!("Transcript error: {e}"))?;
    if !resp.status().is_success() {
        return Err(format!("Transcript HTTP {}", resp.status()));
    }
    let body = resp
        .text()
        .await
        .map_err(|e| format!("Transcript read error: {e}"))?;

    let mut lines = Vec::new();
    if let Ok(json) = serde_json::from_str::<Value>(&body) {
        if let Some(events) = json.get("events").and_then(|x| x.as_array()) {
            for ev in events {
                let start = ev
                    .get("tStartMs")
                    .and_then(|x| x.as_f64())
                    .unwrap_or(0.0)
                    / 1000.0;
                let mut text = String::new();
                if let Some(segs) = ev.get("segs").and_then(|x| x.as_array()) {
                    for s in segs {
                        if let Some(u) = s.get("utf8").and_then(|x| x.as_str()) {
                            text.push_str(u);
                        }
                    }
                }
                let cleaned = text.replace('\n', " ").trim().to_string();
                if !cleaned.is_empty() {
                    lines.push(TranscriptLine {
                        start,
                        text: cleaned,
                    });
                }
            }
        }
        return Ok(lines);
    }

    // Minimal XML fallback (`<text start="1.23" dur="2.0">...</text>`)
    for chunk in body.split("<text ").skip(1) {
        let Some((attrs, rest)) = chunk.split_once('>') else {
            continue;
        };
        let Some((content, _)) = rest.split_once("</text>") else {
            continue;
        };
        let start = attrs
            .split("start=\"")
            .nth(1)
            .and_then(|s| s.split('"').next())
            .and_then(|n| n.parse::<f64>().ok())
            .unwrap_or(0.0);
        let text = decode_xml_entities(content).trim().to_string();
        if !text.is_empty() {
            lines.push(TranscriptLine { start, text });
        }
    }
    Ok(lines)
}

pub async fn download_stream_file(
    client: &reqwest::Client,
    url: &str,
    filename: &str,
) -> Result<String, String> {
    let trimmed = url.trim();
    if !trimmed.starts_with("https://") && !trimmed.starts_with("http://") {
        return Err("Only http/https stream URLs are allowed".to_string());
    }
    let dir: PathBuf = dirs::download_dir()
        .unwrap_or_else(|| PathBuf::from("."))
        .join("SparkyTube");
    fs::create_dir_all(&dir).map_err(|e| format!("Could not create Downloads/SparkyTube: {e}"))?;

    let safe_name = sanitize_filename(filename);
    let mut target = dir.join(&safe_name);
    if target.exists() {
        let stem = target
            .file_stem()
            .and_then(|s| s.to_str())
            .unwrap_or("video")
            .to_string();
        let ext = target
            .extension()
            .and_then(|s| s.to_str())
            .unwrap_or("mp4")
            .to_string();
        target = dir.join(format!("{stem}-{}.{ext}", now_secs()));
    }

    let resp = client
        .get(trimmed)
        .timeout(Duration::from_secs(180))
        .send()
        .await
        .map_err(|e| format!("Download request failed: {e}"))?;
    if !resp.status().is_success() {
        return Err(format!("Download HTTP {}", resp.status()));
    }
    let bytes = resp
        .bytes()
        .await
        .map_err(|e| format!("Download failed: {e}"))?;
    fs::write(&target, &bytes).map_err(|e| format!("Could not save file: {e}"))?;
    Ok(target.to_string_lossy().to_string())
}
