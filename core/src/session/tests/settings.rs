use super::*;

#[tokio::test]
async fn signed_settings_survive_owner_disconnect_and_sync_via_second_relay() {
    let (group, key) = crate::OwnerKey::generate().unwrap();
    let owner = Session::new(DeviceId::new(), group, DeviceRole::Relay);
    let relay = Session::new(DeviceId::new(), group, DeviceRole::Relay);
    let leaf = Session::leaf(DeviceId::new(), group);
    let root = tempfile::tempdir().unwrap();
    owner
        .load_settings(&root.path().join("owner"), Some(key))
        .unwrap();
    relay
        .load_settings(&root.path().join("relay"), None)
        .unwrap();
    let addr = relay.listen("127.0.0.1:0".parse().unwrap()).await.unwrap();
    owner.connect(addr, None).await.unwrap();
    let image = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+a8F8AAAAASUVORK5CYII=";
    owner
        .update_group_settings(2, Some(image.into()))
        .await
        .unwrap();
    async fn wait_settings(session: &Session) {
        tokio::time::timeout(Duration::from_secs(8), async {
            while !session.group_settings().is_some_and(|s| s.max_relays == 2) {
                tokio::time::sleep(Duration::from_millis(10)).await;
            }
        })
        .await
        .unwrap();
    }
    wait_settings(&relay).await;
    owner.destroy().await;
    leaf.connect(addr, None).await.unwrap();
    wait_settings(&leaf).await;
    assert_eq!(
        leaf.group_settings().unwrap().avatar.as_deref(),
        Some(image)
    );
    assert!(relay.update_group_settings(4, None).await.is_err());
    leaf.destroy().await;
    relay.destroy().await;
}

#[tokio::test]
async fn relay_limit_counts_only_forwarders_and_applies_to_existing_routes() {
    let (group, key) = crate::OwnerKey::generate().unwrap();
    let a = Session::with_config(DeviceId::new(), group, DeviceRole::Relay, fast_config());
    let b = Session::with_config(DeviceId::new(), group, DeviceRole::Relay, fast_config());
    let x = Session::leaf(DeviceId::new(), group);
    let y = Session::leaf(DeviceId::new(), group);
    let dir = tempfile::tempdir().unwrap();
    a.load_settings(dir.path(), Some(key)).unwrap();
    let addr = a.listen("127.0.0.1:0".parse().unwrap()).await.unwrap();
    b.connect(addr, None).await.unwrap();
    x.connect(addr, None).await.unwrap();
    y.connect(
        b.listen("127.0.0.1:0".parse().unwrap()).await.unwrap(),
        None,
    )
    .await
    .unwrap();
    a.update_group_settings(2, None).await.unwrap();
    wait_until(async || y.group_settings().is_some_and(|s| s.max_relays == 2)).await;
    let mut at_y = y.subscribe();
    let id = x.send_group_message("两台").await.unwrap();
    recv_matching(&mut at_y, |event| matches!(event, SessionEvent::MessageReceived {message: Message::Text {header, ..}, ..} if header.message_id == id && header.hop_count == 2)).await;
    let id = x.send_direct_message(y.device_id(), "私聊").await.unwrap();
    recv_matching(&mut at_y, |event| matches!(event, SessionEvent::MessageReceived {message: Message::Text {header, ..}, ..} if header.message_id == id && header.hop_count == 2)).await;
    a.update_group_settings(1, None).await.unwrap();
    wait_until(async || y.group_settings().is_some_and(|s| s.max_relays == 1)).await;
    let mut at_b = b.subscribe();
    let id = x.send_group_message("一台").await.unwrap();
    recv_matching(&mut at_b, |event| matches!(event, SessionEvent::MessageReceived {message: Message::Text {header, ..}, ..} if header.message_id == id && header.hop_count == 1)).await;
    assert!(time::timeout(Duration::from_millis(150), async {
        loop { if matches!(at_y.recv().await.unwrap(), SessionEvent::MessageReceived {message: Message::Text {header, ..}, ..} if header.message_id == id) {return;} }
    }).await.is_err());
    for session in [x, y, a, b] {
        session.destroy().await;
    }
}

#[tokio::test]
async fn avatars_follow_device_identity_and_replay_clears_after_reconnect() {
    use crate::Avatar;
    let group = GroupId::new();
    let relay = Session::new(DeviceId::new(), group, DeviceRole::Relay);
    let dir = tempfile::tempdir().unwrap();
    relay.load_settings(dir.path(), None).unwrap();
    let addr = relay.listen("127.0.0.1:0".parse().unwrap()).await.unwrap();
    let a = Session::leaf(DeviceId::new(), group);
    let b = Session::leaf(DeviceId::new(), group);
    let first = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+a8F8AAAAASUVORK5CYII=".to_string();
    let second = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAAAAAA6fptVAAAACklEQVR4nGNgAAAAAgABSK+kcQAAAABJRU5ErkJggg==".to_string();
    for (session, image) in [(&a, &first), (&b, &second)] {
        session.connect(addr, None).await.unwrap();
        session
            .announce_nickname(Some("同名".into()))
            .await
            .unwrap();
        session
            .announce_avatar(&Avatar {
                revision: 1,
                image: Some(image.clone()),
            })
            .await
            .unwrap();
    }
    let observer = Session::leaf(DeviceId::new(), group);
    observer.connect(addr, None).await.unwrap();
    async fn has(s: &Session, id: DeviceId, image: Option<&str>) -> bool {
        s.members().await.iter().any(|m| {
            m.device_id == id
                && m.avatar.as_deref() == image
                && m.nickname.as_deref() == Some("同名")
        })
    }
    wait_until(async || {
        has(&observer, a.device_id(), Some(&first)).await
            && has(&observer, b.device_id(), Some(&second)).await
    })
    .await;
    observer.destroy().await;
    a.announce_avatar(&Avatar {
        revision: 2,
        image: None,
    })
    .await
    .unwrap();
    wait_until(async || has(&relay, a.device_id(), None).await).await;
    let observer = Session::leaf(DeviceId::new(), group);
    observer.connect(addr, None).await.unwrap();
    wait_until(async || {
        has(&observer, a.device_id(), None).await
            && has(&observer, b.device_id(), Some(&second)).await
    })
    .await;
    for s in [a, b, relay, observer] {
        s.destroy().await;
    }
}
