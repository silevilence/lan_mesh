use crate::state::ReceivedFiles;
use std::{
    collections::{HashMap, HashSet},
    fs, io,
    path::{Path, PathBuf},
    sync::Mutex,
    time::Duration,
};
use tauri::{
    AppHandle, Manager,
    http::{Method, Request, Response},
};
use tokio::io::{AsyncReadExt, AsyncSeekExt};
use uuid::Uuid;

#[derive(Default)]
pub(crate) struct PreviewFiles(Mutex<HashMap<Uuid, PathBuf>>);

fn mime(path: &Path) -> Option<&'static str> {
    Some(
        match path.extension()?.to_str()?.to_ascii_lowercase().as_str() {
            "jpg" | "jpeg" => "image/jpeg",
            "png" => "image/png",
            "gif" => "image/gif",
            "webp" => "image/webp",
            "bmp" => "image/bmp",
            "mp4" | "m4v" => "video/mp4",
            "webm" => "video/webm",
            "mov" => "video/quicktime",
            "3gp" => "video/3gpp",
            "txt" | "md" | "log" | "csv" | "json" | "xml" | "yaml" | "yml" | "ini" | "toml"
            | "html" | "css" | "js" => "text/plain",
            _ => return None,
        },
    )
}

// URLs carry a local random token. Only files sent or successfully assembled by this
// process enter this table. The webview never supplies a filesystem path to the reader.
pub(crate) fn register(app: &AppHandle, path: &Path) -> Option<Uuid> {
    mime(path)?;
    let token = Uuid::new_v4();
    app.state::<PreviewFiles>()
        .0
        .lock()
        .unwrap()
        .insert(token, path.to_owned());
    Some(token)
}

pub(crate) fn resolve(app: &AppHandle, path: &str) -> Option<PathBuf> {
    let token = Uuid::parse_str(path.strip_prefix('/')?).ok()?;
    app.state::<PreviewFiles>()
        .0
        .lock()
        .unwrap()
        .get(&token)
        .cloned()
}

const BLOCK: u64 = 1024 * 1024;
const IMAGE_LIMIT: u64 = 32 * BLOCK;

// Media players request open-ended byte ranges and seek to read container metadata.
fn byte_range(range: &str, size: u64) -> Option<(u64, u64)> {
    let (start, end) = range.strip_prefix("bytes=")?.split_once('-')?;
    let (first, last) = if start.is_empty() {
        let count: u64 = end.parse().ok()?;
        (size.saturating_sub(count), size.checked_sub(1)?)
    } else {
        (
            start.parse().ok()?,
            if end.is_empty() {
                size.checked_sub(1)?
            } else {
                end.parse().ok()?
            },
        )
    };
    (first < size && first <= last).then(|| {
        (
            first,
            last.min(size - 1).min(first.saturating_add(BLOCK - 1)),
        )
    })
}

pub(crate) async fn response(
    path: Option<PathBuf>,
    request: Request<Vec<u8>>,
) -> Response<Vec<u8>> {
    let mut builder = Response::builder()
        .header("Access-Control-Allow-Origin", "http://tauri.localhost")
        .header("Access-Control-Expose-Headers", "Content-Range")
        .header("Content-Security-Policy", "sandbox; default-src 'none'")
        .header("X-Content-Type-Options", "nosniff")
        .header("Cache-Control", "no-store")
        .header("Accept-Ranges", "bytes");
    let empty = |builder: tauri::http::response::Builder, status: u16| {
        builder.status(status).body(Vec::new()).unwrap()
    };
    let Some(path) = path else {
        return empty(builder, 404);
    };
    if request.method() != Method::GET && request.method() != Method::HEAD {
        return empty(builder, 405);
    }
    let Ok(mut file) = tokio::fs::File::open(&path).await else {
        return empty(builder, 404);
    };
    let Ok(info) = file.metadata().await else {
        return empty(builder, 500);
    };
    let size = info.len();
    builder = builder.header(
        "Content-Type",
        mime(&path).unwrap_or("application/octet-stream"),
    );
    if request.method() == Method::HEAD {
        return empty(builder.header("Content-Length", size), 200);
    }
    let (start, length) = if let Some(range) = request.headers().get("range") {
        let Some((first, last)) = range.to_str().ok().and_then(|r| byte_range(r, size)) else {
            return empty(
                builder.header("Content-Range", format!("bytes */{size}")),
                416,
            );
        };
        builder = builder
            .status(206)
            .header("Content-Range", format!("bytes {first}-{last}/{size}"));
        (first, last - first + 1)
    } else {
        if size > IMAGE_LIMIT {
            return empty(builder, 413);
        }
        (0, size)
    };
    let mut data = Vec::with_capacity(length as usize);
    if file.seek(io::SeekFrom::Start(start)).await.is_err()
        || file.take(length).read_to_end(&mut data).await.is_err()
        || data.len() as u64 != length
    {
        return empty(builder, 500);
    }
    builder.header("Content-Length", length).body(data).unwrap()
}

