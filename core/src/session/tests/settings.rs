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
    owner.update_group_settings(2, None).await.unwrap();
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
