use crate::{DeviceId, GroupId};
use ring::{
    rand::SystemRandom,
    signature::{self, Ed25519KeyPair, KeyPair},
};
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use std::{
    io,
    path::{Path, PathBuf},
};

#[derive(Clone, Debug, Serialize, Deserialize, PartialEq, Eq)]
pub struct GroupSettings {
    pub owner: DeviceId,
    pub revision: u64,
    pub max_relays: u8,
    pub avatar: Option<String>,
}

#[derive(Clone, Debug, Serialize, Deserialize, PartialEq, Eq)]
pub struct SignedGroupSettings {
    pub settings: GroupSettings,
    public_key: Vec<u8>,
    signature: Vec<u8>,
}

fn group_for(key: &[u8]) -> GroupId {
    let digest = Sha256::digest(key);
    GroupId(uuid::Builder::from_custom_bytes(digest[..16].try_into().unwrap()).into_uuid())
}

fn signed_bytes(group: GroupId, settings: &GroupSettings) -> Vec<u8> {
    serde_json::to_vec(&("lan-mesh/group-settings/v1", group, settings)).unwrap()
}

impl SignedGroupSettings {
    fn valid(&self, group: GroupId) -> bool {
        self.settings.revision > 0
            && self
                .settings
                .avatar
                .as_deref()
                .is_none_or(crate::valid_avatar)
            && group_for(&self.public_key) == group
            && signature::UnparsedPublicKey::new(&signature::ED25519, &self.public_key)
                .verify(&signed_bytes(group, &self.settings), &self.signature)
                .is_ok()
    }
}

#[derive(Clone, Serialize, Deserialize)]
#[serde(transparent)]
pub struct OwnerKey(Vec<u8>);

impl std::fmt::Debug for OwnerKey {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str("OwnerKey")
    }
}

impl OwnerKey {
    pub fn generate() -> io::Result<(GroupId, Self)> {
        let key = Self(
            Ed25519KeyPair::generate_pkcs8(&SystemRandom::new())
                .map_err(io::Error::other)?
                .as_ref()
                .to_vec(),
        );
        Ok((group_for(key.pair()?.public_key().as_ref()), key))
    }
    fn pair(&self) -> io::Result<Ed25519KeyPair> {
        Ed25519KeyPair::from_pkcs8(&self.0).map_err(io::Error::other)
    }
}

#[derive(Default)]
pub(crate) struct SettingsStore {
    path: Option<PathBuf>,
    owner: Option<OwnerKey>,
    pub(crate) current: Option<SignedGroupSettings>,
}

impl SettingsStore {
    pub(crate) fn open(
        dir: &Path,
        group: GroupId,
        device: DeviceId,
        owner: Option<OwnerKey>,
    ) -> io::Result<Self> {
        let path = dir.join(format!("{}.json", group.0));
        let current = read_signed(&path, group)?;
        let mut store = Self {
            current,
            path: Some(path),
            owner,
        };
        if store.owner.is_some() && store.current.is_none() {
            store.update(group, device, 8, None)?;
        }
        Ok(store)
    }

    pub(crate) fn update(
        &mut self,
        group: GroupId,
        device: DeviceId,
        max_relays: u8,
        avatar: Option<String>,
    ) -> io::Result<()> {
        let key = self
            .owner
            .as_ref()
            .ok_or_else(|| io::Error::other("仅建群人可以修改群设置"))?
            .pair()?;
        let revision = self.current.as_ref().map_or(1, |s| s.settings.revision + 1);
        let settings = GroupSettings {
            owner: device,
            revision,
            max_relays,
            avatar,
        };
        let signature = key.sign(&signed_bytes(group, &settings)).as_ref().to_vec();
        let signed = SignedGroupSettings {
            public_key: key.public_key().as_ref().to_vec(),
            settings,
            signature,
        };
        if !self.accept(group, signed)? {
            return Err(io::Error::other("建群密钥不匹配"));
        }
        Ok(())
    }

    pub(crate) fn accept(
        &mut self,
        group: GroupId,
        value: SignedGroupSettings,
    ) -> io::Result<bool> {
        if self
            .current
            .as_ref()
            .is_some_and(|s| s.settings.revision >= value.settings.revision)
            || !value.valid(group)
        {
            return Ok(false);
        }
        if let Some(path) = &self.path {
            let dir = path.parent().unwrap();
            std::fs::create_dir_all(dir)?;
            let mut file = tempfile::NamedTempFile::new_in(dir)?;
            serde_json::to_writer(&mut file, &value)?;
            file.persist(path)?;
        }
        self.current = Some(value);
        Ok(true)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn owner_settings_verify_and_survive_restart() {
        let (group, key) = OwnerKey::generate().unwrap();
        let device = DeviceId::new();
        let dir = tempfile::tempdir().unwrap();
        let mut owner = SettingsStore::open(dir.path(), group, device, Some(key.clone())).unwrap();
        let old = owner.current.clone().unwrap();
        owner.update(group, device, 2, None).unwrap();
        let copy = owner.current.clone().unwrap();
        let mut member = SettingsStore::default();
        let mut forged = copy.clone();
        forged.settings.max_relays = 5;
        assert!(!member.accept(group, forged).unwrap());
        assert!(!member.accept(GroupId::new(), copy.clone()).unwrap());
        assert!(member.accept(group, copy.clone()).unwrap());
        assert!(!member.accept(group, old).unwrap());
        assert!(member.update(group, DeviceId::new(), 4, None).is_err());
        let mut restored = SettingsStore::open(dir.path(), group, device, Some(key)).unwrap();
        assert_eq!(restored.current, Some(copy));
        restored.update(group, device, 3, None).unwrap();
    }
}

fn read_signed(path: &Path, group: GroupId) -> io::Result<Option<SignedGroupSettings>> {
    Ok(match std::fs::read(path) {
        Ok(bytes) => {
            let value: SignedGroupSettings = serde_json::from_slice(&bytes)?;
            if !value.valid(group) {
                return Err(io::Error::other("群设置签名无效"));
            }
            Some(value)
        }
        Err(e) if e.kind() == io::ErrorKind::NotFound => None,
        Err(e) => return Err(e),
    })
}

impl GroupSettings {
    pub fn update_cached(
        directory: &Path,
        group: GroupId,
        device: DeviceId,
        owner: OwnerKey,
        max_relays: u8,
        avatar: Option<String>,
    ) -> io::Result<()> {
        SettingsStore::open(directory, group, device, Some(owner))?
            .update(group, device, max_relays, avatar)
    }

    pub fn cached(directory: &Path, group: GroupId) -> io::Result<Option<Self>> {
        Ok(read_signed(&directory.join(format!("{}.json", group.0)), group)?.map(|s| s.settings))
    }
}
