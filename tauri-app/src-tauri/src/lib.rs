mod attachments;
mod commands;
mod events;
mod groups;
mod ids;
mod network;
mod notifications;
mod persistence;
mod state;
mod transfers;
mod tray;
mod tray_preview;
mod updates;
mod views;

const DEFAULT_TTL: u8 = 8;
const DISCOVERY_PORT: u16 = 37020;

pub fn run() {
    tauri::Builder::default()
        .manage(attachments::PreviewFiles::default())
        .register_asynchronous_uri_scheme_protocol("attachment", |context, request, responder| {
            let path = attachments::resolve(context.app_handle(), request.uri().path());
            tauri::async_runtime::spawn(async move {
                responder.respond(attachments::response(path, request).await);
            });
        })
        .manage(updates::PendingUpdate::default())
        .manage(updates::UpdateSettings::default())
        .plugin(tauri_plugin_updater::Builder::new().build())
        .invoke_handler(tauri::generate_handler![
            commands::create_group,
            commands::personal_avatar,
            commands::set_personal_avatar,
            commands::group_settings,
            commands::set_max_relays,
            commands::set_group_avatar,
            commands::global_relay_disabled,
            commands::set_relay_disabled,
            commands::discover_relays,
            commands::join_group,
            commands::close_session,
            commands::list_saved_groups,
            commands::activate_saved_group,
            commands::retry_saved_group,
            commands::delete_saved_group,
            commands::send_group_text,
            commands::send_direct_text,
            commands::announce_nickname,
            commands::send_file,
            commands::resume_file_transfer,
            commands::request_file_resume,
            commands::get_members,
            commands::get_connection_status,
            commands::list_network_interfaces,
            commands::probe_relay_addr,
            commands::pick_file,
            commands::save_temp_file,
            commands::save_file_as,
            commands::app_version,
            commands::share_retained_update_package,
            commands::install_received_update_package,
            tray::set_close_to_tray,
            tray::open_main_window,
            tray::is_main_window_visible,
            tray_preview::set_tray_unread,
            tray_preview::subscribe_tray_preview,
            tray_preview::tray_action,
            notifications::set_notifications_enabled,
            updates::check_update,
            updates::install_update,
            updates::set_retain_installer,
            updates::get_retained_update_package,
        ])
        .setup(|app| {
            use tauri::Manager;

            let groups_path = app
                .path()
                .app_local_data_dir()
                .map_err(|err| -> Box<dyn std::error::Error> { Box::new(err) })?
                .join("groups.json");
            let groups = groups::Groups::load(groups_path);
            let group_events = groups.subscribe();
            let state = state::AppState::new(groups.clone());
            let sent_files = state.sent_files.clone();
            let received_files = state.received_files.clone();
            let received_update_packages = state.received_update_packages.clone();
            app.manage(state);
            tauri::async_runtime::spawn(attachments::clean_periodically(received_files.clone()));
            notifications::setup(app);
            tray::setup(app)?;
            let handle = app.handle().clone();
            tauri::async_runtime::spawn(events::forward_events(
                handle,
                group_events,
                sent_files,
                received_files,
                received_update_packages,
            ));
            tauri::async_runtime::spawn(async move {
                groups.restore_all().await;
                groups.start_recovery(groups::RECONNECT_INTERVAL).await;
            });
            Ok(())
        })
        .run(tauri::generate_context!())
        .expect("failed to run LAN Mesh Tauri app");
}
