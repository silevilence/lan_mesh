use super::*;
use std::sync::atomic::{AtomicBool, AtomicUsize};

struct ScriptedSessionFactory {
    calls: AtomicUsize,
    fail: AtomicBool,
    delay: Duration,
}

impl ScriptedSessionFactory {
    fn succeeding() -> Arc<Self> {
        Arc::new(Self {
            calls: AtomicUsize::new(0),
            fail: AtomicBool::new(false),
            delay: Duration::ZERO,
        })
    }
}

impl SessionFactory for ScriptedSessionFactory {
    fn establish<'a>(&'a self, group: &'a mut PersistedGroup) -> EstablishFuture<'a> {
        Box::pin(async move {
            self.calls.fetch_add(1, Ordering::SeqCst);
            if !self.delay.is_zero() {
                tokio::time::sleep(self.delay).await;
            }
            if self.fail.load(Ordering::SeqCst) {
                return Err("scripted connection failure".to_string());
            }
            if group.role == DeviceRole::Relay {
                group.bind_addr = Some("127.0.0.1:37020".to_string());
            }
            Ok(EstablishedSession {
                session: Session::new(group.device_id, group.group_id, group.role),
                neighbor_id: (group.role == DeviceRole::Leaf).then(NeighborId::new),
            })
        })
    }
}

fn test_groups(factory: Arc<dyn SessionFactory>) -> (Groups, PathBuf) {
    let directory = std::env::temp_dir().join(format!("lan-mesh-groups-{}", uuid::Uuid::new_v4()));
    let groups = Groups::with_factory(GroupStore::load(directory.join("groups.json")), factory);
    (groups, directory)
}

fn leaf_request(group_id: GroupId, device_id: Option<DeviceId>) -> JoinLeafRequest {
    JoinLeafRequest {
        device_id,
        group_id,
        group_name: "测试群组".to_string(),
        relay_addr: "127.0.0.1:9000".parse().unwrap(),
        local_ip: None,
    }
}

#[tokio::test]
async fn failed_first_join_does_not_create_a_saved_group() {
    let factory = ScriptedSessionFactory::succeeding();
    factory.fail.store(true, Ordering::SeqCst);
    let (groups, directory) = test_groups(factory);
    let group_id = GroupId::new();
    assert!(
        groups
            .join_leaf(leaf_request(group_id, None))
            .await
            .is_err()
    );
    assert!(groups.list().await.is_empty());
    groups.shutdown().await;
    let _ = tokio::fs::remove_dir_all(directory).await;
}

#[tokio::test]
async fn rejoining_preserves_saved_identity_and_rejects_a_role_change() {
    let factory = ScriptedSessionFactory::succeeding();
    let (groups, directory) = test_groups(factory);
    let group_id = GroupId::new();
    let saved_device_id = DeviceId::new();
    groups
        .join_leaf(leaf_request(group_id, Some(saved_device_id)))
        .await
        .unwrap();
    let rejoined = groups
        .join_leaf(leaf_request(group_id, Some(DeviceId::new())))
        .await
        .unwrap();
    assert_eq!(rejoined.snapshot.device_id, saved_device_id);
    assert!(
        groups
            .create_relay(CreateRelayRequest {
                initial_limit: None,
                owner_key: None,
                device_id: None,
                group_id,
                group_name: "角色冲突".to_string(),
                bind_addr: "127.0.0.1:0".parse().unwrap(),
            })
            .await
            .is_err()
    );
    groups.shutdown().await;
    let _ = tokio::fs::remove_dir_all(directory).await;
}

#[tokio::test]
async fn failed_restore_keeps_the_group_and_marks_it_unreachable() {
    let factory = ScriptedSessionFactory::succeeding();
    factory.fail.store(true, Ordering::SeqCst);
    let (groups, directory) = test_groups(factory);
    let group = PersistedGroup {
        initial_limit: None,
        relay_disabled: false,
        globally_disabled: false,
        owner_key: None,
        device_id: DeviceId::new(),
        group_id: GroupId::new(),
        group_name: "不可达群组".to_string(),
        role: DeviceRole::Leaf,
        bind_addr: None,
        relay_addr: Some("127.0.0.1:9000".to_string()),
        local_ip: None,
        status: GroupAvailability::Connected,
        last_error: None,
        last_error_at_ms: None,
    };
    groups.inner.store.upsert(group.clone()).await.unwrap();
    assert!(groups.retry(group.group_id).await.is_err());
    let saved = groups.snapshot(group.group_id).await.unwrap();
    assert_eq!(saved.device_id, group.device_id);
    assert_eq!(saved.role, DeviceRole::Relay);
    assert_eq!(saved.availability, GroupAvailability::Unreachable);
    groups.shutdown().await;
    let _ = tokio::fs::remove_dir_all(directory).await;
}

