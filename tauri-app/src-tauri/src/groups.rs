use crate::{
    DISCOVERY_PORT,
    ids::{err_string, parse_optional_ip},
    network::announcement_targets,
    persistence::{GroupStore, PersistedGroup},
};
use lan_mesh_core::{
    DeviceId, DeviceRole, GroupId, NeighborId, NetworkError, Session, SessionEvent,
};
use std::{
    collections::HashMap,
    future::Future,
    io::ErrorKind,
    net::{IpAddr, SocketAddr},
    path::PathBuf,
    pin::Pin,
    sync::{
        Arc,
        atomic::{AtomicU64, Ordering},
    },
    time::Duration,
};
use tokio::{
    sync::{Mutex, broadcast},
    task::JoinHandle,
};

pub(crate) use crate::persistence::GroupAvailability;

pub(crate) const RECONNECT_INTERVAL: Duration = Duration::from_secs(30);

#[derive(Clone, Debug)]
pub(crate) struct GroupSnapshot {
    pub(crate) settings: Option<lan_mesh_core::GroupSettings>,
    pub(crate) relay_disabled: bool,
    pub(crate) created_here: bool,
    pub(crate) can_manage: bool,
    pub(crate) device_id: DeviceId,
    pub(crate) group_id: GroupId,
    pub(crate) group_name: String,
    pub(crate) role: DeviceRole,
    pub(crate) bind_addr: Option<String>,
    pub(crate) relay_addr: Option<String>,
    pub(crate) local_ip: Option<String>,
    pub(crate) availability: GroupAvailability,
    pub(crate) last_error: Option<String>,
    pub(crate) last_error_at_ms: Option<u64>,
}

impl From<&PersistedGroup> for GroupSnapshot {
    fn from(group: &PersistedGroup) -> Self {
        Self {
            device_id: group.device_id,
            group_id: group.group_id,
            group_name: group.group_name.clone(),
            settings: None,
            role: group.effective_role(),
            created_here: group.role == DeviceRole::Relay,
            can_manage: group.owner_key.is_some(),
            relay_disabled: group.relay_disabled,
            bind_addr: group.bind_addr.clone(),
            relay_addr: group.relay_addr.clone(),
            local_ip: group.local_ip.clone(),
            availability: group.status,
            last_error: group.last_error.clone(),
            last_error_at_ms: group.last_error_at_ms,
        }
    }
}

#[derive(Clone)]
pub(crate) struct GroupRuntime {
    group_id: GroupId,
    group_name: Arc<str>,
    session: Session,
}

impl GroupRuntime {
    pub(crate) fn group_name(&self) -> &str {
        &self.group_name
    }

    pub(crate) fn group_id(&self) -> GroupId {
        self.group_id
    }

    pub(crate) fn session(&self) -> &Session {
        &self.session
    }
}

#[derive(Clone)]
pub(crate) enum GroupEvent {
    Session {
        runtime: GroupRuntime,
        event: Arc<SessionEvent>,
    },
    GroupsChanged,
    ResyncRequired,
}

pub(crate) struct CreateRelayRequest {
    pub(crate) initial_limit: Option<u8>,
    pub(crate) owner_key: Option<lan_mesh_core::OwnerKey>,
    pub(crate) device_id: Option<DeviceId>,
    pub(crate) group_id: GroupId,
    pub(crate) group_name: String,
    pub(crate) bind_addr: SocketAddr,
}

pub(crate) struct JoinLeafRequest {
    pub(crate) device_id: Option<DeviceId>,
    pub(crate) group_id: GroupId,
    pub(crate) group_name: String,
    pub(crate) relay_addr: SocketAddr,
    pub(crate) local_ip: Option<IpAddr>,
}

pub(crate) struct StartedGroup {
    pub(crate) snapshot: GroupSnapshot,
    pub(crate) neighbor_id: Option<NeighborId>,
}

struct EstablishedSession {
    session: Session,
    neighbor_id: Option<NeighborId>,
}

