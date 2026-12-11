use super::*;

impl Session {
    pub fn load_settings(
        &self,
        directory: &std::path::Path,
        owner: Option<crate::OwnerKey>,
    ) -> io::Result<()> {
        let avatars = crate::avatar::Avatars::open(directory, self.inner.group_id)?;
        *self.inner.avatars.lock().unwrap() = avatars;
        *self.inner.settings.lock().unwrap() = crate::settings::SettingsStore::open(
            directory,
            self.inner.group_id,
            self.device_id(),
            owner,
        )?;
        Ok(())
    }

    pub fn group_settings(&self) -> Option<crate::GroupSettings> {
        self.inner
            .settings
            .lock()
            .unwrap()
            .current
            .as_ref()
            .map(|s| s.settings.clone())
    }

    pub async fn update_group_settings(
        &self,
        max_relays: u8,
        avatar: Option<String>,
    ) -> Result<(), NetworkError> {
        self.inner.settings.lock().unwrap().update(
            self.inner.group_id,
            self.device_id(),
            max_relays,
            avatar,
        )?;
        self.inner
            .broadcast_message(settings_message(&self.inner))
            .await
    }

    pub fn member_changed_message(&self, device_id: DeviceId, change: MemberChange) -> Message {
        member_changed_message(&self.inner, device_id, change, None)
    }

    pub async fn announce_member_change(
        &self,
        device_id: DeviceId,
        change: MemberChange,
    ) -> Result<(), NetworkError> {
        self.inner
            .apply_member_change(device_id, change, None)
            .await;
        self.inner
            .broadcast_message(member_changed_message(&self.inner, device_id, change, None))
            .await
    }

    pub async fn announce_nickname(&self, nickname: Option<String>) -> Result<(), NetworkError> {
        self.inner
            .apply_member_change(
                self.inner.device_id,
                MemberChange::Online,
                Some(nickname.clone()),
            )
            .await;
        self.inner
            .broadcast_message(member_changed_message(
                &self.inner,
                self.inner.device_id,
                MemberChange::Online,
                Some(nickname),
            ))
            .await
    }

    pub async fn announce_avatar(&self, avatar: &crate::Avatar) -> Result<(), NetworkError> {
        if self
            .inner
            .avatars
            .lock()
            .unwrap()
            .apply(self.device_id(), avatar)?
        {
            let message =
                member_changed_message(&self.inner, self.device_id(), MemberChange::Online, None);
            self.inner.broadcast_message(message).await?;
        }
        Ok(())
    }

    pub async fn members(&self) -> Vec<MemberSnapshot> {
        let members = self.inner.members.lock().await;
        members
            .iter()
            .map(|(device_id, member)| MemberSnapshot {
                avatar: self
                    .inner
                    .avatars
                    .lock()
                    .unwrap()
                    .entries
                    .get(device_id)
                    .and_then(|a| a.image.clone()),
                device_id: *device_id,
                online: member.online,
                nickname: member.nickname.clone(),
                last_seen_elapsed: member.last_seen.elapsed(),
            })
            .collect()
    }
}

pub(super) fn settings_message(session: &SessionInner) -> Message {
    let mut message = heartbeat_message(session);
    if let Message::Heartbeat { payload, .. } = &mut message {
        payload.settings = session.settings.lock().unwrap().current.clone();
    }
    message
}

pub(super) fn heartbeat_message(session: &SessionInner) -> Message {
    let timestamp_ms = now_timestamp_ms();
    Message::Heartbeat {
        header: MessageHeader {
            message_id: MessageId::new(),
            group_id: session.group_id,
            source_device_id: session.device_id,
            target: MessageTarget::Broadcast,
            ttl: 1,
            hop_count: 0,
            timestamp_ms,
        },
        payload: HeartbeatPayload {
            listen_port: std::num::NonZeroU16::new(
                session
                    .listen_port
                    .load(std::sync::atomic::Ordering::Relaxed),
            )
            .map(|port| port.get()),
            settings: None,
            settings_revision: session
                .settings
                .lock()
                .unwrap()
                .current
                .as_ref()
                .map_or(0, |s| s.settings.revision),
            device_id: session.device_id,
            timestamp_ms,
        },
    }
}

pub(super) fn member_changed_message(
    session: &SessionInner,
    device_id: DeviceId,
    change: MemberChange,
    nickname_update: Option<Option<String>>,
) -> Message {
    Message::MemberChanged {
        header: MessageHeader {
            message_id: MessageId::new(),
            group_id: session.group_id,
            source_device_id: session.device_id,
            target: MessageTarget::Broadcast,
            ttl: 8,
            hop_count: 0,
            timestamp_ms: now_timestamp_ms(),
        },
        payload: MemberChangedPayload {
            avatar: session
                .avatars
                .lock()
                .unwrap()
                .entries
                .get(&device_id)
                .cloned(),
            device_id,
            change,
            nickname: nickname_update.clone().flatten(),
            nickname_updated: nickname_update.is_some(),
        },
    }
}
