use crate::{
    DEFAULT_TTL,
    groups::GroupRuntime,
    ids::{err_string, id},
    state::{SentFile, SentFiles},
    views::{SendFileResponse, TransferProgressEvent},
};
use lan_mesh_core::{FileChunkReader, FileId, MessageTarget, update_package_message};
use std::path::Path;
use tauri::{AppHandle, Emitter};

pub(crate) async fn send_file_from_client(
    app: &AppHandle,
    sent_files: &SentFiles,
    runtime: &GroupRuntime,
    file_id: FileId,
    file: SentFile,
    update_version: Option<&str>,
) -> Result<SendFileResponse, String> {
    let SentFile {
        path,
        target,
        sender_nickname,
    } = &file;
    let mut reader = FileChunkReader::open(
        path,
        file_id,
        runtime.group_id(),
        runtime.session().device_id(),
        target.clone(),
        DEFAULT_TTL,
    )
    .await
    .map_err(err_string)?
    .with_sender_nickname(sender_nickname.clone());
    let chunk_count = reader.chunk_count();
    let total_size = reader.total_size();
    let file_name = Path::new(path)
        .file_name()
        .and_then(|name| name.to_str())
        .map(ToString::to_string);
    let mut done_chunks = 0;
    if let Some(version) = update_version {
        runtime
            .session()
            .route_message(update_package_message(
                file_id,
                version.to_string(),
                file_name
                    .clone()
                    .unwrap_or_else(|| "update-package.zip".to_string()),
                total_size,
                reader.sha256().to_string(),
                runtime.group_id(),
                runtime.session().device_id(),
                target.clone(),
                DEFAULT_TTL,
            ))
            .await
            .map_err(err_string)?;
    }
    {
        let mut sent = sent_files.lock().await;
        if sent.contains_key(&file_id) {
            return Err("文件 ID 已被使用".to_string());
        }
        sent.insert(file_id, file.clone());
    }

    let emit_progress = |chunk_index, done_chunks, status, error| {
        let _ = app.emit(
            "mesh://transfer-progress",
            TransferProgressEvent {
                preview_id: None,
                group_id: id(runtime.group_id().0),
                neighbor_id: None,
                file_id: id(file_id.0),
                file_name: file_name.clone(),
                sender_nickname: sender_nickname.clone(),
                direction: "outgoing",
                chunk_index,
                chunk_count,
                done_chunks,
                total_size,
                status,
                path: None,
                error,
                from: None,
                target_device_id: match target {
                    MessageTarget::Device { device_id } => Some(id(device_id.0)),
                    MessageTarget::Broadcast => None,
                },
            },
        );
    };
    let send_result: Result<(), String> = async {
        while let Some(message) = reader.next_message().await.map_err(err_string)? {
            runtime
                .session()
                .route_message(message)
                .await
                .map_err(err_string)?;
            let chunk_index = done_chunks;
            done_chunks += 1;
            let status = if done_chunks >= chunk_count {
                "done"
            } else {
                "running"
            };
            emit_progress(chunk_index, done_chunks, status, None);
        }
        Ok(())
    }
    .await;
    if let Err(error) = send_result {
        emit_progress(done_chunks, done_chunks, "failed", Some(error.clone()));
        return Err(error);
    }

    Ok(SendFileResponse {
        preview_id: crate::attachments::register(app, Path::new(path)),
        file_id: id(file_id.0),
        chunk_count,
        total_size,
    })
}