const WEEK: Duration = Duration::from_secs(7 * 24 * 3600);

fn plain_file_or_dir(path: &Path) -> Option<fs::Metadata> {
    let metadata = path.symlink_metadata().ok()?;
    #[cfg(windows)]
    {
        use std::os::windows::fs::MetadataExt;
        if metadata.file_attributes() & 0x400 != 0 {
            return None;
        } // junction or other reparse point
    }
    (!metadata.is_symlink()).then_some(metadata)
}

fn sweep(root: &Path, active: &HashSet<Uuid>) {
    if !plain_file_or_dir(root).is_some_and(|m| m.is_dir()) {
        return;
    }
    let Ok(dirs) = fs::read_dir(root) else { return };
    for dir in dirs.flatten() {
        let Ok(id) = Uuid::parse_str(&dir.file_name().to_string_lossy()) else {
            continue;
        };
        if active.contains(&id) || !plain_file_or_dir(&dir.path()).is_some_and(|m| m.is_dir()) {
            continue;
        }
        let Ok(files) = fs::read_dir(dir.path()) else {
            continue;
        };
        let mut removed = false;
        for file in files.flatten() {
            let Some(meta) = plain_file_or_dir(&file.path()) else {
                continue;
            };
            if meta.is_file()
                && meta
                    .modified()
                    .ok()
                    .and_then(|t| t.elapsed().ok())
                    .is_some_and(|age| age >= WEEK)
            {
                removed |= fs::remove_file(file.path()).is_ok();
            }
        }
        // A newly created empty directory may still be waiting for its first file.
        if dir
            .metadata()
            .and_then(|m| m.modified())
            .ok()
            .and_then(|t| t.elapsed().ok())
            .is_some_and(|age| age >= WEEK)
            || removed
        {
            let _ = fs::remove_dir(dir.path());
        }
    }
}

pub(crate) async fn clean_periodically(received: ReceivedFiles) {
    let root = std::env::temp_dir().join("LAN Mesh");
    loop {
        let active = received
            .lock()
            .await
            .values()
            .map(|file| file.cache_id)
            .collect();
        let root = root.clone();
        let _ = tokio::task::spawn_blocking(move || {
            if plain_file_or_dir(&root).is_some_and(|m| m.is_dir()) {
                sweep(&root, &active);
                sweep(&root.join("pasted"), &HashSet::new());
            }
        })
        .await;
        tokio::time::sleep(Duration::from_secs(3600)).await;
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn serves_only_requested_bytes_and_renders_markup_as_text() {
        let path = std::env::temp_dir().join(format!("{}.html", Uuid::new_v4()));
        fs::write(&path, b"<b>hi</b>").unwrap();
        let request = Request::builder()
            .header("Range", "bytes=3-4")
            .body(Vec::new())
            .unwrap();
        let part = response(Some(path.clone()), request).await;
        assert_eq!(part.status(), 206);
        assert_eq!(part.headers()["Content-Type"], "text/plain");
        assert_eq!(part.headers()["Content-Range"], "bytes 3-4/9");
        assert_eq!(part.body(), b"hi");
        assert_eq!(byte_range("bytes=0-", 4 * BLOCK), Some((0, BLOCK - 1)));
        assert_eq!(byte_range("bytes=-2", 9), Some((7, 8)));
        assert_eq!(byte_range("bytes=9-", 9), None);
        assert_eq!(byte_range("bytes=0-", 0), None);
        fs::remove_file(&path).unwrap();
        assert_eq!(
            response(Some(path), Request::new(vec![])).await.status(),
            404
        );
    }

    #[test]
    fn cleans_only_expired_managed_files_and_preserves_pending_transfers() {
        let root = std::env::temp_dir().join(format!("mesh-sweep-test-{}", Uuid::new_v4()));
        let finished = Uuid::new_v4();
        let receiving = Uuid::new_v4();
        let old = std::time::SystemTime::now() - WEEK - Duration::from_secs(60);
        for name in [
            finished.to_string(),
            receiving.to_string(),
            "unmanaged".into(),
        ] {
            let dir = root.join(name);
            fs::create_dir_all(&dir).unwrap();
            fs::File::create(dir.join("old"))
                .unwrap()
                .set_modified(old)
                .unwrap();
            fs::write(dir.join("new"), b"keep").unwrap();
        }
        sweep(&root, &HashSet::from([receiving]));
        assert!(!root.join(finished.to_string()).join("old").exists());
        assert!(root.join(finished.to_string()).join("new").exists());
        assert!(root.join(receiving.to_string()).join("old").exists());
        assert!(root.join("unmanaged/old").exists());
        fs::remove_dir_all(root).unwrap();
    }
}
