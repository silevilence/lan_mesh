use crate::{
    DEFAULT_TTL,
    groups::{GroupEvent, GroupRuntime},
    ids::{err_string, id, neighbor},
    notifications::{NotificationTarget, notify_when_hidden},
    state::{ReceivedFiles, ReceivedUpdatePackage, ReceivedUpdatePackages, SentFiles},
    views::{
        MemberEvent, MessageEvent, NeighborEvent, TransferProgressEvent, UpdatePackageReadyEvent,
    },
};
use lan_mesh_core::{
    FileAssemblyStatus, FileChunkPayload, FileResumeRequestPayload, GroupId, Message,
    MessageHeader, MessageTarget, Session, SessionEvent, resend_file_chunks,
};
use std::path::PathBuf;
use tauri::{AppHandle, Emitter};
use tokio::sync::broadcast;

pub(crate) async fn forward_events(
    app: AppHandle,
    mut events: broadcast::Receiver<GroupEvent>,
    sent_files: SentFiles,
    received_files: ReceivedFiles,
    received_update_packages: ReceivedUpdatePackages,
) {
    loop {
        match events.recv().await {
            Ok(GroupEvent::Session { runtime, event }) => {
                emit_event(
                    &app,
                    &runtime,
                    &sent_files,
                    &received_files,
                    &received_update_packages,
                    (*event).clone(),
                )
                .await;
            }
            Ok(GroupEvent::GroupsChanged | GroupEvent::ResyncRequired)
            | Err(broadcast::error::RecvError::Lagged(_)) => {
                let _ = app.emit("mesh://groups-changed", ());
            }
            Err(broadcast::error::RecvError::Closed) => return,
        }
    }
}

async fn emit_event(
    app: &AppHandle,
    runtime: &GroupRuntime,
    sent_files: &SentFiles,
    received_files: &ReceivedFiles,
    received_update_packages: &ReceivedUpdatePackages,
    event: SessionEvent,
) {
    let session = runtime.session();
    let group_id = runtime.group_id();
    match event {
        SessionEvent::NeighborOnline {
            neighbor_id,
            peer_addr,
        } => {
            let _ = app.emit(
                "mesh://neighbor-online",
                NeighborEvent {
                    group_id: id(group_id.0),
                    neighbor_id: neighbor(neighbor_id),
                    peer_addr: peer_addr.to_string(),
                },
            );
        }
        SessionEvent::NeighborOffline {
            neighbor_id,
            peer_addr,
        } => {
            let _ = app.emit(
                "mesh://neighbor-offline",
                NeighborEvent {
                    group_id: id(group_id.0),
                    neighbor_id: neighbor(neighbor_id),
                    peer_addr: peer_addr.to_string(),
                },
            );
        }
        SessionEvent::MessageReceived {
            neighbor_id,
            message,
        } => {
            // Relaying another device's private message must not create a local
            // conversation, receive its attachment, or display a notification.
            let target = match &message {
                Message::Text { header, .. }
                | Message::FileChunk { header, .. }
                | Message::FileResumeRequest { header, .. }
                | Message::UpdatePackage { header, .. } => Some(&header.target),
                _ => None,
            };
            if matches!(target, Some(MessageTarget::Device { device_id }) if *device_id != session.device_id())
            {
                return;
            }
            emit_message_side_events(
                app,
                runtime,
                neighbor_id,
                received_files,
                received_update_packages,
                &message,
            )
            .await;
            if let Message::FileResumeRequest { payload, .. } = &message
                && let Err(error) =
                    resend_saved_chunks(app, session, group_id, sent_files, payload).await
            {
                let _ = app.emit(
                    "mesh://desktop-error",
                    crate::views::DesktopError {
                        operation: "回应文件续传请求失败",
                        error: format!(
                            "群组：{}\n文件：{}\n{error}",
                            group_id.0, payload.file_id.0
                        ),
                    },
                );
            }
            let _ = app.emit(
                "mesh://message-received",
                MessageEvent {
                    group_id: id(group_id.0),
                    neighbor_id: neighbor(neighbor_id),
                    message,
                },
            );
        }
    }
}