#[tokio::test]
async fn concurrent_retries_establish_one_runtime() {
    let factory = Arc::new(ScriptedSessionFactory {
        calls: AtomicUsize::new(0),
        fail: AtomicBool::new(false),
        delay: Duration::from_millis(25),
    });
    let (groups, directory) = test_groups(factory.clone());
    let group = PersistedGroup {
        initial_limit: None,
        relay_disabled: false,
        globally_disabled: false,
        owner_key: None,
        device_id: DeviceId::new(),
        group_id: GroupId::new(),
        group_name: "并发恢复".to_string(),
        role: DeviceRole::Leaf,
        bind_addr: None,
        relay_addr: Some("127.0.0.1:9000".to_string()),
        local_ip: None,
        status: GroupAvailability::Unreachable,
        last_error: Some("offline".to_string()),
        last_error_at_ms: None,
    };
    groups.inner.store.upsert(group.clone()).await.unwrap();
    let (first, second) = tokio::join!(groups.retry(group.group_id), groups.retry(group.group_id));
    assert!(first.is_ok());
    assert!(second.is_ok());
    assert_eq!(factory.calls.load(Ordering::SeqCst), 1);
    groups.shutdown().await;
    let _ = tokio::fs::remove_dir_all(directory).await;
}

#[tokio::test]
async fn missing_runtime_marks_a_saved_group_unreachable() {
    let factory = ScriptedSessionFactory::succeeding();
    let (groups, directory) = test_groups(factory);
    let group = PersistedGroup {
        initial_limit: None,
        relay_disabled: false,
        globally_disabled: false,
        owner_key: None,
        device_id: DeviceId::new(),
        group_id: GroupId::new(),
        group_name: "运行时缺失".to_string(),
        role: DeviceRole::Leaf,
        bind_addr: None,
        relay_addr: Some("127.0.0.1:9000".to_string()),
        local_ip: None,
        status: GroupAvailability::Connected,
        last_error: None,
        last_error_at_ms: None,
    };
    groups.inner.store.upsert(group.clone()).await.unwrap();

    assert!(groups.runtime(group.group_id).await.is_err());
    assert_eq!(
        groups.snapshot(group.group_id).await.unwrap().availability,
        GroupAvailability::Unreachable
    );

    groups.shutdown().await;
    let _ = tokio::fs::remove_dir_all(directory).await;
}

#[tokio::test]
async fn removing_one_group_leaves_other_runtimes_available() {
    let factory = ScriptedSessionFactory::succeeding();
    let (groups, directory) = test_groups(factory);
    let first = GroupId::new();
    let second = GroupId::new();
    groups.join_leaf(leaf_request(first, None)).await.unwrap();
    groups.join_leaf(leaf_request(second, None)).await.unwrap();

    groups.remove(first).await.unwrap();

    assert!(groups.runtime(first).await.is_err());
    assert!(groups.runtime(second).await.is_ok());
    assert_eq!(groups.list().await.len(), 1);

    groups.shutdown().await;
    let _ = tokio::fs::remove_dir_all(directory).await;
}

#[tokio::test]
async fn persistence_failure_rolls_back_a_new_runtime_and_record() {
    let directory = std::env::temp_dir().join(format!("lan-mesh-groups-{}", uuid::Uuid::new_v4()));
    tokio::fs::create_dir_all(&directory).await.unwrap();
    let blocked_parent = directory.join("not-a-directory");
    tokio::fs::write(&blocked_parent, b"file").await.unwrap();
    let factory = ScriptedSessionFactory::succeeding();
    let groups = Groups::with_factory(
        GroupStore::load(blocked_parent.join("groups.json")),
        factory,
    );
    let group_id = GroupId::new();

    assert!(
        groups
            .join_leaf(leaf_request(group_id, None))
            .await
            .is_err()
    );
    assert!(groups.list().await.is_empty());
    assert!(groups.runtime_if_present(group_id).await.is_none());

    groups.shutdown().await;
    let _ = tokio::fs::remove_dir_all(directory).await;
}

