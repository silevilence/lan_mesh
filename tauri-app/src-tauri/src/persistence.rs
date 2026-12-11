use lan_mesh_core::{DeviceId, DeviceRole, GroupId};
use serde::{Deserialize, Serialize};
use std::{path::PathBuf, sync::Arc};
use tokio::sync::Mutex;

/// A user-owned group entry.  Network objects are deliberately not persisted:
/// a fresh `Session` is created whenever the application restores this record.
#[derive(Clone, Debug, Deserialize, Serialize)]
pub(crate) struct PersistedGroup {
    #[serde(skip)]
    pub(crate) initial_limit: Option<u8>,
    #[serde(default)]
    pub(crate) relay_disabled: bool,
    #[serde(skip)]
    pub(crate) globally_disabled: bool,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub(crate) owner_key: Option<lan_mesh_core::OwnerKey>,
    pub(crate) device_id: DeviceId,
    pub(crate) group_id: GroupId,
    pub(crate) group_name: String,
    pub(crate) role: DeviceRole,
    pub(crate) bind_addr: Option<String>,
    pub(crate) relay_addr: Option<String>,
    pub(crate) local_ip: Option<String>,
    pub(crate) status: GroupAvailability,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub(crate) last_error: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub(crate) last_error_at_ms: Option<u64>,
}

impl PersistedGroup {
    pub(crate) fn effective_role(&self) -> DeviceRole {
        if self.relay_disabled || self.globally_disabled {
            DeviceRole::Leaf
        } else {
            DeviceRole::Relay
        }
    }
}

#[derive(Clone, Copy, Debug, Default, Deserialize, Serialize, Eq, PartialEq)]
#[serde(rename_all = "snake_case")]
pub(crate) enum GroupAvailability {
    Connected,
    #[default]
    Unreachable,
}

#[derive(Clone, Default, Deserialize, Serialize)]
struct PersistedGroupsFile {
    #[serde(default)]
    avatar: Option<lan_mesh_core::Avatar>,
    #[serde(default)]
    relay_disabled: bool,
    #[serde(default)]
    groups: Vec<PersistedGroup>,
}

#[derive(Clone)]
pub(crate) struct GroupStore {
    inner: Arc<GroupStoreInner>,
}

struct GroupStoreInner {
    path: PathBuf,
    file: Mutex<PersistedGroupsFile>,
}

impl GroupStore {
    pub(crate) fn load(path: PathBuf) -> Self {
        let groups = std::fs::read(&path)
            .ok()
            .and_then(|bytes| serde_json::from_slice::<PersistedGroupsFile>(&bytes).ok())
            .unwrap_or_default();
        Self {
            inner: Arc::new(GroupStoreInner {
                path,
                file: Mutex::new(groups),
            }),
        }
    }

    pub(crate) fn settings_directory(&self) -> PathBuf {
        self.inner.path.with_file_name("group-settings")
    }

    pub(crate) async fn list(&self) -> Vec<PersistedGroup> {
        let file = self.inner.file.lock().await;
        file.groups
            .iter()
            .cloned()
            .map(|mut group| {
                group.globally_disabled = file.relay_disabled;
                group
            })
            .collect()
    }

    pub(crate) async fn find(&self, group_id: GroupId) -> Option<PersistedGroup> {
        self.list()
            .await
            .into_iter()
            .find(|g| g.group_id == group_id)
    }

    pub(crate) async fn globally_disabled(&self) -> bool {
        self.inner.file.lock().await.relay_disabled
    }

    pub(crate) async fn avatar(&self) -> Option<lan_mesh_core::Avatar> {
        self.inner.file.lock().await.avatar.clone()
    }

    pub(crate) async fn set_avatar(
        &self,
        image: Option<String>,
    ) -> Result<lan_mesh_core::Avatar, String> {
        if image
            .as_deref()
            .is_some_and(|v| !lan_mesh_core::valid_avatar(v))
        {
            return Err("无效的头像缩图".into());
        }
        let mut file = self.inner.file.lock().await;
        let mut next = file.clone();
        let revision = lan_mesh_core::now_timestamp_ms()
            .max(file.avatar.as_ref().map_or(1, |a| a.revision + 1));
        let avatar = lan_mesh_core::Avatar { revision, image };
        next.avatar = Some(avatar.clone());
        self.write(&next).await?;
        *file = next;
        Ok(avatar)
    }

