use super::*;
use lan_mesh::{
    HeartbeatPayload, MessageHeader, MessageId, now_timestamp_ms, read_message_frame,
    write_message_frame,
};
use tokio::{
    net::TcpListener,
    time::{Duration, timeout},
};

#[tokio::test]
async fn leaf_joins_announced_group_and_sends_to_its_only_relay() {
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let address = listener.local_addr().unwrap();
    let group = GroupId::new();
    let relay = DeviceId::new();
    let local = DeviceId::new();
    let peer = DeviceId::new();
    let (tx, mut events) = tokio::sync::mpsc::unbounded_channel();
    let client = Client::open(
        OpenGroup {
            group_id: group,
            device_id: local,
            settings_dir: None,
            avatar: None,
            cache: std::env::temp_dir(),
            nickname: "Android".into(),
        },
        Arc::new(move |v| {
            tx.send(v)?;
            Ok(())
        }),
    )
    .await
    .unwrap();
    timeout(Duration::from_secs(5), async {
        let connect = tokio::spawn({
            let session = client.session.clone();
            async move { session.connect_leaf_once(address).await }
        });
        let (mut socket, _) = listener.accept().await.unwrap();
        let timestamp_ms = now_timestamp_ms();
        let heartbeat = Message::Heartbeat {
            header: MessageHeader {
                message_id: MessageId::new(),
                group_id: group,
                source_device_id: relay,
                target: MessageTarget::Broadcast,
                ttl: 1,
                hop_count: 0,
                timestamp_ms,
            },
            payload: HeartbeatPayload {
                listen_port: None,
                settings: None,
                settings_revision: 0,
                device_id: relay,
                timestamp_ms,
            },
        };
        write_message_frame(&mut socket, &heartbeat).await.unwrap();
        connect.await.unwrap().unwrap();
        while events.recv().await.unwrap()["type"] != "connection" {}
        client.send_text(Some(peer), "hello".into()).await.unwrap();
        loop {
            if let Message::Text { header, payload } =
                read_message_frame(&mut socket).await.unwrap()
            {
                assert_eq!(header.target, MessageTarget::Device { device_id: peer });
                assert_eq!(header.group_id, group);
                assert_eq!(payload.content, "hello");
                break;
            }
        }
        check_upload_cancellation(&client, &mut socket, peer).await;
        client.close().await;
    })
    .await
    .unwrap();
}

async fn check_upload_cancellation(
    client: &Client,
    socket: &mut tokio::net::TcpStream,
    peer: DeviceId,
) {
    let cache = tempfile::tempdir().unwrap();
    let path = cache.path().join("picked");
    tokio::fs::write(&path, vec![0u8; lan_mesh::FILE_CHUNK_SIZE * 3])
        .await
        .unwrap();
    let staging = FileId::new();
    assert!(client.uploads.stop(staging));
    assert!(
        client
            .send_file(Some(peer), path.clone(), "staged.bin".into(), staging)
            .await
            .is_err()
    );
    assert!(path.exists());

    let interrupted = FileId::new();
    let uploads = client.uploads.clone();
    let stop_after_progress: EventSink = Arc::new(move |_| {
        assert!(uploads.stop(interrupted));
        Ok(())
    });
    assert!(
        client
            .uploads
            .send(
                &client.session,
                &stop_after_progress,
                Some(peer),
                &path,
                "partial.bin".into(),
                interrupted
            )
            .await
            .is_err()
    );
    client
        .uploads
        .resend(
            &client.session,
            peer,
            lan_mesh::FileResumeRequestPayload {
                file_id: interrupted,
                missing_chunks: vec![1],
            },
        )
        .await
        .unwrap();

    let other = FileId::new();
    tokio::fs::write(&path, b"other file").await.unwrap();
    client
        .send_file(Some(peer), path, "other.txt".into(), other)
        .await
        .unwrap();
    assert!(!client.uploads.stop(other));
    let mut chunks = vec![];
    loop {
        if let Message::FileChunk { payload, .. } = read_message_frame(socket).await.unwrap() {
            if payload.file_id == other {
                break;
            }
            chunks.push((payload.file_id, payload.chunk_index));
        }
    }
    assert_eq!(chunks, vec![(interrupted, 0)]);
    let offline = Session::leaf(DeviceId::new(), GroupId::new());
    let failed = FileId::new();
    let source = cache.path().join("offline");
    tokio::fs::write(&source, b"offline file").await.unwrap();
    assert!(
        client
            .uploads
            .send(
                &offline,
                &client.emit,
                Some(peer),
                &source,
                "offline.bin".into(),
                failed
            )
            .await
            .is_err()
    );
    assert!(client.uploads.stop(failed));
    client
        .uploads
        .resend(
            &offline,
            peer,
            lan_mesh::FileResumeRequestPayload {
                file_id: failed,
                missing_chunks: vec![0],
            },
        )
        .await
        .unwrap();
}
