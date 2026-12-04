use super::*;

#[tokio::test]
async fn an_empty_group_cannot_report_a_successful_send() {
    let relay = Session::new(DeviceId::new(), GroupId::new(), DeviceRole::Relay);
    assert!(matches!(
        relay.send_group_message("hello").await,
        Err(NetworkError::NoConnectedPeers)
    ));
    assert!(matches!(
        relay.send_direct_message(DeviceId::new(), "hello").await,
        Err(NetworkError::NoConnectedPeers)
    ));
    relay.destroy().await;
}

#[tokio::test]
async fn first_direct_message_survives_route_discovery() {
    let group = GroupId::new();
    let relay = Session::new(DeviceId::new(), group, DeviceRole::Relay);
    let addr = relay.listen("127.0.0.1:0".parse().unwrap()).await.unwrap();
    let sender = Session::leaf(DeviceId::new(), group);
    let recipient = Session::leaf(DeviceId::new(), group);
    sender.connect(addr, None).await.unwrap();
    recipient.connect(addr, None).await.unwrap();
    wait_until(async || {
        relay
            .routes()
            .await
            .iter()
            .any(|r| r.target_device_id == recipient.device_id())
    })
    .await;
    wait_until(async || {
        sender
            .members()
            .await
            .iter()
            .any(|m| m.device_id == recipient.device_id() && m.online)
    })
    .await;
    let mut received = recipient.subscribe();
    sender
        .inner
        .routes
        .lock()
        .await
        .remove(&recipient.device_id());
    let id = sender
        .send_direct_message(recipient.device_id(), "first message")
        .await
        .unwrap();
    recv_matching(&mut received, |event| matches!(event,
        SessionEvent::MessageReceived { message: Message::RouteDiscoveryRequest { payload, .. }, .. }
            if payload.target_device_id == recipient.device_id()
    )).await;
    recv_matching(&mut received, |event| {
        matches!(event,
            SessionEvent::MessageReceived { message: Message::Text { header, payload }, .. }
                if header.message_id == id && payload.content == "first message"
        )
    })
    .await;

    // A private attachment uses the same routing API as the desktop sender.
    sender
        .inner
        .routes
        .lock()
        .await
        .remove(&recipient.device_id());
    let file_id = FileId::new();
    let path = std::env::temp_dir().join(format!("lan-mesh-{}.bin", file_id.0));
    let original = b"private attachment";
    tokio::fs::write(&path, original).await.unwrap();
    let target = MessageTarget::Device {
        device_id: recipient.device_id(),
    };
    let mut reader =
        FileChunkReader::open(&path, file_id, group, sender.device_id(), target.clone(), 8)
            .await
            .unwrap();
    let chunk = reader.next_message().await.unwrap().unwrap();
    sender.route_message(chunk).await.unwrap();
    recv_matching(&mut received, |event| {
        matches!(event, SessionEvent::MessageReceived { message: Message::FileChunk { header, payload }, .. }
            if header.target == target && payload.file_id == file_id && payload.data == original)
    })
    .await;
    drop(reader);
    tokio::fs::remove_file(path).await.unwrap();

    let absent = DeviceId::new();
    assert!(
        matches!(sender.send_direct_message(absent, "not delivered").await,
        Err(NetworkError::RouteUnavailable(id)) if id == absent)
    );
    sender.destroy().await;
    recipient.destroy().await;
    relay.destroy().await;
}
