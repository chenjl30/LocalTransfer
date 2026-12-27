use crate::protocol::{DiscoveryBeacon, PROTOCOL_VERSION};
use serde::{Deserialize, Serialize};
use socket2::{Domain, Protocol, SockAddr, Socket, Type};
use std::collections::HashMap;
use std::net::{IpAddr, Ipv4Addr, SocketAddrV4};
use std::sync::{Arc, Mutex, RwLock};
use std::time::{Duration, SystemTime, UNIX_EPOCH};
use tokio::net::UdpSocket;
use tokio::sync::watch;
use tokio::task::JoinHandle;

pub const DEFAULT_PEER_TTL_MS: u64 = 12_000;
pub const BEACON_INTERVAL_MS: u64 = 3_000;
const EXPIRY_TICK_MS: u64 = 2_000;
const MAX_UDP_PACKET_BYTES: usize = 4096;

#[derive(Debug, thiserror::Error)]
pub enum DiscoveryError {
    #[error("I/O error: {0}")]
    Io(#[from] std::io::Error),
    #[error("JSON serialization error: {0}")]
    Json(#[from] serde_json::Error),
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct DiscoveredPeer {
    pub device_id: String,
    pub alias: String,
    pub platform: String,
    pub ip: IpAddr,
    pub tcp_port: u16,
    pub cert_fingerprint: String,
    pub last_seen_ms: u64,
    pub manual: bool,
}

#[derive(Debug, Clone)]
pub struct PeerRegistry {
    self_device_id: String,
    ttl_ms: u64,
    peers: HashMap<String, DiscoveredPeer>,
}

impl PeerRegistry {
    pub fn new(self_device_id: String) -> Self {
        Self::with_ttl(self_device_id, DEFAULT_PEER_TTL_MS)
    }

    pub fn with_ttl(self_device_id: String, ttl_ms: u64) -> Self {
        Self {
            self_device_id,
            ttl_ms,
            peers: HashMap::new(),
        }
    }

    pub fn upsert_from_beacon(
        &mut self,
        beacon: &DiscoveryBeacon,
        ip: IpAddr,
        now_ms: u64,
    ) -> bool {
        if beacon.device_id.trim().is_empty()
            || beacon.device_id == self.self_device_id
            || beacon.tcp_port == 0
            || beacon.protocol_version != PROTOCOL_VERSION
        {
            return false;
        }

        let normalized_fp = beacon.cert_fingerprint.to_ascii_lowercase();
        let existing_manual = self
            .peers
            .get(&beacon.device_id)
            .map(|p| p.manual)
            .unwrap_or(false);

        let updated = DiscoveredPeer {
            device_id: beacon.device_id.clone(),
            alias: beacon.alias.clone(),
            platform: beacon.platform.clone(),
            ip,
            tcp_port: beacon.tcp_port,
            cert_fingerprint: normalized_fp,
            last_seen_ms: now_ms,
            manual: existing_manual,
        };

        let changed = match self.peers.get(&beacon.device_id) {
            Some(prev) => {
                prev.alias != updated.alias
                    || prev.platform != updated.platform
                    || prev.ip != updated.ip
                    || prev.tcp_port != updated.tcp_port
                    || prev.cert_fingerprint != updated.cert_fingerprint
                    || prev.manual != updated.manual
            }
            None => true,
        };

        self.peers.insert(beacon.device_id.clone(), updated);
        changed
    }

    pub fn add_manual_peer(&mut self, mut peer: DiscoveredPeer) -> bool {
        if peer.device_id.trim().is_empty() || peer.device_id == self.self_device_id {
            return false;
        }
        peer.manual = true;
        peer.cert_fingerprint = peer.cert_fingerprint.to_ascii_lowercase();

        let changed = self
            .peers
            .get(&peer.device_id)
            .map(|prev| prev != &peer)
            .unwrap_or(true);
        self.peers.insert(peer.device_id.clone(), peer);
        changed
    }

    pub fn remove_manual_peer(&mut self, device_id: &str) -> bool {
        let is_manual = self.peers.get(device_id).map(|p| p.manual).unwrap_or(false);
        if is_manual {
            self.peers.remove(device_id).is_some()
        } else {
            false
        }
    }

    pub fn expire_stale(&mut self, now_ms: u64) -> bool {
        let before = self.peers.len();
        let ttl = self.ttl_ms;
        self.peers
            .retain(|_, peer| peer.manual || now_ms.saturating_sub(peer.last_seen_ms) <= ttl);
        self.peers.len() != before
    }

    pub fn online_peers(&self) -> Vec<DiscoveredPeer> {
        let mut list: Vec<DiscoveredPeer> = self.peers.values().cloned().collect();
        list.sort_by(|a, b| {
            a.alias
                .to_ascii_lowercase()
                .cmp(&b.alias.to_ascii_lowercase())
                .then_with(|| a.device_id.cmp(&b.device_id))
        });
        list
    }
}

pub struct DiscoveryService {
    registry: Arc<RwLock<PeerRegistry>>,
    on_change: Arc<dyn Fn(Vec<DiscoveredPeer>) + Send + Sync>,
    shutdown_tx: watch::Sender<bool>,
    tasks: Mutex<Vec<JoinHandle<()>>>,
}

impl DiscoveryService {
    pub fn start(
        self_beacon: DiscoveryBeacon,
        listen_port: u16,
        on_change: Arc<dyn Fn(Vec<DiscoveredPeer>) + Send + Sync>,
    ) -> Result<Self, DiscoveryError> {
        let payload = Arc::new(serde_json::to_vec(&self_beacon)?);
        let socket = bind_udp_broadcast_socket(listen_port)?;
        let socket = Arc::new(socket);

        let registry = Arc::new(RwLock::new(PeerRegistry::new(self_beacon.device_id.clone())));
        let (shutdown_tx, shutdown_rx) = watch::channel(false);

        let mut handles = Vec::with_capacity(3);

        // Task 1: UDP beacon receiver
        {
            let recv_socket = Arc::clone(&socket);
            let recv_registry = Arc::clone(&registry);
            let recv_cb = Arc::clone(&on_change);
            let mut rx_shutdown = shutdown_rx.clone();

            handles.push(tokio::spawn(async move {
                let mut buf = vec![0u8; MAX_UDP_PACKET_BYTES];
                loop {
                    tokio::select! {
                        changed = rx_shutdown.changed() => {
                            if changed.is_err() || *rx_shutdown.borrow() {
                                break;
                            }
                        }
                        recv_res = recv_socket.recv_from(&mut buf) => {
                            let (len, src_addr) = match recv_res {
                                Ok(pair) => pair,
                                Err(_) => continue,
                            };
                            let beacon = match serde_json::from_slice::<DiscoveryBeacon>(&buf[..len]) {
                                Ok(b) => b,
                                Err(_) => continue,
                            };
                            let now_ms = unix_now_ms();
                            let maybe_peers = {
                                let mut guard = recv_registry.write().expect("peer registry lock poisoned");
                                if guard.upsert_from_beacon(&beacon, src_addr.ip(), now_ms) {
                                    Some(guard.online_peers())
                                } else {
                                    None
                                }
                            };
                            if let Some(peers) = maybe_peers {
                                (recv_cb)(peers);
                            }
                        }
                    }
                }
            }));
        }

        // Task 2: Periodic UDP broadcast beacon
        {
            let send_socket = Arc::clone(&socket);
            let send_payload = Arc::clone(&payload);
            let mut tx_shutdown = shutdown_rx.clone();
            let target = SocketAddrV4::new(Ipv4Addr::BROADCAST, listen_port);

            handles.push(tokio::spawn(async move {
                let mut interval = tokio::time::interval(Duration::from_millis(BEACON_INTERVAL_MS));
                interval.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Skip);
                loop {
                    tokio::select! {
                        changed = tx_shutdown.changed() => {
                            if changed.is_err() || *tx_shutdown.borrow() {
                                break;
                            }
                        }
                        _ = interval.tick() => {
                            let _ = send_socket.send_to(&send_payload, target).await;
                        }
                    }
                }
            }));
        }

        // Task 3: Periodic stale peer expiration
        {
            let exp_registry = Arc::clone(&registry);
            let exp_cb = Arc::clone(&on_change);
            let mut exp_shutdown = shutdown_rx;

            handles.push(tokio::spawn(async move {
                let mut interval = tokio::time::interval(Duration::from_millis(EXPIRY_TICK_MS));
                interval.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Skip);
                loop {
                    tokio::select! {
                        changed = exp_shutdown.changed() => {
                            if changed.is_err() || *exp_shutdown.borrow() {
                                break;
                            }
                        }
                        _ = interval.tick() => {
                            let now_ms = unix_now_ms();
                            let maybe_peers = {
                                let mut guard = exp_registry.write().expect("peer registry lock poisoned");
                                if guard.expire_stale(now_ms) {
                                    Some(guard.online_peers())
                                } else {
                                    None
                                }
                            };
                            if let Some(peers) = maybe_peers {
                                (exp_cb)(peers);
                            }
                        }
                    }
                }
            }));
        }

        Ok(Self {
            registry,
            on_change,
            shutdown_tx,
            tasks: Mutex::new(handles),
        })
    }

    pub fn online_peers(&self) -> Vec<DiscoveredPeer> {
        let guard = self.registry.read().expect("peer registry lock poisoned");
        guard.online_peers()
    }

    pub fn add_manual_peer(&self, peer: DiscoveredPeer) {
        let maybe_peers = {
            let mut guard = self.registry.write().expect("peer registry lock poisoned");
            if guard.add_manual_peer(peer) {
                Some(guard.online_peers())
            } else {
                None
            }
        };
        if let Some(peers) = maybe_peers {
            (self.on_change)(peers);
        }
    }

    pub fn remove_manual_peer(&self, device_id: &str) {
        let maybe_peers = {
            let mut guard = self.registry.write().expect("peer registry lock poisoned");
            if guard.remove_manual_peer(device_id) {
                Some(guard.online_peers())
            } else {
                None
            }
        };
        if let Some(peers) = maybe_peers {
            (self.on_change)(peers);
        }
    }

    pub fn shutdown(&self) {
        let _ = self.shutdown_tx.send(true);
        let mut guard = self.tasks.lock().expect("discovery tasks lock poisoned");
        for handle in guard.drain(..) {
            handle.abort();
        }
    }
}

impl Drop for DiscoveryService {
    fn drop(&mut self) {
        self.shutdown();
    }
}

fn bind_udp_broadcast_socket(listen_port: u16) -> Result<UdpSocket, std::io::Error> {
    let socket = Socket::new(Domain::IPV4, Type::DGRAM, Some(Protocol::UDP))?;
    socket.set_reuse_address(true)?;
    socket.set_broadcast(true)?;
    socket.set_nonblocking(true)?;
    let bind_addr = SocketAddrV4::new(Ipv4Addr::UNSPECIFIED, listen_port);
    socket.bind(&SockAddr::from(bind_addr))?;
    let std_socket: std::net::UdpSocket = socket.into();
    UdpSocket::from_std(std_socket)
}

pub fn unix_now_ms() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_millis() as u64
}

