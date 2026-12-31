use serde::{Deserialize, Serialize};
use serde_json::Value;

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct Votes {
    pub likes: u64,
    pub dislikes: u64,
    pub raw_likes: u64,
    pub raw_dislikes: u64,
    pub display_likes: u64,
    pub display_dislikes: u64,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct SponsorSegment {
    pub start: f64,
    pub end: f64,
    pub category: String,
    pub uuid: String,
}

pub async fn fetch_ryd(client: &reqwest::Client, video_id: &str) -> Result<Option<Votes>, String> {
    let vid = video_id.trim();
    if vid.is_empty() {
        return Ok(None);
    }
    let url = format!("https://returnyoutubedislikeapi.com/votes?videoId={vid}");
    let resp = client
        .get(&url)
        .header("User-Agent", "SparkyTube-Win11")
        .send()
        .await
        .map_err(|e| format!("RYD request failed: {e}"))?;
    if resp.status().as_u16() == 404 {
        return Ok(None);
    }
    if !resp.status().is_success() {
        return Err(format!("RYD HTTP {}", resp.status()));
    }
    let o = resp
        .json::<Value>()
        .await
        .map_err(|e| format!("RYD bad JSON: {e}"))?;
    let likes = o.get("likes").and_then(|v| v.as_u64()).unwrap_or(0);
    let dislikes = o.get("dislikes").and_then(|v| v.as_u64()).unwrap_or(0);
    let raw_likes = o.get("rawLikes").and_then(|v| v.as_u64()).unwrap_or(0);
    let raw_dislikes = o.get("rawDislikes").and_then(|v| v.as_u64()).unwrap_or(0);
    Ok(Some(Votes {
        likes,
        dislikes,
        raw_likes,
        raw_dislikes,
        display_likes: if likes > 0 { likes } else { raw_likes },
        display_dislikes: if dislikes > 0 { dislikes } else { raw_dislikes },
    }))
}

pub async fn fetch_sponsorblock(
    client: &reqwest::Client,
    video_id: &str,
    categories: &[String],
) -> Result<Vec<SponsorSegment>, String> {
    let vid = video_id.trim();
    if vid.is_empty() || categories.is_empty() {
        return Ok(Vec::new());
    }
    let cats_json = serde_json::to_string(categories).unwrap_or_else(|_| "[\"sponsor\"]".to_string());
    let resp = client
        .get("https://sponsor.ajay.app/api/skipSegments")
        .query(&[("videoID", vid), ("categories", &cats_json)])
        .send()
        .await
        .map_err(|e| format!("SponsorBlock failed: {e}"))?;
    if resp.status().as_u16() == 404 {
        return Ok(Vec::new());
    }
    if !resp.status().is_success() {
        return Err(format!("SponsorBlock HTTP {}", resp.status()));
    }
    let arr = resp
        .json::<Vec<Value>>()
        .await
        .map_err(|e| format!("SponsorBlock bad JSON: {e}"))?;
    let mut out = Vec::new();
    for item in arr {
        let seg = item.get("segment").and_then(|v| v.as_array());
        let (Some(start), Some(end)) = (
            seg.and_then(|s| s.first()).and_then(|v| v.as_f64()),
            seg.and_then(|s| s.get(1)).and_then(|v| v.as_f64()),
        ) else {
            continue;
        };
        if end <= start {
            continue;
        }
        out.push(SponsorSegment {
            start,
            end,
            category: item
                .get("category")
                .and_then(|v| v.as_str())
                .unwrap_or("sponsor")
                .to_string(),
            uuid: item
                .get("UUID")
                .and_then(|v| v.as_str())
                .unwrap_or("")
                .to_string(),
        });
    }
    Ok(out)
}