pub(crate) async fn resend_saved_chunks(
    app: &AppHandle,
    session: &Session,
    group_id: GroupId,
    sent_files: &SentFiles,
    request: &FileResumeRequestPayload,
) -> Result<usize, String> {
    let sent = sent_files
        .lock()
        .await
        .get(&request.file_id)
        .cloned()
        .ok_or_else(|| "file is not available for resume".to_string())?;
    let messages = resend_file_chunks(
        &sent.path,
        request,
        group_id,
        session.device_id(),
        sent.target,
        DEFAULT_TTL,
    )
    .await
    .map_err(err_string)?;
    let resent_chunks = messages.len();

    for mut message in messages {
        let progress = if let Message::FileChunk { header, payload } = &mut message {
            payload.sender_nickname = sent.sender_nickname.clone();
            Some(TransferProgressEvent {
                preview_id: None,
                group_id: id(group_id.0),
                neighbor_id: None,
                file_id: id(payload.file_id.0),
                file_name: Some(payload.file_name.clone()),
                sender_nickname: payload.sender_nickname.clone(),
                direction: "outgoing",
                chunk_index: payload.chunk_index,
                chunk_count: payload.chunk_count,
                done_chunks: payload.chunk_index + 1,
                total_size: payload.total_size,
                status: if payload.chunk_index + 1 >= payload.chunk_count {
                    "done"
                } else {
                    "running"
                },
                path: None,
                error: None,
                from: None,
                target_device_id: target_device_id(header),
            })
        } else {
            None
        };
        session.route_message(message).await.map_err(err_string)?;
        if let Some(progress) = progress {
            let _ = app.emit("mesh://transfer-progress", progress);
        }
    }

    Ok(resent_chunks)
}

async fn emit_message_side_events(
    app: &AppHandle,
    runtime: &GroupRuntime,
    neighbor_id: lan_mesh_core::NeighborId,
    received_files: &ReceivedFiles,
    received_update_packages: &ReceivedUpdatePackages,
    message: &Message,
) {
    let group_id = runtime.group_id();
    match message {
        Message::MemberChanged { payload, .. } => {
            let _ = app.emit(
                "mesh://member-changed",
                MemberEvent {
                    group_id: id(group_id.0),
                    device_id: id(payload.device_id.0),
                    change: payload.change,
                    nickname: payload.nickname.clone(),
                    nickname_updated: payload.nickname_updated,
                },
            );
        }
        Message::FileChunk { header, payload } => {
            let mut event = if update_package_matches(received_update_packages, payload).await {
                receive_file_chunk(received_files, payload).await
            } else {
                incoming_progress(
                    payload,
                    payload.chunk_index + 1,
                    "failed",
                    None,
                    Some("更新包元数据与文件分片不一致"),
                )
            };
            event.group_id = id(group_id.0);
            event.neighbor_id = Some(neighbor(neighbor_id));
            event.from = Some(id(header.source_device_id.0));
            event.target_device_id = target_device_id(header);
            if event.status == "done" {
                notify_when_hidden(
                    app,
                    &notification_title(
                        runtime.group_name(),
                        header,
                        payload.sender_nickname.as_deref(),
                        "文件",
                    ),
                    &payload.file_name,
                    NotificationTarget::new(id(group_id.0), notification_target_device_id(header)),
                );
                if let Some(path) = event.path.as_ref().map(PathBuf::from) {
                    event.preview_id = crate::attachments::register(app, &path);
                    let package = {
                        let mut packages = received_update_packages.lock().await;
                        if let Some(package) = packages.get_mut(&payload.file_id) {
                            package.path = Some(path.clone());
                            Some(package.metadata.clone())
                        } else {
                            None
                        }
                    };
                    if let Some(package) = package {
                        let _ = app.emit(
                            "mesh://update-package-ready",
                            UpdatePackageReadyEvent {
                                installable: crate::updates::is_newer_version(&package.version),
                                current_version: env!("CARGO_PKG_VERSION"),
                                group_id: id(group_id.0),
                                file_id: id(payload.file_id.0),
                                version: package.version,
                                file_name: package.file_name,
                                source_device_id: id(package.source_device_id.0),
                            },
                        );
                    }
                }
            }
            let _ = app.emit("mesh://transfer-progress", event);
        }
        Message::UpdatePackage { header, payload } => {
            if payload.source_device_id != header.source_device_id {
                return;
            }
            received_update_packages.lock().await.insert(
                payload.file_id,
                ReceivedUpdatePackage {
                    metadata: payload.clone(),
                    path: None,
                },
            );
        }
        Message::Text { header, payload } => {
            notify_when_hidden(
                app,
                &notification_title(
                    runtime.group_name(),
                    header,
                    payload.sender_nickname.as_deref(),
                    "消息",
                ),
                &payload.content,
                NotificationTarget::new(id(group_id.0), notification_target_device_id(header)),
            );
        }
        _ => {}
    }
}

