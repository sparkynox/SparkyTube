mod commands;
pub mod core;

use core::store::AppStore;
use std::sync::Arc;

#[cfg_attr(mobile, tauri::mobile_entry_point)]
pub fn run() {
    let store = Arc::new(AppStore::load());
    let http = core::build_http_client();

    tauri::Builder::default()
        .manage(commands::AppState { store, http })
        .invoke_handler(tauri::generate_handler![
            commands::get_feed,
            commands::get_shorts,
            commands::search_videos,
            commands::get_watch,
            commands::resolve_stream,
            commands::get_transcript,
            commands::download_stream,
            commands::get_comments,
            commands::get_ryd,
            commands::get_sponsorblock,
            commands::get_library,
            commands::record_history,
            commands::save_position,
            commands::add_stats,
            commands::clear_history,
            commands::toggle_saved,
            commands::toggle_sub,
            commands::block_channel,
            commands::unblock_channel,
            commands::update_settings,
            commands::toggle_incognito,
            commands::get_incognito,
            commands::open_downloads_dir,
            commands::open_external,
        ])
        .run(tauri::generate_context!())
        .expect("error while running SparkyTube");
}