#[tokio::test]
async fn lifecycle_outcomes_cross_the_same_event_seam_as_the_tauri_adapter() {
    let factory = ScriptedSessionFactory::succeeding();
    let (groups, directory) = test_groups(factory);
    let mut events = groups.subscribe();

    groups
        .join_leaf(leaf_request(GroupId::new(), None))
        .await
        .unwrap();

    assert!(matches!(
        events.recv().await.unwrap(),
        GroupEvent::GroupsChanged
    ));

    groups.shutdown().await;
    let _ = tokio::fs::remove_dir_all(directory).await;
}

#[tokio::test]
async fn relay_preferences_preserve_identity_and_restore_each_group() {
    let dir = tempfile_dir();
    let groups = Groups::load(dir.join("groups.json"));
    let mut peers = Vec::new();
    let mut joined = Vec::new();
    for _ in 0..2 {
        let id = GroupId::new();
        let (upstream, addr) =
            Session::create_group(DeviceId::new(), id, "127.0.0.1:0".parse().unwrap())
                .await
                .unwrap();
        let mut request = leaf_request(id, None);
        request.relay_addr = addr;
        let saved = groups.join_leaf(request).await.unwrap().snapshot;
        assert_eq!(saved.role, DeviceRole::Relay);
        let leaf = Session::leaf(DeviceId::new(), id);
        leaf.connect(
            saved
                .bind_addr
                .as_ref()
                .unwrap()
                .replace("0.0.0.0", "127.0.0.1")
                .parse()
                .unwrap(),
            None,
        )
        .await
        .unwrap();
        let mut events = upstream.subscribe();
        let msg = leaf.send_group_message("经过加入群的电脑").await.unwrap();
        tokio::time::timeout(Duration::from_secs(3), async {
            loop { if matches!(events.recv().await.unwrap(), SessionEvent::MessageReceived { message: lan_mesh_core::Message::Text {header, ..}, ..} if header.message_id == msg) {break;} }
        }).await.unwrap();
        leaf.destroy().await;
        joined.push(saved);
        peers.push(upstream);
    }
    groups
        .set_relay_disabled(Some(joined[0].group_id), true)
        .await
        .unwrap();
    groups.set_relay_disabled(None, true).await.unwrap();
    for group in &joined {
        assert_eq!(
            groups
                .runtime(group.group_id)
                .await
                .unwrap()
                .session()
                .role(),
            DeviceRole::Leaf
        );
    }
    groups.shutdown().await;
    let groups = Groups::load(dir.join("groups.json"));
    groups.restore_all().await;
    assert!(groups.globally_disabled().await);
    groups.set_relay_disabled(None, false).await.unwrap();
    for (i, group) in joined.iter().enumerate() {
        let session = groups.runtime(group.group_id).await.unwrap();
        assert_eq!(session.session().device_id(), group.device_id);
        assert_eq!(
            session.session().role(),
            if i == 0 {
                DeviceRole::Leaf
            } else {
                DeviceRole::Relay
            }
        );
    }
    groups.shutdown().await;
    for peer in peers {
        peer.destroy().await;
    }
    let _ = tokio::fs::remove_dir_all(dir).await;
}

fn tempfile_dir() -> PathBuf {
    std::env::temp_dir().join(format!("lan-mesh-policy-{}", uuid::Uuid::new_v4()))
}

#[test]
fn relay_port_retry_only_applies_to_port_conflicts_on_a_fixed_port() {
    let fixed = SocketAddr::from(([0, 0, 0, 0], 54910));
    let automatic = SocketAddr::from(([0, 0, 0, 0], 0));
    let busy = std::io::Error::from(ErrorKind::AddrInUse);
    let missing_ip = std::io::Error::from(ErrorKind::AddrNotAvailable);
    assert!(can_retry_relay_port(fixed, &busy));
    assert!(!can_retry_relay_port(automatic, &busy));
    assert!(!can_retry_relay_port(fixed, &missing_ip));
    #[cfg(windows)]
    {
        let reserved = std::io::Error::from_raw_os_error(10013);
        assert!(can_retry_relay_port(fixed, &reserved));
        assert!(!can_retry_relay_port(automatic, &reserved));
    }
}