async fn update_package_matches(
    received_update_packages: &ReceivedUpdatePackages,
    payload: &FileChunkPayload,
) -> bool {
    let packages = received_update_packages.lock().await;
    let Some(package) = packages.get(&payload.file_id) else {
        return true;
    };
    package.metadata.file_name == payload.file_name
        && package.metadata.total_size == payload.total_size
        && package.metadata.sha256 == payload.sha256
}

async fn receive_file_chunk(
    received_files: &ReceivedFiles,
    payload: &FileChunkPayload,
) -> TransferProgressEvent {
    let mut files = received_files.lock().await;
    if let std::collections::hash_map::Entry::Vacant(entry) = files.entry(payload.file_id) {
        let cache_id = uuid::Uuid::new_v4();
        let path = std::env::temp_dir()
            .join("LAN Mesh")
            .join(cache_id.to_string())
            .join(safe_file_name(&payload.file_name));
        if let Some(parent) = path.parent()
            && let Err(err) = tokio::fs::create_dir_all(parent).await
        {
            return incoming_progress(payload, payload.chunk_index + 1, "failed", None, Some(err));
        }
        match lan_mesh_core::FileAssembler::create(
            &path,
            payload.file_id,
            payload.chunk_count,
            payload.total_size,
            payload.sha256.clone(),
        )
        .await
        {
            Ok(assembler) => {
                entry.insert(crate::state::ReceivingFile {
                    cache_id,
                    assembler,
                });
            }
            Err(err) => {
                return incoming_progress(
                    payload,
                    payload.chunk_index + 1,
                    "failed",
                    None,
                    Some(err),
                );
            }
        }
    }

    let Some(file) = files.get_mut(&payload.file_id) else {
        return incoming_progress(
            payload,
            payload.chunk_index + 1,
            "failed",
            None,
            Some("missing assembler"),
        );
    };
    match file.assembler.push_chunk(payload).await {
        Ok(FileAssemblyStatus::Incomplete { missing_chunks }) => incoming_progress(
            payload,
            payload.chunk_count - missing_chunks.len() as u32,
            "running",
            None,
            None::<String>,
        ),
        Ok(FileAssemblyStatus::Complete { path }) => {
            files.remove(&payload.file_id);
            incoming_progress(
                payload,
                payload.chunk_count,
                "done",
                Some(path),
                None::<String>,
            )
        }
        Ok(FileAssemblyStatus::HashMismatch { expected, actual }) => {
            files.remove(&payload.file_id);
            incoming_progress(
                payload,
                payload.chunk_index + 1,
                "failed",
                None,
                Some(format!(
                    "hash mismatch: expected {expected}, actual {actual}"
                )),
            )
        }
        Err(err) => incoming_progress(payload, payload.chunk_index + 1, "failed", None, Some(err)),
    }
}

