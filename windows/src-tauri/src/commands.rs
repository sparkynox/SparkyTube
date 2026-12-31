use crate::core::addons::{self, SponsorSegment, Votes};
use crate::core::extractor::{self, ResolvedStream, TranscriptLine};
use crate::core::innertube::{self, CommentItem, VideoCard, WatchInfo};
use crate::core::store::{AppSettings, AppStore, ChannelEntry, HistoryEntry, LibrarySnapshot};
use std::fs;
use std::process::Command;
use std::sync::Arc;
use tauri::State;

pub struct AppState {
    pub store: Arc<AppStore>,
    pub http: reqwest::Client,
}

fn filter_cards(store: &AppStore, cards: Vec<VideoCard>) -> Vec<VideoCard> {
    cards
        .into_iter()
        .filter(|c| !store.is_blocked(c.channel_id.as_deref(), &c.channel))
        .collect()
}

#[tauri::command]
pub async fn get_feed(
    state: State<'_, AppState>,
    category: String,
) -> Result<Vec<VideoCard>, String> {
    let cards = innertube::fetch_feed(&state.http, &category).await?;
    Ok(filter_cards(&state.store, cards))
}

#[tauri::command]
pub async fn get_shorts(state: State<'_, AppState>) -> Result<Vec<VideoCard>, String> {
    let cards = innertube::fetch_shorts(&state.http).await?;
    Ok(filter_cards(&state.store, cards))
}

#[tauri::command]
pub async fn search_videos(
    state: State<'_, AppState>,
    query: String,
) -> Result<Vec<VideoCard>, String> {
    let cards = innertube::search_videos(&state.http, &query).await?;
    Ok(filter_cards(&state.store, cards))
}

#[tauri::command]
pub async fn get_watch(state: State<'_, AppState>, video_id: String) -> Result<WatchInfo, String> {
    let mut info = innertube::fetch_watch(&state.http, &video_id).await?;
    info.related = filter_cards(&state.store, info.related);
    Ok(info)
}

#[tauri::command]
pub async fn resolve_stream(
    state: State<'_, AppState>,
    video_id: String,
    prefer_aria_first: Option<bool>,
) -> Result<ResolvedStream, String> {
    let settings = state.store.snapshot().data.settings;
    extractor::resolve_stream(
        &state.http,
        &video_id,
        Some(settings.custom_aria_url.as_str()),
        Some(settings.custom_aria_key.as_str()),
        prefer_aria_first.unwrap_or(false),
    )
    .await
}

#[tauri::command]
pub async fn get_transcript(
    state: State<'_, AppState>,
    base_url: String,
) -> Result<Vec<TranscriptLine>, String> {
    extractor::fetch_transcript(&state.http, &base_url).await
}

#[tauri::command]
pub async fn download_stream(
    state: State<'_, AppState>,
    url: String,
    filename: String,
) -> Result<String, String> {
    extractor::download_stream_file(&state.http, &url, &filename).await
}

#[tauri::command]
pub async fn get_comments(
    state: State<'_, AppState>,
    token: String,
) -> Result<Vec<CommentItem>, String> {
    innertube::fetch_comments(&state.http, &token).await
}

#[tauri::command]
pub async fn get_ryd(state: State<'_, AppState>, video_id: String) -> Result<Option<Votes>, String> {
    addons::fetch_ryd(&state.http, &video_id).await
}

#[tauri::command]
pub async fn get_sponsorblock(
    state: State<'_, AppState>,
    video_id: String,
    categories: Vec<String>,
) -> Result<Vec<SponsorSegment>, String> {
    addons::fetch_sponsorblock(&state.http, &video_id, &categories).await
}

#[tauri::command]
pub fn get_library(state: State<'_, AppState>) -> LibrarySnapshot {
    state.store.snapshot()
}

#[tauri::command]
pub fn record_history(state: State<'_, AppState>, entry: HistoryEntry) -> LibrarySnapshot {
    state.store.record_history(entry)
}

#[tauri::command]
pub fn save_position(state: State<'_, AppState>, video_id: String, seconds: f64) {
    state.store.save_position(&video_id, seconds);
}

#[tauri::command]
pub fn add_stats(
    state: State<'_, AppState>,
    watch_delta_sec: u64,
    sb_segments: u64,
    sb_seconds: u64,
) -> LibrarySnapshot {
    state.store.add_stats(watch_delta_sec, sb_segments, sb_seconds)
}

#[tauri::command]
pub fn clear_history(state: State<'_, AppState>) -> LibrarySnapshot {
    state.store.clear_history()
}

#[tauri::command]
pub fn toggle_saved(state: State<'_, AppState>, entry: HistoryEntry) -> LibrarySnapshot {
    state.store.toggle_saved(entry)
}

#[tauri::command]
pub fn toggle_sub(state: State<'_, AppState>, channel: ChannelEntry) -> LibrarySnapshot {
    state.store.toggle_sub(channel)
}

#[tauri::command]
pub fn block_channel(state: State<'_, AppState>, channel: ChannelEntry) -> LibrarySnapshot {
    state.store.block_channel(channel)
}

#[tauri::command]
pub fn unblock_channel(state: State<'_, AppState>, id_or_name: String) -> LibrarySnapshot {
    state.store.unblock_channel(&id_or_name)
}

#[tauri::command]
pub fn update_settings(state: State<'_, AppState>, settings: AppSettings) -> LibrarySnapshot {
    state.store.update_settings(settings)
}

#[tauri::command]
pub fn toggle_incognito(state: State<'_, AppState>) -> bool {
    state.store.toggle_incognito()
}

#[tauri::command]
pub fn get_incognito(state: State<'_, AppState>) -> bool {
    state.store.is_incognito()
}

#[tauri::command]
pub fn open_downloads_dir() -> Result<String, String> {
    let dir = dirs::download_dir()
        .unwrap_or_else(|| std::path::PathBuf::from("."))
        .join("SparkyTube");
    fs::create_dir_all(&dir).map_err(|e| format!("Failed to create folder: {e}"))?;
    let path_str = dir.to_string_lossy().to_string();
    #[cfg(target_os = "windows")]
    {
        Command::new("explorer")
            .arg(&path_str)
            .spawn()
            .map_err(|e| format!("Failed to open folder: {e}"))?;
    }
    #[cfg(target_os = "macos")]
    {
        Command::new("open")
            .arg(&path_str)
            .spawn()
            .map_err(|e| format!("Failed to open folder: {e}"))?;
    }
    #[cfg(target_os = "linux")]
    {
        Command::new("xdg-open")
            .arg(&path_str)
            .spawn()
            .map_err(|e| format!("Failed to open folder: {e}"))?;
    }
    Ok(path_str)
}

#[tauri::command]
pub fn open_external(url: String) -> Result<(), String> {
    let trimmed = url.trim();
    if !trimmed.starts_with("https://") && !trimmed.starts_with("http://") {
        return Err("Only http/https URLs are allowed".to_string());
    }
    #[cfg(target_os = "windows")]
    {
        Command::new("rundll32")
            .args(["url.dll,FileProtocolHandler", trimmed])
            .spawn()
            .map_err(|e| format!("Failed to open browser: {e}"))?;
    }
    #[cfg(target_os = "macos")]
    {
        Command::new("open")
            .arg(trimmed)
            .spawn()
            .map_err(|e| format!("Failed to open browser: {e}"))?;
    }
    #[cfg(target_os = "linux")]
    {
        Command::new("xdg-open")
            .arg(trimmed)
            .spawn()
            .map_err(|e| format!("Failed to open browser: {e}"))?;
    }
    Ok(())
}
