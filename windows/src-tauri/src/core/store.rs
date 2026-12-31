use serde::{Deserialize, Serialize};
use std::collections::HashMap;
use std::fs;
use std::path::PathBuf;
use std::sync::Mutex;
use std::time::{SystemTime, UNIX_EPOCH};

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct HistoryEntry {
    pub video_id: String,
    pub title: String,
    pub channel: String,
    pub channel_id: Option<String>,
    pub thumbnail: String,
    pub duration: String,
    pub watched_at: u64,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ChannelEntry {
    pub channel_id: String,
    pub name: String,
    pub avatar: Option<String>,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[serde(default)]
pub struct AppStats {
    pub videos_watched: u64,
    pub watch_seconds: u64,
    pub sb_segments_skipped: u64,
    pub sb_seconds_skipped: u64,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(default)]
pub struct AppSettings {
    pub theme: String,
    pub accent: String,
    pub card_layout: String,
    pub nav_style: String,
    pub border_glow: bool,
    pub lite_motion: bool,
    pub sponsorblock: bool,
    pub sb_autoskip: bool,
    pub ryd: bool,
    pub autoplay: bool,
    pub data_saver: bool,
    pub music_mode: bool,
    pub playback_speed: f64,
    pub default_quality: u32,
    pub custom_aria_url: String,
    pub custom_aria_key: String,
    pub sb_categories: Vec<String>,
}

impl Default for AppSettings {
    fn default() -> Self {
        Self {
            theme: "obsidian".to_string(),
            accent: String::new(),
            card_layout: "rounded".to_string(),
            nav_style: "rail".to_string(),
            border_glow: true,
            lite_motion: false,
            sponsorblock: true,
            sb_autoskip: true,
            ryd: true,
            autoplay: true,
            data_saver: false,
            music_mode: false,
            playback_speed: 1.0,
            default_quality: 720,
            custom_aria_url: String::new(),
            custom_aria_key: String::new(),
            sb_categories: vec![
                "sponsor".to_string(),
                "selfpromo".to_string(),
                "intro".to_string(),
                "outro".to_string(),
                "interaction".to_string(),
                "preview".to_string(),
            ],
        }
    }
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[serde(default)]
pub struct LibraryData {
    pub history: Vec<HistoryEntry>,
    pub saved: Vec<HistoryEntry>,
    pub subs: Vec<ChannelEntry>,
    pub blacklist: Vec<ChannelEntry>,
    pub positions: HashMap<String, f64>,
    pub stats: AppStats,
    pub settings: AppSettings,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct LibrarySnapshot {
    pub data: LibraryData,
    pub incognito: bool,
}

pub struct AppStore {
    path: PathBuf,
    state: Mutex<LibraryData>,
    incognito: Mutex<bool>,
}

fn default_store_path() -> PathBuf {
    let base = dirs::config_dir().unwrap_or_else(|| PathBuf::from("."));
    base.join("SparkyTube").join("data.json")
}

fn now_secs() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(0)
}

impl AppStore {
    pub fn load() -> Self {
        let path = default_store_path();
        let data = fs::read_to_string(&path)
            .ok()
            .and_then(|raw| serde_json::from_str::<LibraryData>(&raw).ok())
            .unwrap_or_default();
        Self {
            path,
            state: Mutex::new(data),
            // Incognito is intentionally never persisted so restarting always resets it OFF.
            incognito: Mutex::new(false),
        }
    }

    fn save_locked(&self, data: &LibraryData) {
        if let Some(parent) = self.path.parent() {
            let _ = fs::create_dir_all(parent);
        }
        if let Ok(raw) = serde_json::to_string_pretty(data) {
            let _ = fs::write(&self.path, raw);
        }
    }

    pub fn snapshot(&self) -> LibrarySnapshot {
        let data = self.state.lock().map(|g| g.clone()).unwrap_or_default();
        let incog = self.incognito.lock().map(|g| *g).unwrap_or(false);
        LibrarySnapshot {
            data,
            incognito: incog,
        }
    }

    pub fn is_incognito(&self) -> bool {
        self.incognito.lock().map(|g| *g).unwrap_or(false)
    }

    pub fn toggle_incognito(&self) -> bool {
        let mut g = self.incognito.lock().expect("incognito lock");
        *g = !*g;
        *g
    }

    pub fn record_history(&self, mut entry: HistoryEntry) -> LibrarySnapshot {
        if !self.is_incognito() {
            if let Ok(mut g) = self.state.lock() {
                let is_new = !g.history.iter().any(|h| h.video_id == entry.video_id);
                entry.watched_at = now_secs();
                g.history.retain(|h| h.video_id != entry.video_id);
                g.history.insert(0, entry);
                g.history.truncate(250);
                if is_new {
                    g.stats.videos_watched = g.stats.videos_watched.saturating_add(1);
                }
                self.save_locked(&g);
            }
        }
        self.snapshot()
    }

    pub fn clear_history(&self) -> LibrarySnapshot {
        if let Ok(mut g) = self.state.lock() {
            g.history.clear();
            g.positions.clear();
            self.save_locked(&g);
        }
        self.snapshot()
    }

    pub fn save_position(&self, video_id: &str, seconds: f64) {
        if self.is_incognito() || video_id.trim().is_empty() || !seconds.is_finite() {
            return;
        }
        if let Ok(mut g) = self.state.lock() {
            if seconds < 5.0 {
                g.positions.remove(video_id);
            } else {
                g.positions.insert(video_id.to_string(), seconds);
                if g.positions.len() > 250 {
                    if let Some(first_key) = g.positions.keys().next().cloned() {
                        g.positions.remove(&first_key);
                    }
                }
            }
            self.save_locked(&g);
        }
    }

    pub fn add_stats(
        &self,
        watch_delta_sec: u64,
        sb_segments: u64,
        sb_seconds: u64,
    ) -> LibrarySnapshot {
        if !self.is_incognito() {
            if let Ok(mut g) = self.state.lock() {
                g.stats.watch_seconds = g.stats.watch_seconds.saturating_add(watch_delta_sec);
                g.stats.sb_segments_skipped =
                    g.stats.sb_segments_skipped.saturating_add(sb_segments);
                g.stats.sb_seconds_skipped = g.stats.sb_seconds_skipped.saturating_add(sb_seconds);
                self.save_locked(&g);
            }
        }
        self.snapshot()
    }

    pub fn toggle_saved(&self, mut entry: HistoryEntry) -> LibrarySnapshot {
        if !self.is_incognito() {
            if let Ok(mut g) = self.state.lock() {
                if let Some(pos) = g.saved.iter().position(|x| x.video_id == entry.video_id) {
                    g.saved.remove(pos);
                } else {
                    entry.watched_at = now_secs();
                    g.saved.insert(0, entry);
                    g.saved.truncate(300);
                }
                self.save_locked(&g);
            }
        }
        self.snapshot()
    }

    pub fn toggle_sub(&self, channel: ChannelEntry) -> LibrarySnapshot {
        if !self.is_incognito() && !channel.channel_id.trim().is_empty() {
            if let Ok(mut g) = self.state.lock() {
                if let Some(pos) = g.subs.iter().position(|x| x.channel_id == channel.channel_id) {
                    g.subs.remove(pos);
                } else {
                    g.subs.insert(0, channel);
                }
                self.save_locked(&g);
            }
        }
        self.snapshot()
    }

    pub fn block_channel(&self, channel: ChannelEntry) -> LibrarySnapshot {
        let key = if channel.channel_id.trim().is_empty() {
            channel.name.trim().to_lowercase()
        } else {
            channel.channel_id.trim().to_string()
        };
        if !key.is_empty() {
            if let Ok(mut g) = self.state.lock() {
                let exists = g.blacklist.iter().any(|b| {
                    b.channel_id.eq_ignore_ascii_case(&key)
                        || b.name.eq_ignore_ascii_case(&channel.name)
                });
                if !exists {
                    g.blacklist.insert(
                        0,
                        ChannelEntry {
                            channel_id: key,
                            name: channel.name.trim().to_string(),
                            avatar: channel.avatar,
                        },
                    );
                    self.save_locked(&g);
                }
            }
        }
        self.snapshot()
    }

    pub fn unblock_channel(&self, id_or_name: &str) -> LibrarySnapshot {
        let q = id_or_name.trim().to_lowercase();
        if let Ok(mut g) = self.state.lock() {
            g.blacklist
                .retain(|b| b.channel_id.to_lowercase() != q && b.name.to_lowercase() != q);
            self.save_locked(&g);
        }
        self.snapshot()
    }

    pub fn is_blocked(&self, channel_id: Option<&str>, name: &str) -> bool {
        let Ok(g) = self.state.lock() else {
            return false;
        };
        let n = name.trim().to_lowercase();
        g.blacklist.iter().any(|b| {
            (!n.is_empty() && b.name.trim().eq_ignore_ascii_case(&n))
                || channel_id
                    .map(|cid| !cid.is_empty() && b.channel_id.eq_ignore_ascii_case(cid))
                    .unwrap_or(false)
        })
    }

    pub fn update_settings(&self, settings: AppSettings) -> LibrarySnapshot {
        if let Ok(mut g) = self.state.lock() {
            g.settings = settings;
            self.save_locked(&g);
        }
        self.snapshot()
    }
}