    pub(crate) async fn set_global(&self, disabled: bool) -> Result<(), String> {
        let mut file = self.inner.file.lock().await;
        let mut updated = file.clone();
        updated.relay_disabled = disabled;
        self.write(&updated).await?;
        *file = updated;
        Ok(())
    }

    pub(crate) async fn upsert(&self, group: PersistedGroup) -> Result<(), String> {
        let mut groups = self.inner.file.lock().await;
        let mut updated = groups.clone();
        if let Some(existing) = updated
            .groups
            .iter_mut()
            .find(|item| item.group_id == group.group_id)
        {
            *existing = group;
        } else {
            updated.groups.push(group);
        }
        self.write(&updated).await?;
        *groups = updated;
        Ok(())
    }

    pub(crate) async fn set_status(
        &self,
        group_id: GroupId,
        status: GroupAvailability,
        last_error: Option<String>,
    ) -> Result<(), String> {
        let mut groups = self.inner.file.lock().await;
        let mut updated = groups.clone();
        let group = updated
            .groups
            .iter_mut()
            .find(|group| group.group_id == group_id)
            .ok_or_else(|| "saved group not found".to_string())?;
        group.status = status;
        group.last_error_at_ms = last_error
            .as_ref()
            .map(|_| lan_mesh_core::now_timestamp_ms());
        group.last_error = last_error;
        self.write(&updated).await?;
        *groups = updated;
        Ok(())
    }

    pub(crate) async fn remove(&self, group_id: GroupId) -> Result<(), String> {
        let mut groups = self.inner.file.lock().await;
        let mut updated = groups.clone();
        updated.groups.retain(|group| group.group_id != group_id);
        self.write(&updated).await?;
        *groups = updated;
        Ok(())
    }

    async fn write(&self, file: &PersistedGroupsFile) -> Result<(), String> {
        let parent = self
            .inner
            .path
            .parent()
            .ok_or_else(|| "groups.json has no parent directory".to_string())?;
        tokio::fs::create_dir_all(parent)
            .await
            .map_err(|err| format!("failed to create group storage directory: {err}"))?;
        let contents = serde_json::to_vec_pretty(file)
            .map_err(|err| format!("failed to serialize groups: {err}"))?;
        use std::io::Write;
        let mut file = tempfile::NamedTempFile::new_in(parent).map_err(|err| err.to_string())?;
        file.write_all(&contents).map_err(|err| err.to_string())?;
        file.as_file().sync_all().map_err(|err| err.to_string())?;
        file.persist(&self.inner.path)
            .map_err(|err| format!("failed to save groups.json: {err}"))?;
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn group_store_round_trips_saved_group() {
        let directory =
            std::env::temp_dir().join(format!("lan-mesh-store-{}", uuid::Uuid::new_v4()));
        let path = directory.join("groups.json");
        let store = GroupStore::load(path.clone());
        let group = PersistedGroup {
            initial_limit: None,
            relay_disabled: false,
            globally_disabled: false,
            owner_key: None,
            device_id: DeviceId::new(),
            group_id: GroupId::new(),
            group_name: "测试群组".into(),
            role: DeviceRole::Leaf,
            bind_addr: None,
            relay_addr: Some("127.0.0.1:9000".into()),
            local_ip: None,
            status: GroupAvailability::Unreachable,
            last_error: Some("unreachable".into()),
            last_error_at_ms: None,
        };
        store.upsert(group.clone()).await.unwrap();

        let reloaded = GroupStore::load(path.clone());
        assert_eq!(reloaded.list().await.len(), 1);
        let legacy = reloaded.find(group.group_id).await.unwrap();
        assert_eq!(legacy.group_name, "测试群组");
        assert_eq!(legacy.last_error_at_ms, None);

        reloaded
            .set_status(
                group.group_id,
                GroupAvailability::Unreachable,
                Some("offline".into()),
            )
            .await
            .unwrap();
        let failure = GroupStore::load(path).find(group.group_id).await.unwrap();
        assert!(failure.last_error_at_ms.is_some());
        reloaded
            .set_status(group.group_id, GroupAvailability::Connected, None)
            .await
            .unwrap();
        assert!(
            reloaded
                .find(group.group_id)
                .await
                .unwrap()
                .last_error_at_ms
                .is_none()
        );

        let _ = tokio::fs::remove_dir_all(directory).await;
    }
}