type EstablishFuture<'a> =
    Pin<Box<dyn Future<Output = Result<EstablishedSession, String>> + Send + 'a>>;

trait SessionFactory: Send + Sync {
    fn establish<'a>(&'a self, group: &'a mut PersistedGroup) -> EstablishFuture<'a>;
}

struct NetworkSessionFactory(PathBuf);

impl SessionFactory for NetworkSessionFactory {
    fn establish<'a>(&'a self, group: &'a mut PersistedGroup) -> EstablishFuture<'a> {
        Box::pin(async move {
            let session = Session::new(group.device_id, group.group_id, group.effective_role());
            let result = async {
                session
                    .load_settings(&self.0, group.owner_key.clone())
                    .map_err(err_string)?;
                if let Some(limit) = group.initial_limit.take()
                    && limit != crate::DEFAULT_TTL
                {
                    session
                        .update_group_settings(limit, None)
                        .await
                        .map_err(err_string)?;
                }
                match session.role() {
                    DeviceRole::Relay => establish_relay(group, &session).await,
                    DeviceRole::Leaf => establish_leaf(group, &session).await,
                }
            }
            .await;
            match result {
                Ok(neighbor_id) => Ok(EstablishedSession {
                    session,
                    neighbor_id,
                }),
                Err(err) => {
                    session.destroy().await;
                    Err(err)
                }
            }
        })
    }
}

struct RuntimeEntry {
    runtime: GroupRuntime,
    generation: u64,
}

struct GroupsInner {
    store: GroupStore,
    session_factory: Arc<dyn SessionFactory>,
    runtimes: Mutex<HashMap<GroupId, RuntimeEntry>>,
    event_tasks: Mutex<HashMap<GroupId, JoinHandle<()>>>,
    relay_policy: tokio::sync::RwLock<()>,
    operation_locks: Mutex<HashMap<GroupId, Arc<Mutex<()>>>>,
    events: broadcast::Sender<GroupEvent>,
    next_generation: AtomicU64,
    recovery_task: Mutex<Option<JoinHandle<()>>>,
    shutdown: broadcast::Sender<()>,
}

#[derive(Clone)]
pub(crate) struct Groups {
    inner: Arc<GroupsInner>,
}

impl Groups {
    pub(crate) fn load(path: PathBuf) -> Self {
        let settings = path.with_file_name("group-settings");
        Self::with_factory(
            GroupStore::load(path),
            Arc::new(NetworkSessionFactory(settings)),
        )
    }

    fn with_factory(store: GroupStore, session_factory: Arc<dyn SessionFactory>) -> Self {
        let (events, _) = broadcast::channel(256);
        let (shutdown, _) = broadcast::channel(1);
        Self {
            inner: Arc::new(GroupsInner {
                store,
                session_factory,
                runtimes: Mutex::new(HashMap::new()),
                event_tasks: Mutex::new(HashMap::new()),
                relay_policy: Default::default(),
                operation_locks: Mutex::new(HashMap::new()),
                events,
                next_generation: AtomicU64::new(1),
                recovery_task: Mutex::new(None),
                shutdown,
            }),
        }
    }

    pub(crate) fn subscribe(&self) -> broadcast::Receiver<GroupEvent> {
        self.inner.events.subscribe()
    }

    pub(crate) async fn create_relay(
        &self,
        request: CreateRelayRequest,
    ) -> Result<StartedGroup, String> {
        let _policy = self.inner.relay_policy.read().await;
        let operation = self.operation_lock(request.group_id).await;
        let _guard = operation.lock().await;
        let existing = self.inner.store.find(request.group_id).await;
        ensure_role(existing.as_ref(), DeviceRole::Relay)?;
        let device_id = existing
            .as_ref()
            .map(|group| group.device_id)
            .or(request.device_id)
            .unwrap_or_else(DeviceId::new);
        let group = PersistedGroup {
            initial_limit: request.initial_limit,
            relay_disabled: existing.as_ref().is_some_and(|g| g.relay_disabled),
            globally_disabled: false,
            owner_key: existing
                .as_ref()
                .and_then(|g| g.owner_key.clone())
                .or(request.owner_key),
            device_id,
            group_id: request.group_id,
            group_name: request.group_name,
            role: DeviceRole::Relay,
            bind_addr: Some(request.bind_addr.to_string()),
            relay_addr: None,
            local_ip: None,
            status: GroupAvailability::Unreachable,
            last_error: None,
            last_error_at_ms: None,
        };
        self.establish_and_commit(group, existing.is_some()).await
    }

