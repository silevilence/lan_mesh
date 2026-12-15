use crate::ids::err_string;
use lan_mesh_core::{DeviceId, GroupId};
use serde::{Deserialize, Serialize};
use std::{sync::Mutex, time::Duration};
use tauri::{
    AppHandle, Emitter, Manager, PhysicalPosition, PhysicalRect, PhysicalSize, Rect, WebviewUrl,
    WebviewWindow, WebviewWindowBuilder, async_runtime::JoinHandle, image::Image, ipc::Channel,
};

pub(crate) const ICON_ID: &str = "lan-mesh-tray";
const LABEL: &str = "tray-preview";
const ICON_SIZE: u32 = 32;

#[derive(Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct PreviewRow {
    group_id: GroupId,
    device_id: Option<DeviceId>,
    title: String,
    context: String,
    summary: String,
    avatar: Option<String>,
    count: u32,
    order: u64,
}

#[derive(Clone, Serialize, Deserialize)]
#[serde(
    tag = "type",
    rename_all = "lowercase",
    rename_all_fields = "camelCase"
)]
pub(crate) enum TrayAction {
    Open {
        group_id: GroupId,
        device_id: Option<DeviceId>,
    },
    Ignore {
        order: u64,
    },
    All,
}

#[derive(Default)]
pub(crate) struct Preview {
    rows: Vec<PreviewRow>,
    updates: Option<Channel<Vec<PreviewRow>>>,
    avatar: Option<Image<'static>>,
    showing_avatar: bool,
    flash: Option<JoinHandle<()>>,
    hover: Option<Hover>,
}

type Bounds = PhysicalRect<i32, u32>;

struct Hover {
    icon: Bounds,
    popup: Bounds,
    outside_ticks: u8,
    timer: JoinHandle<()>,
}

// Run icon and popup changes on the UI thread, including the final reset.
// A timer callback already queued when the last unread disappears is harmless.
fn repeat(app: &AppHandle, millis: u64, tick: fn(&mut Preview, &AppHandle)) -> JoinHandle<()> {
    let app = app.clone();
    tauri::async_runtime::spawn(async move {
        loop {
            tokio::time::sleep(Duration::from_millis(millis)).await;
            let handle = app.clone();
            if app
                .run_on_main_thread(move || {
                    let state = handle.state::<Mutex<Preview>>();
                    tick(&mut state.lock().unwrap(), &handle);
                })
                .is_err()
            {
                break;
            }
        }
    })
}

#[tauri::command]
pub(crate) async fn set_tray_unread(
    window: WebviewWindow,
    rows: Vec<PreviewRow>,
    icon: Vec<u8>,
) -> Result<(), String> {
    if window.label() != "main"
        || (!rows.is_empty() && icon.len() != (ICON_SIZE * ICON_SIZE * 4) as usize)
    {
        return Err("无效的托盘提醒".into());
    }
    let app = window.app_handle().clone();
    // WebView2 must be created outside synchronous IPC. Reuse it after the
    // first reminder and wait for its channel before showing any content.
    if !rows.is_empty() && app.get_webview_window(LABEL).is_none() {
        WebviewWindowBuilder::new(&app, LABEL, WebviewUrl::App("src/tray.html".into()))
            .title("LAN Mesh 未读消息")
            .visible(false)
            .focused(false)
            .focusable(false)
            .skip_taskbar(true)
            .always_on_top(true)
            .decorations(false)
            .transparent(true)
            .shadow(false)
            .resizable(false)
            .inner_size(336., 126.)
            .build()
            .map_err(err_string)?;
    }
    window
        .run_on_main_thread(move || {
            let state = app.state::<Mutex<Preview>>();
            let mut preview = state.lock().unwrap();
            let was_empty = preview.rows.is_empty();
            if was_empty && rows.is_empty() {
                return;
            }
            preview.rows = rows;
            preview.publish();
            let Some(tray) = app.tray_by_id(ICON_ID) else {
                return;
            };
            if preview.rows.is_empty() {
                preview.hide(&app);
                if let Some(timer) = preview.flash.take() {
                    timer.abort();
                }
                preview.avatar = None;
                let _ = tray.set_icon(app.default_window_icon().cloned());
                let _ = tray.set_tooltip(Some("LAN Mesh"));
            } else {
                if was_empty {
                    let _ = tray.set_tooltip(None::<&str>);
                    preview.flash = Some(repeat(&app, 600, Preview::blink));
                }
                if preview.avatar.as_ref().is_none_or(|old| old.rgba() != icon) {
                    preview.avatar = Some(Image::new_owned(icon, ICON_SIZE, ICON_SIZE));
                    preview.showing_avatar = false;
                    preview.blink(&app);
                }
                if let Some(hover) = &preview.hover {
                    let icon = hover.icon;
                    preview.place(&app, icon);
                }
            }
        })
        .map_err(err_string)
}

#[tauri::command]
pub(crate) fn subscribe_tray_preview(window: WebviewWindow, updates: Channel<Vec<PreviewRow>>) {
    if window.label() != LABEL {
        return;
    }
    let state = window.state::<Mutex<Preview>>();
    let mut preview = state.lock().unwrap();
    preview.updates = Some(updates);
    preview.publish();
}

#[tauri::command]
pub(crate) fn tray_action(window: WebviewWindow, payload: TrayAction) -> Result<(), String> {
    if window.label() != LABEL {
        return Err("无效的托盘操作".into());
    }
    let app = window.app_handle();
    hide(app);
    app.emit_to("main", "mesh://tray-action", payload)
        .map_err(err_string)
}