#[cfg(test)]
mod tests {
    use super::*;

    fn make_beacon(device_id: &str, alias: &str, fp: &str) -> DiscoveryBeacon {
        DiscoveryBeacon {
            device_id: device_id.to_string(),
            alias: alias.to_string(),
            platform: "android".to_string(),
            tcp_port: 53327,
            protocol_version: PROTOCOL_VERSION,
            cert_fingerprint: fp.to_string(),
        }
    }

    #[test]
    fn test_discovery_peer_expiry_and_self_filter() {
        let mut reg = PeerRegistry::new("self-win-001".to_string());

        // Self beacon must always be filtered out
        let self_beacon = make_beacon("self-win-001", "MyPC", &"a".repeat(64));
        assert!(!reg.upsert_from_beacon(&self_beacon, IpAddr::V4(Ipv4Addr::new(192, 168, 1, 10)), 1_000));
        assert!(reg.online_peers().is_empty());

        // Remote beacon is added and fingerprint normalized to lowercase
        let peer_beacon = make_beacon("peer-and-001", "x300", &"B".repeat(64));
        assert!(reg.upsert_from_beacon(&peer_beacon, IpAddr::V4(Ipv4Addr::new(192, 168, 1, 42)), 1_000));
        let peers = reg.online_peers();
        assert_eq!(peers.len(), 1);
        assert_eq!(peers[0].device_id, "peer-and-001");
        assert_eq!(peers[0].cert_fingerprint, "b".repeat(64));
        assert!(!peers[0].manual);

        // Add a manual peer that must survive TTL expiry
        let manual_peer = DiscoveredPeer {
            device_id: "manual-and-002".to_string(),
            alias: "ManualPhone".to_string(),
            platform: "android".to_string(),
            ip: IpAddr::V4(Ipv4Addr::new(192, 168, 1, 99)),
            tcp_port: 53327,
            cert_fingerprint: "C".repeat(64),
            last_seen_ms: 1_000,
            manual: false,
        };
        assert!(reg.add_manual_peer(manual_peer));
        assert_eq!(reg.online_peers().len(), 2);

        // At exactly 12_000 ms elapsed (13_000 - 1_000 == 12_000), peer is still alive
        assert!(!reg.expire_stale(13_000));
        assert_eq!(reg.online_peers().len(), 2);

        // At 12_001 ms elapsed, non-manual peer expires while manual peer remains
        assert!(reg.expire_stale(13_001));
        let remaining = reg.online_peers();
        assert_eq!(remaining.len(), 1);
        assert_eq!(remaining[0].device_id, "manual-and-002");
        assert!(remaining[0].manual);
        assert_eq!(remaining[0].cert_fingerprint, "c".repeat(64));

        // Manual peer can be explicitly removed
        assert!(reg.remove_manual_peer("manual-and-002"));
        assert!(reg.online_peers().is_empty());
    }
}