#[tokio::test]
async fn joined_relay_replaces_an_occupied_port_and_reuses_the_saved_replacement() {
    let dir = tempfile::tempdir().unwrap();
    let path = dir.path().join("groups.json");
    let id = GroupId::new();
    let (upstream, addr) =
        Session::create_group(DeviceId::new(), id, "127.0.0.1:0".parse().unwrap())
            .await
            .unwrap();
    let groups = Groups::load(path.clone());
    let mut request = leaf_request(id, None);
    request.relay_addr = addr;
    request.local_ip = Some(addr.ip());
    let original = groups.join_leaf(request).await.unwrap().snapshot;
    groups.shutdown().await;

    let old_addr: SocketAddr = original.bind_addr.unwrap().parse().unwrap();
    let _occupied = std::net::TcpListener::bind(old_addr).unwrap();
    let groups = Groups::load(path.clone());
    let restored = groups.retry(id).await.unwrap();
    assert!(restored.neighbor_id.is_some());
    assert_eq!(restored.snapshot.device_id, original.device_id);
    assert_eq!(restored.snapshot.availability, GroupAvailability::Connected);
    let new_addr: SocketAddr = restored.snapshot.bind_addr.unwrap().parse().unwrap();
    assert_eq!(new_addr.ip(), old_addr.ip());
    assert_ne!(new_addr.port(), 0);
    assert_ne!(new_addr.port(), old_addr.port());
    groups.shutdown().await;

    let groups = Groups::load(path);
    let saved = groups.snapshot(id).await.unwrap();
    assert_eq!(saved.bind_addr, Some(new_addr.to_string()));
    groups.restore_all().await;
    let restarted = groups.snapshot(id).await.unwrap();
    assert_eq!(restarted.availability, GroupAvailability::Connected);
    assert_eq!(restarted.bind_addr, saved.bind_addr);
    let peer = Session::leaf(DeviceId::new(), id);
    peer.connect(new_addr, None).await.unwrap();
    tokio::time::timeout(Duration::from_secs(3), async {
        while peer.connected_relay_address().await.is_none() {
            tokio::time::sleep(Duration::from_millis(10)).await;
        }
    })
    .await
    .unwrap();
    assert_eq!(peer.connected_relay_address().await, Some(new_addr));
    peer.destroy().await;
    groups.shutdown().await;
    upstream.destroy().await;
}

#[tokio::test]
async fn saved_relay_serves_signed_settings_after_owner_goes_offline() {
    let dir = tempfile::tempdir().unwrap();
    let owner_groups = Groups::load(dir.path().join("owner/groups.json"));
    let (id, key) = lan_mesh_core::OwnerKey::generate().unwrap();
    let owner = owner_groups
        .create_relay(CreateRelayRequest {
            device_id: None,
            group_id: id,
            owner_key: Some(key),
            initial_limit: Some(2),
            group_name: "测试群".into(),
            bind_addr: "127.0.0.1:0".parse().unwrap(),
        })
        .await
        .unwrap();
    let path = dir.path().join("joined/groups.json");
    let member = Groups::load(path.clone());
    let mut request = leaf_request(id, None);
    request.relay_addr = owner.snapshot.bind_addr.unwrap().parse().unwrap();
    member.join_leaf(request).await.unwrap();
    tokio::time::timeout(Duration::from_secs(8), async {
        while !member
            .snapshot(id)
            .await
            .unwrap()
            .settings
            .is_some_and(|s| s.max_relays == 2)
        {
            tokio::time::sleep(Duration::from_millis(25)).await;
        }
    })
    .await
    .unwrap();
    member.shutdown().await;
    owner_groups.shutdown().await;
    owner_groups
        .change_settings(id, Some(1), None)
        .await
        .unwrap();
    let member = Groups::load(path);
    member
        .retry(id)
        .await
        .expect("restore cached relay with the upstream offline");
    let relay = member.runtime(id).await.unwrap();
    assert_eq!(relay.session().role(), DeviceRole::Relay);
    assert_eq!(relay.session().group_settings().unwrap().max_relays, 2);
    assert!(member.change_settings(id, Some(9), None).await.is_err());
    member.shutdown().await;
}