pub(crate) fn hide(app: &AppHandle) {
    app.state::<Mutex<Preview>>().lock().unwrap().hide(app);
}

pub(crate) fn hover(app: &AppHandle, rect: Rect) {
    let state = app.state::<Mutex<Preview>>();
    let mut preview = state.lock().unwrap();
    if preview.rows.is_empty() || preview.updates.is_none() || preview.hover.is_some() {
        return;
    }
    // Windows tray events already carry physical coordinates.
    let icon = Bounds {
        position: rect.position.to_physical(1.),
        size: rect.size.to_physical(1.),
    };
    preview.place(app, icon);
}

impl Preview {
    fn publish(&self) {
        if let Some(updates) = &self.updates {
            let _ = updates.send(self.rows.clone());
        }
    }

    fn blink(&mut self, app: &AppHandle) {
        if self.avatar.is_none() {
            return;
        }
        self.showing_avatar = !self.showing_avatar;
        let image = if self.showing_avatar {
            self.avatar.clone()
        } else {
            app.default_window_icon().cloned()
        };
        if let Some(tray) = app.tray_by_id(ICON_ID) {
            let _ = tray.set_icon(image);
        }
    }

    fn hide(&mut self, app: &AppHandle) {
        if let Some(hover) = self.hover.take() {
            hover.timer.abort();
            if let Some(window) = app.get_webview_window(LABEL) {
                let _ = window.hide();
            }
        }
    }

    fn place(&mut self, app: &AppHandle, icon: Bounds) {
        let Some(window) = app.get_webview_window(LABEL) else {
            return;
        };
        let Ok(Some(monitor)) =
            app.monitor_from_point(icon.position.x.into(), icon.position.y.into())
        else {
            return;
        };
        let popup = placement(
            *monitor.work_area(),
            icon,
            self.rows.len(),
            monitor.scale_factor(),
        );
        let _ = window.set_position(popup.position);
        let _ = window.set_size(popup.size);
        if let Some(hover) = &mut self.hover {
            hover.popup = popup;
        } else if window.show().is_ok() {
            self.hover = Some(Hover {
                icon,
                popup,
                outside_ticks: 0,
                timer: repeat(app, 90, Preview::check_pointer),
            });
        }
    }

    fn check_pointer(&mut self, app: &AppHandle) {
        let Some(hover) = &mut self.hover else { return };
        // Allow a short crossing between the taskbar and popup. Windows may
        // omit the tray Leave event, especially in the overflow panel.
        let inside = app.cursor_position().is_ok_and(|p| {
            [hover.icon, hover.popup].iter().any(|b| {
                let x = p.x - f64::from(b.position.x);
                let y = p.y - f64::from(b.position.y);
                x >= 0. && y >= 0. && x < f64::from(b.size.width) && y < f64::from(b.size.height)
            })
        });
        hover.outside_ticks = if inside { 0 } else { hover.outside_ticks + 1 };
        if hover.outside_ticks >= 4 {
            self.hide(app);
        }
    }
}

fn placement(area: Bounds, icon: Bounds, count: usize, scale: f64) -> Bounds {
    let px = |value: i32| (f64::from(value) * scale).round() as i32;
    let left = area.position.x;
    let top = area.position.y;
    let right = left + area.size.width as i32;
    let bottom = top + area.size.height as i32;
    let width = px(336).min(right - left);
    // tray.css: two borders, 12px list padding, 46px footer, 66px per row.
    let height = px(60 + 66 * count.min(5) as i32).min(bottom - top);
    let gap = px(6);
    let x = icon.position.x;
    let y = icon.position.y;
    let end_x = x + icon.size.width as i32;
    let end_y = y + icon.size.height as i32;
    let (x, y) = if x >= right {
        (right - width - gap, end_y - height)
    } else if end_x <= left {
        (left + gap, end_y - height)
    } else if y - height - gap >= top || end_y + height + gap > bottom {
        (end_x - width + px(24), y.min(bottom) - height - gap)
    } else {
        (end_x - width + px(24), end_y.max(top) + gap)
    };
    Bounds {
        position: PhysicalPosition::new(
            x.clamp(left, right - width),
            y.clamp(top, bottom - height),
        ),
        size: PhysicalSize::new(width as u32, height as u32),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn rect(x: i32, y: i32, width: u32, height: u32) -> Bounds {
        Bounds {
            position: PhysicalPosition::new(x, y),
            size: PhysicalSize::new(width, height),
        }
    }

    #[test]
    fn popup_stays_in_scaled_work_area_on_secondary_monitor() {
        let area = rect(-1920, 0, 1920, 1020);
        let popup = placement(area, rect(-50, 1024, 36, 36), 8, 1.5);
        assert_eq!(popup.size, PhysicalSize::new(504, 585));
        assert_eq!(popup.position, PhysicalPosition::new(-504, 426));
    }

    #[test]
    fn popup_avoids_top_and_side_taskbars() {
        let area = rect(48, 48, 976, 720);
        let top = placement(area, rect(250, 8, 24, 24), 1, 1.);
        assert_eq!(top.position, PhysicalPosition::new(48, 54));
        assert_eq!(top.size.height, 126);
        let left = placement(area, rect(8, 400, 24, 24), 1, 1.);
        assert_eq!(left.position.x, 54);
        let right = placement(area, rect(1024, 400, 24, 24), 1, 1.);
        assert_eq!(right.position.x, 682);
    }
}