    pub(crate) async fn join_leaf(&self, request: JoinLeafRequest) -> Result<StartedGroup, String> {
        let _policy = self.inner.relay_policy.read().await;
        let operation = self.operation_lock(request.group_id).await;
        let _guard = operation.lock().await;
        let existing = self.inner.store.find(request.group_id).await;
        ensure_role(existing.as_ref(), DeviceRole::Leaf)?;
        let device_id = existing
            .as_ref()
            .map(|group| group.device_id)
            .or(request.device_id)
            .unwrap_or_else(DeviceId::new);
        let group = PersistedGroup {
            initial_limit: None,
            relay_disabled: existing.as_ref().is_some_and(|g| g.relay_disabled),
            globally_disabled: false,
            owner_key: None,
            device_id,
            group_id: request.group_id,
            group_name: request.group_name,
            role: DeviceRole::Leaf,
            bind_addr: request
                .local_ip
                .map(|ip| SocketAddr::new(ip, 0).to_string()),
            relay_addr: Some(request.relay_addr.to_string()),
            local_ip: request.local_ip.map(|ip| ip.to_string()),
            status: GroupAvailability::Unreachable,
            last_error: None,
            last_error_at_ms: None,
        };
        self.establish_and_commit(group, existing.is_some()).await
    }

    pub(crate) async fn retry(&self, group_id: GroupId) -> Result<StartedGroup, String> {
        let _policy = self.inner.relay_policy.read().await;
        let operation = self.operation_lock(group_id).await;
        let _guard = operation.lock().await;
        let group = self
            .inner
            .store
            .find(group_id)
            .await
            .ok_or_else(|| "saved group not found".to_string())?;
        if group.status == GroupAvailability::Connected
            && let Some(runtime) = self.runtime_if_present(group_id).await
        {
            return Ok(StartedGroup {
                snapshot: GroupSnapshot::from(&group),
                neighbor_id: direct_neighbor_id(&runtime).await,
            });
        }
        self.establish_and_commit(group, true).await
    }

    pub(crate) async fn restore_all(&self) {
        for group in self.inner.store.list().await {
            let _ = self.retry(group.group_id).await;
        }
    }

    pub(crate) async fn start_recovery(&self, interval: Duration) {
        let mut task = self.inner.recovery_task.lock().await;
        if task.is_some() {
            return;
        }
        let groups = self.clone();
        let mut shutdown = self.inner.shutdown.subscribe();
        *task = Some(tokio::spawn(async move {
            loop {
                tokio::select! {
                    _ = tokio::time::sleep(interval) => {}
                    _ = shutdown.recv() => return,
                }
                for group in groups.inner.store.list().await {
                    if group.status == GroupAvailability::Unreachable
                        && (groups.runtime_if_present(group.group_id).await.is_none()
                            || (group.role == DeviceRole::Relay
                                && group.effective_role() == DeviceRole::Leaf))
                    {
                        let _ = groups.retry(group.group_id).await;
                    }
                }
            }
        }));
    }

    pub(crate) async fn personal_avatar(&self) -> Option<String> {
        self.inner.store.avatar().await.and_then(|a| a.image)
    }

