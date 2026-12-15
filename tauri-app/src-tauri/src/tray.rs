use crate::tray_preview;
use std::sync::atomic::{AtomicBool, Ordering};

use tauri::{
    App, AppHandle, Manager, State, WindowEvent,
    menu::{Menu, MenuItem},
    tray::{MouseButton, MouseButtonState, TrayIconBuilder, TrayIconEvent},
};

pub(crate) struct TraySettings {
    close_to_tray: AtomicBool,
    first_hide: AtomicBool,
}

impl Default for TraySettings {
    fn default() -> Self {
        Self {
            close_to_tray: AtomicBool::new(true),
            first_hide: AtomicBool::new(true),
        }
    }
}

pub(crate) fn setup(app: &mut App) -> tauri::Result<()> {
    app.manage(TraySettings::default());
    app.manage(std::sync::Mutex::new(tray_preview::Preview::default()));
    let open_main = MenuItem::with_id(app, "open-main-window", "打开主界面", true, None::<&str>)?;
    let exit = MenuItem::with_id(app, "exit-application", "退出程序", true, None::<&str>)?;
    let menu = Menu::with_items(app, &[&open_main, &exit])?;
    let icon = app
        .default_window_icon()
        .cloned()
        .expect("the application bundle must provide an icon");
    TrayIconBuilder::with_id(tray_preview::ICON_ID)
        .icon(icon)
        .tooltip("LAN Mesh")
        .menu(&menu)
        .show_menu_on_left_click(false)
        .on_menu_event(|app, event| match event.id() {
            id if id == "open-main-window" => show_main_window(app),
            id if id == "exit-application" => app.exit(0),
            _ => {}
        })
        .on_tray_icon_event(|tray, event| {
            match event {
                TrayIconEvent::Enter { rect, .. } | TrayIconEvent::Move { rect, .. } => {
                    return tray_preview::hover(tray.app_handle(), rect);
                }
                TrayIconEvent::Click { .. } | TrayIconEvent::DoubleClick { .. } => {
                    tray_preview::hide(tray.app_handle());
                }
                _ => return,
            }
            if matches!(
                event,
                TrayIconEvent::Click {
                    button: MouseButton::Left,
                    button_state: MouseButtonState::Up,
                    ..
                } | TrayIconEvent::DoubleClick {
                    button: MouseButton::Left,
                    ..
                }
            ) {
                show_main_window(tray.app_handle());
            }
        })
        .build(app)?;

    let window = app
        .get_webview_window("main")
        .expect("the application must provide the main window");
    let event_window = window.clone();
    window.on_window_event(move |event| {
        if matches!(event, WindowEvent::Destroyed) {
            // A hidden preview must not keep the process alive after main closes.
            event_window.app_handle().exit(0);
        }
        if let WindowEvent::CloseRequested { api, .. } = event {
            let settings = event_window.state::<TraySettings>();
            if settings.close_to_tray.load(Ordering::Relaxed) {
                api.prevent_close();
                hide_main_window(&event_window);
            }
        }
    });
    Ok(())
}

#[tauri::command]
pub(crate) fn set_close_to_tray(settings: State<'_, TraySettings>, enabled: bool) {
    settings.close_to_tray.store(enabled, Ordering::Relaxed);
}

#[tauri::command]
pub(crate) fn open_main_window(app: AppHandle) {
    show_main_window(&app);
}

#[tauri::command]
pub(crate) fn is_main_window_visible(app: AppHandle) -> bool {
    main_window_visible(&app)
}

pub(crate) fn main_window_visible(app: &AppHandle) -> bool {
    app.get_webview_window("main").is_some_and(|window| {
        window.is_visible().unwrap_or(false) && !window.is_minimized().unwrap_or(false)
    })
}

fn hide_main_window(window: &tauri::WebviewWindow) {
    let settings = window.state::<TraySettings>();
    if settings.first_hide.swap(false, Ordering::Relaxed) && should_show_tray_hint(window) {
        let _ = notify_rust::Notification::new()
            .app_id("dev.lanmesh.desktop")
            .summary("LAN Mesh 将在后台运行")
            .body("点击托盘图标可打开主界面，右键菜单可退出程序。")
            .show();
    }
    let _ = window.hide();
}

fn should_show_tray_hint(window: &tauri::WebviewWindow) -> bool {
    let Ok(dir) = window.path().app_local_data_dir() else {
        return true;
    };
    if std::fs::create_dir_all(&dir).is_err() {
        return true;
    }
    match std::fs::File::create_new(dir.join("tray-hint-shown")) {
        Ok(_) => true,
        Err(err) => err.kind() != std::io::ErrorKind::AlreadyExists,
    }
}

pub(crate) fn show_main_window(app: &AppHandle) {
    tray_preview::hide(app);
    if let Some(window) = app.get_webview_window("main") {
        let _ = window.show();
        let _ = window.unminimize();
        let _ = window.set_focus();
    }
}