fn incoming_progress(
    payload: &FileChunkPayload,
    done_chunks: u32,
    status: &'static str,
    path: Option<PathBuf>,
    error: Option<impl ToString>,
) -> TransferProgressEvent {
    TransferProgressEvent {
        preview_id: None,
        group_id: String::new(),
        neighbor_id: None,
        file_id: id(payload.file_id.0),
        file_name: Some(payload.file_name.clone()),
        sender_nickname: payload.sender_nickname.clone(),
        direction: "incoming",
        chunk_index: payload.chunk_index,
        chunk_count: payload.chunk_count,
        done_chunks,
        total_size: payload.total_size,
        status,
        path: path.map(|path| path.to_string_lossy().to_string()),
        error: error.map(|err| err.to_string()),
        from: None,
        target_device_id: None,
    }
}

fn target_device_id(header: &MessageHeader) -> Option<String> {
    match &header.target {
        MessageTarget::Device { device_id } => Some(id(device_id.0)),
        MessageTarget::Broadcast => None,
    }
}

fn notification_title(
    group: &str,
    header: &MessageHeader,
    nickname: Option<&str>,
    kind: &str,
) -> String {
    let device = id(header.source_device_id.0);
    let sender = nickname
        .map(str::trim)
        .filter(|name| !name.is_empty())
        .unwrap_or(&device[..8]);
    let conversation = if matches!(header.target, MessageTarget::Device { .. }) {
        "私聊"
    } else {
        "群聊"
    };
    format!("{group} · {sender} · {conversation}{kind}")
}

fn notification_target_device_id(header: &MessageHeader) -> Option<String> {
    match &header.target {
        MessageTarget::Broadcast => None,
        MessageTarget::Device { .. } => Some(id(header.source_device_id.0)),
    }
}

fn safe_file_name(value: &str) -> String {
    let name = PathBuf::from(value)
        .file_name()
        .and_then(|name| name.to_str())
        .unwrap_or("received-file")
        .trim()
        .to_string();
    if name.is_empty() {
        "received-file".to_string()
    } else {
        name.replace(['\\', '/', ':', '*', '?', '"', '<', '>', '|'], "_")
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use lan_mesh_core::{DeviceId, FileId, GroupId, MessageId};

    #[test]
    fn notification_target_opens_group_for_broadcast_and_sender_for_direct_message() {
        let source_device_id = DeviceId::new();
        let base = MessageHeader {
            message_id: MessageId::new(),
            group_id: GroupId::new(),
            source_device_id,
            target: MessageTarget::Broadcast,
            ttl: 8,
            hop_count: 0,
            timestamp_ms: 0,
        };
        assert_eq!(notification_target_device_id(&base), None);
        assert_eq!(
            notification_title("办公室", &base, Some("小李"), "消息"),
            "办公室 · 小李 · 群聊消息"
        );

        let direct = MessageHeader {
            target: MessageTarget::Device {
                device_id: DeviceId::new(),
            },
            ..base
        };
        assert_eq!(
            notification_target_device_id(&direct),
            Some(id(source_device_id.0))
        );
        assert_eq!(
            notification_title("办公室", &direct, None, "文件"),
            format!("办公室 · {} · 私聊文件", &id(source_device_id.0)[..8])
        );
    }

    #[tokio::test]
    async fn receive_file_chunk_assembles_one_file() {
        let received_files = Default::default();
        let payload = FileChunkPayload {
            file_id: FileId::new(),
            file_name: "hello.txt".to_string(),
            sender_nickname: None,
            chunk_index: 0,
            chunk_count: 1,
            total_size: 5,
            sha256: "2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824".to_string(),
            data: b"hello".to_vec(),
        };

        let event = receive_file_chunk(&received_files, &payload).await;

        assert_eq!(event.status, "done");
        let path = event.path.unwrap();
        assert!(path.ends_with("hello.txt"));
        assert_eq!(tokio::fs::read(&path).await.unwrap(), b"hello");
        let _ = tokio::fs::remove_file(path).await;
    }
}