    pub(crate) async fn set_personal_avatar(&self, image: Option<String>) -> Result<(), String> {
        let avatar = self.inner.store.set_avatar(image).await?;
        let mut errors = Vec::new();
        for group in self.inner.store.list().await {
            let lock = self.operation_lock(group.group_id).await;
            let _guard = lock.lock().await;
            if let Some(rt) = self.runtime_if_present(group.group_id).await
                && let Err(err) = rt.session.announce_avatar(&avatar).await
            {
                errors.push(err.to_string());
            }
        }
        if errors.is_empty() {
            Ok(())
        } else {
            Err(errors.join("；"))
        }
    }

    pub(crate) async fn change_settings(
        &self,
        id: GroupId,
        limit: Option<u8>,
        image: Option<Option<String>>,
    ) -> Result<(), String> {
        let lock = self.operation_lock(id).await;
        let _guard = lock.lock().await;
        let group = self.inner.store.find(id).await.ok_or("找不到群组")?;
        let owner = group.owner_key.clone().ok_or("仅建群人可以修改群设置")?;
        let current = self
            .group_snapshot(&group)
            .await
            .settings
            .ok_or("群组没有可验证的建群人设置")?;
        let avatar = image.unwrap_or(current.avatar);
        let limit = limit.unwrap_or(current.max_relays);
        if let Some(rt) = self.runtime_if_present(id).await {
            rt.session
                .update_group_settings(limit, avatar)
                .await
                .map_err(err_string)?;
        } else {
            lan_mesh_core::GroupSettings::update_cached(
                &self.inner.store.settings_directory(),
                id,
                group.device_id,
                owner,
                limit,
                avatar,
            )
            .map_err(err_string)?;
        }
        self.groups_changed();
        Ok(())
    }

    pub(crate) async fn globally_disabled(&self) -> bool {
        self.inner.store.globally_disabled().await
    }

    pub(crate) async fn set_relay_disabled(
        &self,
        group_id: Option<GroupId>,
        disabled: bool,
    ) -> Result<(), String> {
        let _policy = self.inner.relay_policy.write().await;
        let ids = if let Some(id) = group_id {
            vec![id]
        } else {
            self.inner.store.set_global(disabled).await?;
            self.inner
                .store
                .list()
                .await
                .into_iter()
                .map(|g| g.group_id)
                .collect()
        };
        let mut errors = Vec::new();
        for id in ids {
            let operation = self.operation_lock(id).await;
            let _guard = operation.lock().await;
            let mut group = self.inner.store.find(id).await.ok_or("群组已移除")?;
            if group_id.is_some() {
                group.relay_disabled = disabled;
            }
            let runtime = self.runtime_if_present(id).await;
            let desired = group.effective_role();
            if let Some(rt) = &runtime
                && rt.session.role() != desired
                && group.role == DeviceRole::Relay
                && let Some(addr) = rt.session.connected_relay_address().await
            {
                group.relay_addr = Some(addr.to_string());
            }
            self.inner.store.upsert(group.clone()).await?;
            if runtime.is_some_and(|r| r.session.role() == desired) {
                continue;
            }
            self.uninstall_runtime(id).await;
            if let Err(err) = self.establish_and_commit(group, true).await {
                errors.push(err);
            }
        }
        self.groups_changed();
        if errors.is_empty() {
            Ok(())
        } else {
            Err(errors.join("；"))
        }
    }

    pub(crate) async fn list(&self) -> Vec<GroupSnapshot> {
        let mut result = Vec::new();
        for group in self.inner.store.list().await {
            result.push(self.group_snapshot(&group).await);
        }
        result
    }

    async fn group_snapshot(&self, group: &PersistedGroup) -> GroupSnapshot {
        let mut view = GroupSnapshot::from(group);
        view.settings = if let Some(rt) = self.runtime_if_present(group.group_id).await {
            rt.session.group_settings()
        } else {
            lan_mesh_core::GroupSettings::cached(
                &self.inner.store.settings_directory(),
                group.group_id,
            )
            .ok()
            .flatten()
        };
        view
    }

    pub(crate) async fn snapshot(&self, group_id: GroupId) -> Result<GroupSnapshot, String> {
        let group = self
            .inner
            .store
            .find(group_id)
            .await
            .ok_or("saved group not found")?;
        Ok(self.group_snapshot(&group).await)
    }

