use crate::{DeviceId, GroupId, decode_file_chunk_data};
use serde::{Deserialize, Serialize};
use std::{
    collections::HashMap,
    io,
    path::{Path, PathBuf},
};

/// Base64-encoded PNG thumbnails. A clear is versioned just like a picture.
#[derive(Clone, Debug, Eq, PartialEq, Serialize, Deserialize)]
pub struct Avatar {
    pub revision: u64,
    pub image: Option<String>,
}

pub fn valid_avatar(image: &str) -> bool {
    if image.len() > 65536 {
        return false;
    }
    let Ok(data) = decode_file_chunk_data(image) else {
        return false;
    };
    data.len() >= 33
        && data.starts_with(b"\x89PNG\r\n\x1a\n")
        && &data[12..16] == b"IHDR"
        && [16, 20].into_iter().all(|i| {
            let size = u32::from_be_bytes(data[i..i + 4].try_into().unwrap());
            (1..=96).contains(&size)
        })
}

#[derive(Default)]
pub(crate) struct Avatars {
    path: Option<PathBuf>,
    pub(crate) entries: HashMap<DeviceId, Avatar>,
}

impl Avatars {
    pub(crate) fn open(directory: &Path, group: GroupId) -> io::Result<Self> {
        let path = directory.join(format!("{}.avatars.json", group.0));
        let entries = match std::fs::read(&path) {
            Ok(data) => serde_json::from_slice(&data)?,
            Err(e) if e.kind() == io::ErrorKind::NotFound => HashMap::new(),
            Err(e) => return Err(e),
        };
        Ok(Self {
            path: Some(path),
            entries,
        })
    }
    pub(crate) fn apply(&mut self, device: DeviceId, value: &Avatar) -> io::Result<bool> {
        if self
            .entries
            .get(&device)
            .is_some_and(|a| a.revision >= value.revision)
        {
            return Ok(false);
        }
        if value
            .image
            .as_deref()
            .is_some_and(|data| !valid_avatar(data))
        {
            return Err(io::Error::other("无效的 PNG 头像"));
        }
        let mut next = self.entries.clone();
        next.insert(device, value.clone());
        if let Some(path) = &self.path {
            let dir = path.parent().unwrap();
            std::fs::create_dir_all(dir)?;
            let mut file = tempfile::NamedTempFile::new_in(dir)?;
            serde_json::to_writer(&mut file, &next)?;
            file.persist(path)?;
        }
        self.entries = next;
        Ok(true)
    }
}