    pub(crate) async fn runtime(&self, group_id: GroupId) -> Result<GroupRuntime, String> {
        if let Some(runtime) = self.runtime_if_present(group_id).await {
            return Ok(runtime);
        }
        if self.inner.store.find(group_id).await.is_none() {
            return Err("saved group not found".to_string());
        }
        let error = "saved group is currently unreachable".to_string();
        let _ = self
            .inner
            .store
            .set_status(
                group_id,
                GroupAvailability::Unreachable,
                Some(error.clone()),
            )
            .await;
        self.groups_changed();
        Err(error)
    }

    pub(crate) async fn remove(&self, group_id: GroupId) -> Result<(), String> {
        let operation = self.operation_lock(group_id).await;
        let _guard = operation.lock().await;
        self.inner.store.remove(group_id).await?;
        self.uninstall_runtime(group_id).await;
        self.groups_changed();
        Ok(())
    }

    #[cfg(test)]
    async fn shutdown(&self) {
        let _ = self.inner.shutdown.send(());
        if let Some(task) = self.inner.recovery_task.lock().await.take() {
            task.abort();
        }
        let tasks = self
            .inner
            .event_tasks
            .lock()
            .await
            .drain()
            .map(|(_, task)| task)
            .collect::<Vec<_>>();
        for task in tasks {
            task.abort();
        }
        let runtimes = self
            .inner
            .runtimes
            .lock()
            .await
            .drain()
            .map(|(_, entry)| entry.runtime)
            .collect::<Vec<_>>();
        for runtime in runtimes {
            runtime.session.destroy().await;
        }
    }

    async fn establish_and_commit(
        &self,
        mut group: PersistedGroup,
        existed: bool,
    ) -> Result<StartedGroup, String> {
        group.globally_disabled = self.inner.store.globally_disabled().await;
        let established = match self.inner.session_factory.establish(&mut group).await {
            Ok(established) => established,
            Err(error) => {
                if existed {
                    self.inner
                        .store
                        .set_status(
                            group.group_id,
                            GroupAvailability::Unreachable,
                            Some(error.clone()),
                        )
                        .await?;
                    self.groups_changed();
                }
                return Err(error);
            }
        };
        group.status = if established.session.role() == DeviceRole::Leaf
            && group.role == DeviceRole::Relay
            && established.neighbor_id.is_none()
        {
            GroupAvailability::Unreachable
        } else {
            GroupAvailability::Connected
        };
        group.last_error = None;
        group.last_error_at_ms = None;
        if let Err(error) = self.inner.store.upsert(group.clone()).await {
            established.session.destroy().await;
            return Err(error);
        }
        let runtime = GroupRuntime {
            group_id: group.group_id,
            group_name: Arc::from(group.group_name.as_str()),
            session: established.session,
        };
        if let Some(avatar) = self.inner.store.avatar().await {
            if let Err(err) = runtime.session.announce_avatar(&avatar).await {
                runtime.session.destroy().await;
                return Err(err.to_string());
            }
        }
        self.install_runtime(runtime).await;
        self.groups_changed();
        Ok(StartedGroup {
            snapshot: GroupSnapshot::from(&group),
            neighbor_id: established.neighbor_id,
        })
    }

    async fn install_runtime(&self, runtime: GroupRuntime) {
        let group_id = runtime.group_id;
        if let Some(task) = self.inner.event_tasks.lock().await.remove(&group_id) {
            task.abort();
        }
        let generation = self.inner.next_generation.fetch_add(1, Ordering::Relaxed);
        let old = self.inner.runtimes.lock().await.insert(
            group_id,
            RuntimeEntry {
                runtime: runtime.clone(),
                generation,
            },
        );
        if let Some(old) = old {
            old.runtime.session.destroy().await;
        }
        let groups = self.clone();
        let task_runtime = runtime.clone();
        let task = tokio::spawn(async move {
            groups.pump_session_events(task_runtime, generation).await;
        });
        self.inner.event_tasks.lock().await.insert(group_id, task);
    }

    async fn uninstall_runtime(&self, group_id: GroupId) {
        if let Some(task) = self.inner.event_tasks.lock().await.remove(&group_id) {
            task.abort();
        }
        if let Some(entry) = self.inner.runtimes.lock().await.remove(&group_id) {
            entry.runtime.session.destroy().await;
        }
    }

    async fn pump_session_events(&self, runtime: GroupRuntime, generation: u64) {
        let mut events = runtime.session.subscribe();
        loop {
            match events.recv().await {
                Ok(event) => {
                    if !self.is_current(runtime.group_id, generation).await {
                        return;
                    }
                    if matches!(&event, SessionEvent::MessageReceived {message: lan_mesh_core::Message::Heartbeat {payload,..},..} if payload.settings.is_some())
                    {
                        self.groups_changed();
                    }
                    self.sync_leaf_availability(&runtime, &event).await;
                    let _ = self.inner.events.send(GroupEvent::Session {
                        runtime: runtime.clone(),
                        event: Arc::new(event),
                    });
                }
                Err(broadcast::error::RecvError::Lagged(_)) => {
                    let _ = self.inner.events.send(GroupEvent::ResyncRequired);
                }
                Err(broadcast::error::RecvError::Closed) => {
                    self.handle_event_stream_closed(runtime.group_id, generation)
                        .await;
                    return;
                }
            }
        }
    }

    async fn sync_leaf_availability(&self, runtime: &GroupRuntime, event: &SessionEvent) {
        if runtime.session.role() != DeviceRole::Leaf {
            return;
        }
        let (availability, error) = match event {
            SessionEvent::NeighborOnline { .. } => (GroupAvailability::Connected, None),
            SessionEvent::NeighborOffline { .. } => (
                GroupAvailability::Unreachable,
                Some("与 Relay 的连接已断开".to_string()),
            ),
            SessionEvent::MessageReceived { .. } => return,
        };
        if self
            .inner
            .store
            .set_status(runtime.group_id, availability, error)
            .await
            .is_ok()
        {
            self.groups_changed();
        }
    }

    async fn handle_event_stream_closed(&self, group_id: GroupId, generation: u64) {
        let operation = self.operation_lock(group_id).await;
        let _guard = operation.lock().await;
        if !self.is_current(group_id, generation).await {
            return;
        }
        self.inner.event_tasks.lock().await.remove(&group_id);
        if let Some(entry) = self.inner.runtimes.lock().await.remove(&group_id) {
            entry.runtime.session.destroy().await;
        }
        let _ = self
            .inner
            .store
            .set_status(
                group_id,
                GroupAvailability::Unreachable,
                Some("session event stream closed".to_string()),
            )
            .await;
        self.groups_changed();
    }

    async fn is_current(&self, group_id: GroupId, generation: u64) -> bool {
        self.inner
            .runtimes
            .lock()
            .await
            .get(&group_id)
            .is_some_and(|entry| entry.generation == generation)
    }

    async fn runtime_if_present(&self, group_id: GroupId) -> Option<GroupRuntime> {
        self.inner
            .runtimes
            .lock()
            .await
            .get(&group_id)
            .map(|entry| entry.runtime.clone())
    }

    async fn operation_lock(&self, group_id: GroupId) -> Arc<Mutex<()>> {
        self.inner
            .operation_locks
            .lock()
            .await
            .entry(group_id)
            .or_insert_with(|| Arc::new(Mutex::new(())))
            .clone()
    }

    fn groups_changed(&self) {
        let _ = self.inner.events.send(GroupEvent::GroupsChanged);
    }
}

fn ensure_role(group: Option<&PersistedGroup>, requested: DeviceRole) -> Result<(), String> {
    if let Some(group) = group
        && group.role != requested
    {
        return Err(format!(
            "saved group role is {:?}; remove it before using role {:?}",
            group.role, requested
        ));
    }
    Ok(())
}

async fn direct_neighbor_id(runtime: &GroupRuntime) -> Option<NeighborId> {
    if runtime.session.role() != DeviceRole::Leaf {
        return None;
    }
    runtime
        .session
        .neighbors()
        .await
        .first()
        .map(|item| item.neighbor_id)
}

fn can_retry_relay_port(bind_addr: SocketAddr, err: &std::io::Error) -> bool {
    // Windows reports WSAEACCES when a previously usable port is now excluded.
    bind_addr.port() != 0
        && (err.kind() == ErrorKind::AddrInUse
            || (cfg!(windows) && err.raw_os_error() == Some(10013)))
}

async fn establish_relay(
    group: &mut PersistedGroup,
    session: &Session,
) -> Result<Option<NeighborId>, String> {
    let bind_addr = group
        .bind_addr
        .as_deref()
        .unwrap_or("0.0.0.0:0")
        .parse::<SocketAddr>()
        .map_err(|err| format!("invalid saved relay bind address: {err}"))?;
    let local_addr = match session.listen(bind_addr).await {
        Err(NetworkError::Io(err)) if can_retry_relay_port(bind_addr, &err) => {
            let mut automatic = bind_addr;
            automatic.set_port(0);
            session.listen(automatic).await.map_err(err_string)?
        }
        result => result.map_err(err_string)?,
    };
    let neighbor_id = if group.role == DeviceRole::Leaf {
        let addr = group
            .relay_addr
            .as_deref()
            .ok_or("缺少中继地址")?
            .parse::<SocketAddr>()
            .map_err(err_string)?;
        match session
            .connect(addr, parse_optional_ip(group.local_ip.clone())?)
            .await
        {
            Ok(id) => Some(id),
            Err(_) if bind_addr.port() != 0 => {
                session
                    .maintain_upstream(addr, parse_optional_ip(group.local_ip.clone())?)
                    .await;
                None
            }
            Err(err) => return Err(err_string(err)),
        }
    } else {
        None
    };
    let mut started = false;
    let mut last_error = None;
    for (announce_bind, tcp_addr) in announcement_targets(local_addr) {
        match session
            .start_relay_announcement(
                announce_bind,
                SocketAddr::from(([255, 255, 255, 255], DISCOVERY_PORT)),
                tcp_addr,
                group.group_name.clone(),
                Duration::from_secs(2),
            )
            .await
        {
            Ok(_) => started = true,
            Err(error) => last_error = Some(err_string(error)),
        }
    }
    if !started {
        return Err(last_error.unwrap_or_else(|| "failed to start relay announcement".to_string()));
    }
    group.bind_addr = Some(local_addr.to_string());
    Ok(neighbor_id)
}

async fn establish_leaf(
    group: &mut PersistedGroup,
    session: &Session,
) -> Result<Option<NeighborId>, String> {
    let local_ip = parse_optional_ip(group.local_ip.clone())?;
    if let Some(address) = &group.relay_addr {
        let addr = address.parse().map_err(err_string)?;
        match session.connect(addr, local_ip).await {
            Ok(id) => return Ok(Some(id)),
            Err(err) if group.role != DeviceRole::Relay => return Err(err_string(err)),
            Err(_) => {}
        }
    }
    if group.role == DeviceRole::Leaf {
        return Err("缺少中继地址".into());
    }
    // A creator with forwarding switched off can use another member's listener.
    let announcements = Session::scan_relays(
        ([0, 0, 0, 0], DISCOVERY_PORT).into(),
        Duration::from_millis(2400),
    )
    .await
    .unwrap_or_default();
    for relay in announcements {
        if relay.group_id == group.group_id
            && relay.device_id != group.device_id
            && let Ok(id) = session.connect(relay.tcp_addr, local_ip).await
        {
            group.relay_addr = Some(relay.tcp_addr.to_string());
            return Ok(Some(id));
        }
    }
    Ok(None)
}

#[cfg(test)]
mod tests;
