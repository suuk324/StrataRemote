use std::collections::{HashMap, VecDeque};
use std::sync::Arc;
use std::time::Duration;

use anyhow::{ensure, Context, Result};
use futures_util::{stream::FuturesUnordered, SinkExt, StreamExt};
use lumadesk_proto::signaling::DEFAULT_PUBLIC_MQTT_BROKERS;
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use tokio::sync::mpsc;
use tokio_tungstenite::tungstenite::{
    client::IntoClientRequest,
    http::{HeaderValue, Uri},
    Message,
};

pub struct GroupHubClient {
    endpoints: Vec<String>,
    mqtt: Option<super::mqtt::Topics>,
}

#[derive(Clone, Debug, Deserialize, Serialize)]
pub struct CardRecord {
    pub device_id: String,
    pub ciphertext: String,
    pub updated_at: u64,
    pub online: bool,
}

#[derive(Clone, Debug, Deserialize, Serialize)]
#[serde(tag = "type", rename_all = "snake_case")]
pub enum HubEvent {
    Cards {
        cards: Vec<CardRecord>,
    },
    CardUpdated(CardRecord),
    CardRemoved {
        device_id: String,
    },
    Presence {
        device_id: String,
        online: bool,
    },
    RtcSignal {
        device_id: String,
        target_device_id: String,
        session_id: String,
        ciphertext: String,
    },
    #[serde(skip)]
    Connected,
    #[serde(skip)]
    ConnectError {
        detail: String,
    },
    #[serde(skip)]
    Disconnected,
}

#[derive(Debug, Clone, Serialize)]
pub struct WorkerProbeResult {
    pub ok: bool,
    pub mode: String,
    pub worker: String,
    pub rtt_ms: Option<f64>,
    pub message: String,
}

#[derive(Clone, Debug, Serialize)]
#[serde(tag = "type", rename_all = "snake_case")]
pub enum HubCommand {
    UpsertCard {
        ciphertext: String,
    },
    RemoveCard,
    #[serde(rename = "remove_card")]
    RemoveCardTarget {
        device_id: String,
    },
    RtcSignal {
        target_device_id: String,
        session_id: String,
        ciphertext: String,
    },
    #[serde(skip)]
    Reconnect,
}

#[derive(Clone, Copy)]
pub enum Role {
    Host,
    Client,
}

impl GroupHubClient {
    pub fn new(worker: &str, room: &str, device: &str, role: Role) -> Result<Self> {
        ensure!(
            room.len() == 32
                && room
                    .bytes()
                    .all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b)),
            "invalid room ID"
        );
        ensure!(
            (1..=128).contains(&device.len())
                && device
                    .bytes()
                    .all(|b| b.is_ascii_alphanumeric() || b == b'-' || b == b'_'),
            "invalid device ID"
        );
        if worker.trim().is_empty() {
            return Ok(Self {
                endpoints: DEFAULT_PUBLIC_MQTT_BROKERS
                    .iter()
                    .map(|url| (*url).to_owned())
                    .collect(),
                mqtt: Some(super::mqtt::Topics::new(room, device)),
            });
        }
        let worker: Uri = worker.trim().parse().context("invalid Worker URL")?;
        let authority = worker.authority().context("Worker URL has no host")?;
        ensure!(
            !authority.as_str().contains('@') && worker.path() == "/" && worker.query().is_none(),
            "Worker URL must be an origin"
        );
        let scheme = match worker.scheme_str() {
            Some("https" | "wss") => "wss",
            Some("http" | "ws")
                if matches!(authority.host(), "localhost" | "127.0.0.1" | "[::1]") =>
            {
                "ws"
            }
            _ => anyhow::bail!("Worker URL must use TLS"),
        };
        let role = match role {
            Role::Host => "host",
            Role::Client => "client",
        };
        Ok(Self {
            endpoints: vec![format!(
                "{scheme}://{authority}/group/{room}?device_id={device}&role={role}"
            )],
            mqtt: None,
        })
    }

    #[cfg(test)]
    pub(super) fn mqtt_for_test(endpoint: String, room: &str, device: &str) -> Self {
        Self {
            endpoints: vec![endpoint],
            mqtt: Some(super::mqtt::Topics::new(room, device)),
        }
    }

    #[cfg(test)]
    pub(super) fn mqtt_multi_for_test(endpoints: Vec<String>, room: &str, device: &str) -> Self {
        Self {
            endpoints,
            mqtt: Some(super::mqtt::Topics::new(room, device)),
        }
    }

    #[allow(deprecated)] // Use the workspace's ring provider without a process-global TLS default.
    fn tls_config() -> Arc<rustls::ClientConfig> {
        let roots = rustls::RootCertStore {
            roots: webpki_roots::TLS_SERVER_ROOTS.to_vec(),
        };
        let config = rustls::ClientConfig::builder_with_provider(Arc::new(
            rustls::crypto::ring::default_provider(),
        ))
        .with_safe_default_protocol_versions()
        .expect("ring supports default TLS versions")
        .with_root_certificates(roots)
        .with_no_client_auth();
        Arc::new(config)
    }

    pub async fn run(
        self,
        commands: mpsc::Receiver<HubCommand>,
        events: mpsc::Sender<HubEvent>,
    ) {
        let tls = Self::tls_config();
        if self.endpoints.len() <= 1 {
            let Some(endpoint) = self.endpoints.into_iter().next() else {
                return;
            };
            Self::run_single_endpoint(endpoint, self.mqtt, tls, commands, events).await;
            return;
        }
        Self::run_dual_active(self.endpoints, self.mqtt, tls, commands, events).await;
    }

    async fn run_dual_active(
        endpoints: Vec<String>,
        mqtt: Option<super::mqtt::Topics>,
        tls: Arc<rustls::ClientConfig>,
        mut commands: mpsc::Receiver<HubCommand>,
        events: mpsc::Sender<HubEvent>,
    ) {
        let n = endpoints.len();
        let mut sub_cmd_txs = Vec::with_capacity(n);
        let (sub_ev_tx, mut sub_ev_rx) = mpsc::channel::<(usize, HubEvent)>(256);
        let mut sub_tasks = tokio::task::JoinSet::new();

        for (broker_idx, endpoint) in endpoints.into_iter().enumerate() {
            let (sub_cmd_tx, sub_cmd_rx) = mpsc::channel(128);
            let (raw_ev_tx, mut raw_ev_rx) = mpsc::channel(128);
            let sub_ev_tx_clone = sub_ev_tx.clone();
            let mqtt_clone = mqtt.clone();
            let tls_clone = tls.clone();
            sub_cmd_txs.push(sub_cmd_tx);

            sub_tasks.spawn(async move {
                let mut driver = tokio::spawn(Self::run_single_endpoint(
                    endpoint,
                    mqtt_clone,
                    tls_clone,
                    sub_cmd_rx,
                    raw_ev_tx,
                ));
                loop {
                    tokio::select! {
                        biased;
                        ev = raw_ev_rx.recv() => match ev {
                            Some(ev) => {
                                if sub_ev_tx_clone.send((broker_idx, ev)).await.is_err() {
                                    driver.abort();
                                    break;
                                }
                            }
                            None => break,
                        },
                        _ = &mut driver => {
                            while let Ok(ev) = raw_ev_rx.try_recv() {
                                let _ = sub_ev_tx_clone.send((broker_idx, ev)).await;
                            }
                            break;
                        }
                    }
                }
            });
        }
        drop(sub_ev_tx);

        let mut mux = DualMuxState::new(n);
        loop {
            tokio::select! {
                _ = events.closed() => break,
                cmd = commands.recv() => match cmd {
                    Some(command) => {
                        for tx in &sub_cmd_txs {
                            let _ = tx.try_send(command.clone());
                        }
                    }
                    None => break,
                },
                sub_ev = sub_ev_rx.recv() => match sub_ev {
                    Some((broker_idx, ev)) => {
                        for out in mux.handle_broker_event(broker_idx, ev) {
                            if events.send(out).await.is_err() {
                                drop(sub_cmd_txs);
                                drop(sub_ev_rx);
                                return;
                            }
                        }
                    }
                    None => break,
                }
            }
        }

        drop(sub_cmd_txs);
        drop(sub_ev_rx);
        while sub_tasks.join_next().await.is_some() {}
    }

    async fn run_single_endpoint(
        endpoint: String,
        mqtt: Option<super::mqtt::Topics>,
        tls: Arc<rustls::ClientConfig>,
        mut commands: mpsc::Receiver<HubCommand>,
        events: mpsc::Sender<HubEvent>,
    ) {
        let minimum = Duration::from_millis(500);
        let maximum = Duration::from_secs(30);
        let mut delay = minimum;
        let mut card = None;
        let mut pending_commands = VecDeque::new();
        loop {
            let mut request = match endpoint.as_str().into_client_request() {
                Ok(req) => req,
                Err(err) => {
                    let _ = events
                        .send(HubEvent::ConnectError {
                            detail: format_connect_error(&err.into(), &endpoint),
                        })
                        .await;
                    return;
                }
            };
            if mqtt.is_some() {
                request
                    .headers_mut()
                    .insert("Sec-WebSocket-Protocol", HeaderValue::from_static("mqtt"));
            }
            let connect = tokio::time::timeout(
                Duration::from_secs(10),
                tokio_tungstenite::connect_async_tls_with_config(
                    request,
                    None,
                    false,
                    Some(tokio_tungstenite::Connector::Rustls(tls.clone())),
                ),
            );
            tokio::pin!(connect);
            let mut reconnect_during_connect = false;
            let connection = loop {
                tokio::select! {
                    result = &mut connect => break Some(result),
                    _ = events.closed() => return,
                    command = commands.recv() => match command {
                        Some(HubCommand::Reconnect) => {
                            reconnect_during_connect = true;
                            break None;
                        }
                        Some(command) => {
                            remember_card(&command, &mut card);
                            if !matches!(command, HubCommand::UpsertCard { .. } | HubCommand::RemoveCard) {
                                if pending_commands.len() >= 64 {
                                    pending_commands.pop_front();
                                }
                                pending_commands.push_back(command);
                            }
                        }
                        None => return,
                    }
                }
            };
            if reconnect_during_connect {
                delay = minimum;
                continue;
            }
            let Some(connection) = connection else {
                continue;
            };
            match connection {
                Ok(Ok((socket, _))) => {
                    let connected_at = tokio::time::Instant::now();
                    let mut handshaked = false;
                    let (reconnect_requested, post_err) = if let Some(topics) = &mqtt {
                        match super::mqtt::connected(
                            socket,
                            topics,
                            &mut commands,
                            &mut pending_commands,
                            &events,
                            &mut card,
                            &mut handshaked,
                        )
                        .await
                        {
                            Ok(reconnect) => (reconnect, None),
                            Err(err) => (false, Some(err)),
                        }
                    } else {
                        (
                            Self::connected_worker(
                                socket,
                                &mut commands,
                                &mut pending_commands,
                                &events,
                                &mut card,
                            )
                            .await,
                            None,
                        )
                    };
                    if commands.is_closed() || events.is_closed() {
                        return;
                    }
                    if let Some(err) = post_err.filter(|_| !handshaked) {
                        if events
                            .send(HubEvent::ConnectError {
                                detail: format_handshake_error(&err, &endpoint),
                            })
                            .await
                            .is_err()
                        {
                            return;
                        }
                    } else if events.send(HubEvent::Disconnected).await.is_err() {
                        return;
                    }
                    if reconnect_requested {
                        delay = minimum;
                        continue;
                    }
                    if connected_at.elapsed() >= maximum {
                        delay = minimum;
                    }
                }
                Ok(Err(err)) => {
                    if events
                        .send(HubEvent::ConnectError {
                            detail: format_connect_error(&err, &endpoint),
                        })
                        .await
                        .is_err()
                    {
                        return;
                    }
                }
                Err(_) => {
                    if events
                        .send(HubEvent::ConnectError {
                            detail: format_timeout_error(&endpoint, 10),
                        })
                        .await
                        .is_err()
                    {
                        return;
                    }
                }
            }
            let mut reconnect_now = false;
            let sleep = tokio::time::sleep(delay);
            tokio::pin!(sleep);
            loop {
                tokio::select! {
                    _ = &mut sleep => break,
                    _ = events.closed() => return,
                    command = commands.recv() => match command {
                        Some(HubCommand::Reconnect) => {
                            reconnect_now = true;
                            break;
                        }
                        Some(command) => {
                            remember_card(&command, &mut card);
                            if !matches!(command, HubCommand::UpsertCard { .. } | HubCommand::RemoveCard) {
                                if pending_commands.len() >= 64 {
                                    pending_commands.pop_front();
                                }
                                pending_commands.push_back(command);
                            }
                        }
                        None => return,
                    }
                }
            }
            delay = if reconnect_now {
                minimum
            } else {
                (delay * 2).min(maximum)
            };
        }
    }

    async fn connected_worker<S>(
        mut socket: tokio_tungstenite::WebSocketStream<S>,
        commands: &mut mpsc::Receiver<HubCommand>,
        pending_commands: &mut VecDeque<HubCommand>,
        events: &mpsc::Sender<HubEvent>,
        card: &mut Option<String>,
    ) -> bool
    where
        S: tokio::io::AsyncRead + tokio::io::AsyncWrite + Unpin,
    {
        if events.send(HubEvent::Connected).await.is_err() {
            return false;
        }
        if let Some(ciphertext) = card {
            let command = HubCommand::UpsertCard {
                ciphertext: ciphertext.clone(),
            };
            if send(&mut socket, &command).await.is_err() {
                return false;
            }
        }
        while let Some(command) = pending_commands.pop_front() {
            if matches!(command, HubCommand::Reconnect) {
                return true;
            }
            if send(&mut socket, &command).await.is_err() {
                return false;
            }
        }
        let mut heartbeat = tokio::time::interval_at(
            tokio::time::Instant::now() + Duration::from_secs(20),
            Duration::from_secs(20),
        );
        let mut awaiting_pong = false;
        loop {
            tokio::select! {
                _ = events.closed() => return false,
                _ = heartbeat.tick() => {
                    if awaiting_pong || socket.send(Message::Ping(Vec::new())).await.is_err() {
                        return false;
                    }
                    awaiting_pong = true;
                }
                command = commands.recv() => {
                    let Some(command) = command else { return false };
                    if matches!(command, HubCommand::Reconnect) {
                        return true;
                    }
                    remember_card(&command, card);
                    if send(&mut socket, &command).await.is_err() {
                        return false;
                    }
                }
                message = socket.next() => match message {
                    Some(Ok(Message::Text(text))) => {
                        if let Ok(event) = serde_json::from_str(&text) {
                            if events.send(event).await.is_err() {
                                return false;
                            }
                        }
                    }
                    Some(Ok(Message::Pong(_))) => awaiting_pong = false,
                    Some(Ok(Message::Ping(_))) => {
                        if socket.flush().await.is_err() { return false; }
                    }
                    Some(Ok(Message::Close(_))) | Some(Err(_)) | None => return false,
                    _ => {}
                }
            }
        }
    }
}

pub(super) fn remember_card(command: &HubCommand, card: &mut Option<String>) {
    match command {
        HubCommand::UpsertCard { ciphertext } => *card = Some(ciphertext.clone()),
        HubCommand::RemoveCard => *card = None,
        HubCommand::RemoveCardTarget { .. }
        | HubCommand::RtcSignal { .. }
        | HubCommand::Reconnect => {}
    }
}

async fn send<S>(
    socket: &mut tokio_tungstenite::WebSocketStream<S>,
    command: &HubCommand,
) -> Result<()>
where
    S: tokio::io::AsyncRead + tokio::io::AsyncWrite + Unpin,
{
    socket
        .send(Message::Text(serde_json::to_string(command)?))
        .await?;
    Ok(())
}

const PROBE_DUMMY_ROOM: &str = "00000000000000000000000000000000";
const PROBE_DEVICE_ID: &str = "strata-probe";

fn normalize_worker_url(raw: &str) -> String {
    lumadesk_proto::signaling::sanitize_worker_url(raw)
        .trim_end_matches('/')
        .to_string()
}

fn extract_host(raw: &str) -> Option<String> {
    if let Ok(uri) = raw.trim().parse::<Uri>() {
        if let Some(host) = uri.host() {
            return Some(host.to_ascii_lowercase());
        }
    }
    let without_scheme = raw
        .trim()
        .split_once("://")
        .map(|(_, rest)| rest)
        .unwrap_or(raw.trim());
    let authority = without_scheme.split(['/', '?', '#']).next()?.trim();
    if authority.is_empty() {
        return None;
    }
    let host = if let Some(rest) = authority.strip_prefix('[') {
        rest.split_once(']')?.0
    } else {
        authority.split(':').next()?
    };
    Some(host.to_ascii_lowercase())
}

fn is_workers_dev_host(endpoint_or_url: &str) -> bool {
    extract_host(endpoint_or_url).is_some_and(|h| h.ends_with(".workers.dev"))
}

fn is_public_mqtt_host(host: &str) -> bool {
    matches!(
        host.to_ascii_lowercase().as_str(),
        "broker.emqx.io" | "broker-cn.emqx.io" | "broker.hivemq.com"
    )
}

fn endpoint_host_label(endpoint: &str) -> String {
    extract_host(endpoint).unwrap_or_else(|| "未知节点".to_string())
}

fn with_workers_dev_hint(mut msg: String, endpoint_or_url: &str) -> String {
    if is_workers_dev_host(endpoint_or_url) {
        msg.push_str("（国内直连 *.workers.dev 容易被阻断，建议在 Cloudflare 绑定自定义域名）");
    }
    msg
}

fn format_handshake_error(err: &anyhow::Error, endpoint: &str) -> String {
    let host = endpoint_host_label(endpoint);
    format!("内置加密信令握手失败（{host}）：{err}")
}

pub(crate) fn format_connect_error(
    err: &tokio_tungstenite::tungstenite::Error,
    endpoint: &str,
) -> String {
    use tokio_tungstenite::tungstenite::Error as WsError;
    let host = endpoint_host_label(endpoint);
    let is_workers = is_workers_dev_host(endpoint);
    let is_public_mqtt = is_public_mqtt_host(&host);

    let base = match err {
        WsError::Url(e) => format!("地址格式无效（{host}）：{e}"),
        WsError::HttpFormat(e) => format!("HTTP 请求格式无效（{host}）：{e}"),
        WsError::Http(resp) => {
            format!("HTTP 握手被拒绝（{host}，状态码 {}）", resp.status().as_u16())
        }
        WsError::Tls(e) => {
            if is_workers {
                format!("*.workers.dev 节点 {host} TLS/WebSocket 握手失败：{e}")
            } else if is_public_mqtt {
                format!("公共信令节点 {host} TLS/WebSocket 握手失败：{e}")
            } else {
                format!("TLS/WebSocket 握手失败（{host}）：{e}")
            }
        }
        WsError::Protocol(e) => format!("WebSocket 协议握手失败（{host}）：{e}"),
        WsError::Io(io_err) => {
            let lower = io_err.to_string().to_ascii_lowercase();
            if lower.contains("lookup")
                || lower.contains("no such host")
                || lower.contains("name or service not known")
                || lower.contains("nodename nor servname")
                || lower.contains("getaddrinfo")
                || lower.contains("未知")
                || lower.contains("dns")
            {
                if is_public_mqtt {
                    format!("公共信令节点 {host} DNS 解析失败或域名被阻断")
                } else {
                    format!("DNS 解析失败或域名被阻断（{host}）")
                }
            } else if io_err.kind() == std::io::ErrorKind::TimedOut {
                if is_public_mqtt {
                    format!("公共信令节点 {host} 网络连接超时")
                } else {
                    format!("网络连接超时（{host}）")
                }
            } else if io_err.kind() == std::io::ErrorKind::ConnectionRefused {
                format!("目标主机 {host} 拒绝连接（端口不可达或服务未启动）")
            } else if matches!(
                io_err.kind(),
                std::io::ErrorKind::ConnectionReset
                    | std::io::ErrorKind::ConnectionAborted
                    | std::io::ErrorKind::UnexpectedEof
            ) {
                if is_workers {
                    format!("*.workers.dev 节点 {host} TLS/WebSocket 握手被重置或连接中断")
                } else if is_public_mqtt {
                    format!("公共信令节点 {host} TLS/WebSocket 握手被重置或连接中断")
                } else {
                    format!("TLS/WebSocket 握手被重置或连接中断（{host}）")
                }
            } else {
                format!("网络 IO 错误（{host}）：{io_err}")
            }
        }
        other => format!("WebSocket 连接失败（{host}）：{other}"),
    };
    with_workers_dev_hint(base, endpoint)
}

fn format_timeout_error(endpoint: &str, secs: u64) -> String {
    let host = endpoint_host_label(endpoint);
    let base = if is_workers_dev_host(endpoint) {
        format!("*.workers.dev 节点 {host} 连接超时（{secs} 秒内未完成握手）")
    } else if is_public_mqtt_host(&host) {
        format!("公共信令节点 {host} 连接超时（{secs} 秒内未完成握手）")
    } else {
        format!("连接 {host} 超时（{secs} 秒内未完成握手）")
    };
    with_workers_dev_hint(base, endpoint)
}

fn format_worker_url_error(err: &anyhow::Error, worker: &str) -> String {
    let raw = err.to_string();
    let reason = if raw.contains("must be an origin") {
        "Worker 地址只能填写根域名（例如 https://example.com，不能带路径或查询参数）"
    } else if raw.contains("must use TLS") {
        "Worker 地址必须使用 https:// 或 wss://（仅本机调试支持 http://localhost / 127.0.0.1）"
    } else if raw.contains("no host") {
        "Worker 地址缺少有效域名或主机"
    } else {
        raw.as_str()
    };
    with_workers_dev_hint(format!("Worker 地址格式无效：{reason}"), worker)
}

#[derive(Clone)]
struct PeerBrokerEntry {
    card: CardRecord,
    online: bool,
}

struct DualMuxState {
    connected: Vec<bool>,
    online_count: usize,
    last_errors: Vec<Option<String>>,
    initial_cards_emitted: bool,
    peers: HashMap<String, Vec<Option<PeerBrokerEntry>>>,
    recently_removed: VecDeque<String>,
    seen_signals: VecDeque<[u8; 32]>,
}

impl DualMuxState {
    fn new(broker_count: usize) -> Self {
        Self {
            connected: vec![false; broker_count],
            online_count: 0,
            last_errors: vec![None; broker_count],
            initial_cards_emitted: false,
            peers: HashMap::new(),
            recently_removed: VecDeque::with_capacity(64),
            seen_signals: VecDeque::with_capacity(256),
        }
    }

    fn any_peer_online(slots: &[Option<PeerBrokerEntry>]) -> bool {
        slots.iter().flatten().any(|entry| entry.online)
    }

    fn merged_card(slots: &[Option<PeerBrokerEntry>]) -> Option<CardRecord> {
        let mut best: Option<&PeerBrokerEntry> = None;
        for entry in slots.iter().flatten() {
            let replace = match best {
                None => true,
                Some(cur) => {
                    entry.card.updated_at > cur.card.updated_at
                        || (entry.card.updated_at == cur.card.updated_at
                            && entry.online
                            && !cur.online)
                }
            };
            if replace {
                best = Some(entry);
            }
        }
        best.map(|entry| {
            let mut card = entry.card.clone();
            card.online = Self::any_peer_online(slots);
            card
        })
    }

    fn remove_from_recently_removed(&mut self, device_id: &str) {
        self.recently_removed.retain(|id| id != device_id);
    }

    fn mark_recently_removed(&mut self, device_id: &str) {
        if !self.recently_removed.iter().any(|id| id == device_id) {
            if self.recently_removed.len() >= 64 {
                self.recently_removed.pop_front();
            }
            self.recently_removed.push_back(device_id.to_string());
        }
    }

    fn mark_broker_offline(&mut self, broker_idx: usize, out: &mut Vec<HubEvent>) {
        let prev_online = self.online_count;
        if self.connected[broker_idx] {
            self.connected[broker_idx] = false;
            self.online_count = self.online_count.saturating_sub(1);
        }
        let mut went_offline = Vec::new();
        for (device_id, slots) in &mut self.peers {
            if let Some(entry) = slots[broker_idx].as_mut() {
                if entry.online {
                    entry.online = false;
                    entry.card.online = false;
                    if !Self::any_peer_online(slots) {
                        went_offline.push(device_id.clone());
                    }
                }
            }
        }
        if prev_online > 0 && self.online_count == 0 {
            self.initial_cards_emitted = false;
            out.push(HubEvent::Disconnected);
        } else if self.online_count > 0 {
            for device_id in went_offline {
                out.push(HubEvent::Presence {
                    device_id,
                    online: false,
                });
            }
        }
    }

    fn aggregated_error(&self) -> String {
        let mut parts = Vec::new();
        for err in self.last_errors.iter().flatten() {
            if !parts.contains(err) {
                parts.push(err.clone());
            }
        }
        parts.join("；")
    }

    fn handle_broker_event(&mut self, broker_idx: usize, event: HubEvent) -> Vec<HubEvent> {
        let mut out = Vec::new();
        match event {
            HubEvent::Connected => {
                self.last_errors[broker_idx] = None;
                if !self.connected[broker_idx] {
                    self.connected[broker_idx] = true;
                    self.online_count += 1;
                    if self.online_count == 1 {
                        out.push(HubEvent::Connected);
                    }
                }
            }
            HubEvent::Disconnected => {
                self.mark_broker_offline(broker_idx, &mut out);
            }
            HubEvent::ConnectError { detail } => {
                let mut offline_events = Vec::new();
                self.mark_broker_offline(broker_idx, &mut offline_events);
                self.last_errors[broker_idx] = Some(detail);
                if self.online_count == 0 {
                    out.push(HubEvent::ConnectError {
                        detail: self.aggregated_error(),
                    });
                } else {
                    out.extend(offline_events);
                }
            }
            HubEvent::Cards { cards } => {
                let mut prev_on_broker: HashMap<String, bool> = HashMap::new();
                for (device_id, slots) in &mut self.peers {
                    if let Some(prev) = slots[broker_idx].take() {
                        prev_on_broker.insert(device_id.clone(), prev.online);
                    }
                }
                let mut updated_ids = Vec::with_capacity(cards.len());
                let n = self.connected.len();
                for card in cards {
                    let device_id = card.device_id.clone();
                    self.remove_from_recently_removed(&device_id);
                    prev_on_broker.remove(&device_id);
                    let slots = self
                        .peers
                        .entry(device_id.clone())
                        .or_insert_with(|| vec![None; n]);
                    slots[broker_idx] = Some(PeerBrokerEntry {
                        online: card.online,
                        card,
                    });
                    updated_ids.push(device_id);
                }
                self.peers
                    .retain(|_, slots| slots.iter().any(Option::is_some));

                if !self.initial_cards_emitted {
                    self.initial_cards_emitted = true;
                    let merged = self
                        .peers
                        .values()
                        .filter_map(|slots| Self::merged_card(slots))
                        .collect();
                    out.push(HubEvent::Cards { cards: merged });
                } else {
                    for device_id in updated_ids {
                        if let Some(merged) =
                            self.peers.get(&device_id).and_then(|s| Self::merged_card(s))
                        {
                            out.push(HubEvent::CardUpdated(merged));
                        }
                    }
                    for (device_id, was_online) in prev_on_broker {
                        if let Some(slots) = self.peers.get(&device_id) {
                            if was_online && !Self::any_peer_online(slots) {
                                out.push(HubEvent::Presence {
                                    device_id,
                                    online: false,
                                });
                            }
                        } else {
                            self.mark_recently_removed(&device_id);
                            out.push(HubEvent::CardRemoved { device_id });
                        }
                    }
                }
            }
            HubEvent::CardUpdated(card) => {
                let device_id = card.device_id.clone();
                self.remove_from_recently_removed(&device_id);
                let n = self.connected.len();
                let slots = self
                    .peers
                    .entry(device_id)
                    .or_insert_with(|| vec![None; n]);
                slots[broker_idx] = Some(PeerBrokerEntry {
                    online: card.online,
                    card,
                });
                if let Some(merged) = Self::merged_card(slots) {
                    out.push(HubEvent::CardUpdated(merged));
                }
            }
            HubEvent::CardRemoved { device_id } => {
                let existed = self.peers.remove(&device_id).is_some();
                if existed || !self.recently_removed.iter().any(|id| id == &device_id) {
                    self.mark_recently_removed(&device_id);
                    out.push(HubEvent::CardRemoved { device_id });
                }
            }
            HubEvent::Presence { device_id, online } => {
                if let Some(slots) = self.peers.get_mut(&device_id) {
                    let was_online = Self::any_peer_online(slots);
                    if let Some(entry) = slots[broker_idx].as_mut() {
                        entry.online = online;
                        entry.card.online = online;
                    } else if online {
                        if let Some(mut best) = Self::merged_card(slots) {
                            best.online = true;
                            slots[broker_idx] = Some(PeerBrokerEntry {
                                card: best,
                                online: true,
                            });
                        }
                    }
                    let is_online = Self::any_peer_online(slots);
                    if is_online != was_online {
                        out.push(HubEvent::Presence {
                            device_id,
                            online: is_online,
                        });
                    }
                } else {
                    out.push(HubEvent::Presence { device_id, online });
                }
            }
            HubEvent::RtcSignal {
                device_id,
                target_device_id,
                session_id,
                ciphertext,
            } => {
                let digest = signal_dedup_hash(
                    &device_id,
                    &target_device_id,
                    &session_id,
                    &ciphertext,
                );
                if !self.seen_signals.contains(&digest) {
                    if self.seen_signals.len() >= 256 {
                        self.seen_signals.pop_front();
                    }
                    self.seen_signals.push_back(digest);
                    out.push(HubEvent::RtcSignal {
                        device_id,
                        target_device_id,
                        session_id,
                        ciphertext,
                    });
                }
            }
        }
        out
    }
}

fn signal_dedup_hash(
    device_id: &str,
    target_device_id: &str,
    session_id: &str,
    ciphertext: &str,
) -> [u8; 32] {
    let mut hasher = Sha256::new();
    for part in [device_id, target_device_id, session_id, ciphertext] {
        hasher.update((part.len() as u64).to_le_bytes());
        hasher.update(part.as_bytes());
    }
    hasher.finalize().into()
}

async fn probe_single_endpoint(
    endpoint: String,
    is_mqtt: bool,
    tls: Arc<rustls::ClientConfig>,
) -> std::result::Result<(String, f64, u64), String> {
    let host = endpoint_host_label(&endpoint);
    let mut request = endpoint.as_str().into_client_request().map_err(|err| {
        with_workers_dev_hint(format!("Worker 地址格式无效（{host}）：{err}"), &endpoint)
    })?;
    if is_mqtt {
        request
            .headers_mut()
            .insert("Sec-WebSocket-Protocol", HeaderValue::from_static("mqtt"));
    }

    let started = std::time::Instant::now();
    let probe_fut = async {
        let (mut socket, _) = tokio_tungstenite::connect_async_tls_with_config(
            request,
            None,
            false,
            Some(tokio_tungstenite::Connector::Rustls(tls)),
        )
        .await
        .map_err(|err| format_connect_error(&err, &endpoint))?;

        if is_mqtt {
            let client_id = format!("strata-probe-{:016x}", rand::random::<u64>());
            socket
                .send(Message::Binary(
                    lumadesk_proto::signaling::mqtt311::build_connect(&client_id),
                ))
                .await
                .map_err(|err| format!("发送 MQTT CONNECT 失败（{host}）：{err}"))?;
            loop {
                match socket.next().await {
                    Some(Ok(Message::Binary(bytes))) => {
                        if bytes == [0x20, 2, 0, 0] {
                            let _ = socket.close(None).await;
                            return Ok(());
                        }
                        let _ = socket.close(None).await;
                        return Err(format!("内置加密信令（{host}）返回异常 CONNACK"));
                    }
                    Some(Ok(Message::Ping(_))) => {
                        let _ = socket.flush().await;
                    }
                    Some(Ok(Message::Pong(_))) => {}
                    Some(Ok(Message::Close(_))) | None => {
                        return Err(format!("内置加密信令（{host}）在握手完成前关闭了连接"));
                    }
                    Some(Err(err)) => {
                        return Err(format!("内置加密信令（{host}）读取失败：{err}"));
                    }
                    _ => {}
                }
            }
        } else {
            loop {
                match socket.next().await {
                    Some(Ok(Message::Text(text))) => {
                        if matches!(
                            serde_json::from_str::<HubEvent>(&text),
                            Ok(HubEvent::Cards { .. })
                        ) {
                            let _ = socket.close(None).await;
                            return Ok(());
                        }
                    }
                    Some(Ok(Message::Ping(_))) => {
                        let _ = socket.flush().await;
                    }
                    Some(Ok(Message::Pong(_))) => {}
                    Some(Ok(Message::Close(_))) | None => {
                        return Err(with_workers_dev_hint(
                            format!("自建 Worker（{host}）未返回预期的设备空间 cards 帧即关闭了连接"),
                            &endpoint,
                        ));
                    }
                    Some(Err(err)) => {
                        return Err(format_connect_error(&err, &endpoint));
                    }
                    _ => {}
                }
            }
        }
    };

    match tokio::time::timeout(Duration::from_secs(6), probe_fut).await {
        Ok(Ok(())) => {
            let raw_ms = started.elapsed().as_secs_f64() * 1000.0;
            let rtt_ms = (raw_ms * 10.0).round() / 10.0;
            let rtt_int = raw_ms.round() as u64;
            Ok((host, rtt_ms, rtt_int))
        }
        Ok(Err(message)) => Err(message),
        Err(_) => Err(format_timeout_error(&endpoint, 6)),
    }
}

async fn probe_endpoints_parallel(
    endpoints: &[String],
    is_mqtt: bool,
    tls: Arc<rustls::ClientConfig>,
) -> std::result::Result<(String, f64, u64), String> {
    if endpoints.len() <= 1 {
        let Some(endpoint) = endpoints.first() else {
            return Err("未配置可用的信令节点".to_string());
        };
        return probe_single_endpoint(endpoint.clone(), is_mqtt, tls).await;
    }

    let mut futs = FuturesUnordered::new();
    for endpoint in endpoints {
        futs.push(probe_single_endpoint(endpoint.clone(), is_mqtt, tls.clone()));
    }
    let mut errors = Vec::new();
    while let Some(res) = futs.next().await {
        match res {
            Ok(ok) => return Ok(ok),
            Err(err) => {
                if !errors.contains(&err) {
                    errors.push(err);
                }
            }
        }
    }
    Err(errors.join("；"))
}

/// Probes connectivity to either a custom Cloudflare Worker or the dual-active public MQTT brokers
/// within a strict 6-second timeout.
pub async fn probe_worker_connectivity(raw_worker: &str) -> WorkerProbeResult {
    let worker = normalize_worker_url(raw_worker);
    let is_custom = !worker.is_empty();
    let mode = if is_custom {
        "custom_worker".to_string()
    } else {
        "emqx_default".to_string()
    };

    let hub = match GroupHubClient::new(&worker, PROBE_DUMMY_ROOM, PROBE_DEVICE_ID, Role::Client) {
        Ok(hub) => hub,
        Err(err) => {
            return WorkerProbeResult {
                ok: false,
                mode,
                worker: worker.clone(),
                rtt_ms: None,
                message: format_worker_url_error(&err, &worker),
            };
        }
    };

    let is_mqtt = hub.mqtt.is_some();
    let tls = GroupHubClient::tls_config();
    match probe_endpoints_parallel(&hub.endpoints, is_mqtt, tls).await {
        Ok((host, rtt_ms, rtt_int)) => {
            let message = if is_custom {
                format!("自建 Worker 连通正常（WebSocket 握手 {rtt_int}ms）")
            } else {
                format!("内置加密信令（{host}）连通正常（MQTT 握手 {rtt_int}ms）")
            };
            WorkerProbeResult {
                ok: true,
                mode,
                worker,
                rtt_ms: Some(rtt_ms),
                message,
            }
        }
        Err(message) => WorkerProbeResult {
            ok: false,
            mode,
            worker,
            rtt_ms: None,
            message,
        },
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use tokio::net::{TcpListener, TcpStream};
    use tokio_tungstenite::{accept_async, WebSocketStream};

    async fn command_from(socket: &mut WebSocketStream<TcpStream>) -> serde_json::Value {
        let message = socket.next().await.unwrap().unwrap();
        serde_json::from_str(message.to_text().unwrap()).unwrap()
    }

    #[tokio::test]
    async fn sends_card_and_republishes_after_reconnect() {
        tokio::time::timeout(Duration::from_secs(5), async {
            let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
            let endpoint = format!("http://{}", listener.local_addr().unwrap());
            let hub = GroupHubClient::new(&endpoint, &"a".repeat(32), "host", Role::Host).unwrap();
            let (commands, rx) = mpsc::channel(8);
            let (tx, mut events) = mpsc::channel(8);
            let worker = tokio::spawn(hub.run(rx, tx));
            let (stream, _) = listener.accept().await.unwrap();
            let mut socket = accept_async(stream).await.unwrap();
            assert!(matches!(events.recv().await.unwrap(), HubEvent::Connected));
            socket.send(Message::Text(r#"{"type":"cards","cards":[]}"#.into())).await.unwrap();
            assert!(matches!(events.recv().await.unwrap(), HubEvent::Cards { cards } if cards.is_empty()));
            commands.send(HubCommand::UpsertCard { ciphertext: "encrypted".into() }).await.unwrap();
            let expected = serde_json::json!({"type":"upsert_card","ciphertext":"encrypted"});
            assert_eq!(command_from(&mut socket).await, expected);

            drop(socket);
            assert!(matches!(events.recv().await.unwrap(), HubEvent::Disconnected));
            let (stream, _) = listener.accept().await.unwrap();
            let mut socket = accept_async(stream).await.unwrap();
            assert_eq!(command_from(&mut socket).await, expected);
            commands.send(HubCommand::RemoveCard).await.unwrap();
            assert_eq!(command_from(&mut socket).await, serde_json::json!({"type":"remove_card"}));
            drop(commands);
            worker.await.unwrap();
        }).await.unwrap();
    }

    #[test]
    fn selects_mqtt_only_without_worker_url() {
        let room = "a".repeat(32);
        assert!(GroupHubClient::new("", &room, "host", Role::Host)
            .unwrap()
            .mqtt
            .is_some());
        assert!(
            GroupHubClient::new("https://example.org", &room, "host", Role::Host)
                .unwrap()
                .mqtt
                .is_none()
        );
        assert!(GroupHubClient::new("http://example.org", &room, "host", Role::Host).is_err());
    }

    #[test]
    fn reconnect_command_is_skipped_by_serde() {
        assert!(serde_json::to_string(&HubCommand::Reconnect).is_err());
    }

    #[tokio::test]
    async fn reconnect_command_disconnects_immediately_skips_backoff_and_republishes_card() {
        tokio::time::timeout(Duration::from_secs(5), async {
            let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
            let endpoint = format!("http://{}", listener.local_addr().unwrap());
            let hub = GroupHubClient::new(&endpoint, &"b".repeat(32), "host", Role::Host).unwrap();
            let (commands, rx) = mpsc::channel(8);
            let (tx, mut events) = mpsc::channel(8);
            let worker = tokio::spawn(hub.run(rx, tx));

            let (stream1, _) = listener.accept().await.unwrap();
            let mut socket1 = accept_async(stream1).await.unwrap();
            assert!(matches!(events.recv().await.unwrap(), HubEvent::Connected));
            commands
                .send(HubCommand::UpsertCard {
                    ciphertext: "card-v1".into(),
                })
                .await
                .unwrap();
            let expected = serde_json::json!({"type":"upsert_card","ciphertext":"card-v1"});
            assert_eq!(command_from(&mut socket1).await, expected);

            // Active reconnect must close socket1 without sending Reconnect JSON and reconnect immediately.
            let issued = tokio::time::Instant::now();
            commands.send(HubCommand::Reconnect).await.unwrap();
            assert!(matches!(events.recv().await.unwrap(), HubEvent::Disconnected));
            // Old socket should terminate without receiving serialized Reconnect.
            assert!(
                !matches!(socket1.next().await, Some(Ok(_))),
                "old socket should close without sending Reconnect payload"
            );

            let (stream2, _) = listener.accept().await.unwrap();
            assert!(
                issued.elapsed() < Duration::from_millis(400),
                "expected immediate reconnect without 500ms backoff, took {:?}",
                issued.elapsed()
            );
            let mut socket2 = accept_async(stream2).await.unwrap();
            assert!(matches!(events.recv().await.unwrap(), HubEvent::Connected));
            assert_eq!(command_from(&mut socket2).await, expected);

            // Verify Reconnect during a longer backoff sleep (1000ms) breaks sleep immediately.
            drop(socket2);
            assert!(matches!(events.recv().await.unwrap(), HubEvent::Disconnected));
            let (stream3, _) = listener.accept().await.unwrap();
            let socket3 = accept_async(stream3).await.unwrap();
            assert!(matches!(events.recv().await.unwrap(), HubEvent::Connected));
            drop(socket3);
            assert!(matches!(events.recv().await.unwrap(), HubEvent::Disconnected));
            // Now inside 1000ms backoff sleep: Reconnect must wake it immediately.
            let wake_at = tokio::time::Instant::now();
            commands.send(HubCommand::Reconnect).await.unwrap();
            let (stream4, _) = listener.accept().await.unwrap();
            assert!(
                wake_at.elapsed() < Duration::from_millis(400),
                "expected Reconnect to interrupt 1000ms backoff sleep, took {:?}",
                wake_at.elapsed()
            );
            let mut socket4 = accept_async(stream4).await.unwrap();
            assert!(matches!(events.recv().await.unwrap(), HubEvent::Connected));
            assert_eq!(command_from(&mut socket4).await, expected);

            drop(commands);
            worker.await.unwrap();
        })
        .await
        .unwrap();
    }

    #[tokio::test]
    async fn hub_emits_connected_and_connect_error_events() {
        tokio::time::timeout(Duration::from_secs(5), async {
            let dead = TcpListener::bind("127.0.0.1:0").await.unwrap();
            let endpoint = format!("http://{}", dead.local_addr().unwrap());
            drop(dead);
            let hub = GroupHubClient::new(&endpoint, &"d".repeat(32), "host", Role::Host).unwrap();
            let (_commands, rx) = mpsc::channel(8);
            let (tx, mut events) = mpsc::channel(8);
            let worker = tokio::spawn(hub.run(rx, tx));

            let ev = events.recv().await.unwrap();
            assert!(
                matches!(ev, HubEvent::ConnectError { ref detail } if !detail.is_empty()),
                "expected HubEvent::ConnectError, got {ev:?}"
            );
            drop(events);
            worker.await.unwrap();
        })
        .await
        .unwrap();
    }

    #[tokio::test]
    async fn probe_worker_connectivity_covers_mock_success_invalid_url_and_workers_dev_hint() {
        use tokio_tungstenite::accept_hdr_async;
        use tokio_tungstenite::tungstenite::handshake::server::{Request, Response};

        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        let captured_uri = Arc::new(std::sync::Mutex::new(String::new()));
        let captured_clone = captured_uri.clone();
        let server = tokio::spawn(async move {
            let (stream, _) = listener.accept().await.unwrap();
            let mut ws = accept_hdr_async(stream, move |req: &Request, resp: Response| {
                *captured_clone.lock().unwrap() = req.uri().to_string();
                Ok(resp)
            })
            .await
            .unwrap();
            ws.send(Message::Text(r#"{"type":"cards","cards":[]}"#.into()))
                .await
                .unwrap();
            let _ = ws.next().await;
        });

        let ok_res = probe_worker_connectivity(&format!("http://{addr}/")).await;
        server.await.unwrap();
        assert!(ok_res.ok, "expected probe ok, got {ok_res:?}");
        assert_eq!(ok_res.mode, "custom_worker");
        assert_eq!(ok_res.worker, format!("http://{addr}"));
        assert!(ok_res.rtt_ms.is_some());
        assert!(ok_res.message.contains("连通正常"));
        assert_eq!(
            captured_uri.lock().unwrap().as_str(),
            "/group/00000000000000000000000000000000?device_id=strata-probe&role=client"
        );

        let bad_url = probe_worker_connectivity("http://example.org/bad").await;
        assert!(!bad_url.ok);
        assert_eq!(bad_url.mode, "custom_worker");
        assert!(bad_url.rtt_ms.is_none());
        assert!(bad_url.message.contains("Worker 地址格式无效"));

        let hint = format_connect_error(
            &tokio_tungstenite::tungstenite::Error::Io(std::io::Error::new(
                std::io::ErrorKind::TimedOut,
                "timed out",
            )),
            "wss://demo.workers.dev/group/00000000000000000000000000000000?device_id=strata-probe&role=client",
        );
        assert!(
            hint.contains("国内直连 *.workers.dev 容易被阻断，建议在 Cloudflare 绑定自定义域名"),
            "missing workers.dev hint: {hint}"
        );

        let bad_workers_dev = probe_worker_connectivity("http://demo.workers.dev").await;
        assert!(!bad_workers_dev.ok);
        assert!(bad_workers_dev
            .message
            .contains("国内直连 *.workers.dev 容易被阻断，建议在 Cloudflare 绑定自定义域名"));
    }

    async fn accept_mock_mqtt(
        listener: &TcpListener,
    ) -> WebSocketStream<TcpStream> {
        use tokio_tungstenite::accept_hdr_async;
        use tokio_tungstenite::tungstenite::handshake::server::{Request, Response};

        let (stream, _) = listener.accept().await.unwrap();
        let mut ws = accept_hdr_async(stream, |_req: &Request, mut resp: Response| {
            resp.headers_mut()
                .insert("Sec-WebSocket-Protocol", HeaderValue::from_static("mqtt"));
            Ok(resp)
        })
        .await
        .unwrap();

        let Some(Ok(Message::Binary(conn))) = ws.next().await else {
            panic!("expected MQTT CONNECT");
        };
        assert_eq!(conn[0], 0x10);
        ws.send(Message::Binary(vec![0x20, 2, 0, 0])).await.unwrap();

        let mut subs = 0u8;
        while subs < 2 {
            let Some(Ok(Message::Binary(raw))) = ws.next().await else {
                panic!("expected MQTT SUBSCRIBE");
            };
            if raw.first().copied() == Some(0x82) {
                let mut idx = 1usize;
                while idx < raw.len() && (raw[idx] & 0x80) != 0 {
                    idx += 1;
                }
                idx += 1;
                if idx + 2 <= raw.len() {
                    subs += 1;
                    ws.send(Message::Binary(vec![0x90, 3, raw[idx], raw[idx + 1], 0]))
                        .await
                        .unwrap();
                }
            }
        }
        ws
    }

    async fn next_mqtt_publish(
        ws: &mut WebSocketStream<TcpStream>,
    ) -> (String, Vec<u8>) {
        use lumadesk_proto::signaling::mqtt311::{self, MqttPacket};
        loop {
            let raw = match ws.next().await.unwrap().unwrap() {
                Message::Binary(b) => b,
                other => panic!("unexpected WS frame: {other:?}"),
            };
            for pkt in mqtt311::parse_packets(&raw) {
                match pkt {
                    MqttPacket::Other(0xC0) => {
                        ws.send(Message::Binary(vec![0xD0, 0])).await.unwrap();
                    }
                    MqttPacket::Publish { topic, payload } => return (topic, payload),
                    _ => {}
                }
            }
        }
    }

    async fn send_mqtt_publish(
        ws: &mut WebSocketStream<TcpStream>,
        topic: &str,
        payload: &[u8],
    ) {
        use lumadesk_proto::signaling::mqtt311;
        ws.send(Message::Binary(mqtt311::build_publish(topic, payload, false)))
            .await
            .unwrap();
    }

    #[test]
    fn default_hub_configures_dual_public_mqtt_brokers() {
        let room = "e".repeat(32);
        let hub = GroupHubClient::new("", &room, "host", Role::Host).unwrap();
        assert_eq!(
            hub.endpoints,
            vec![
                "wss://broker.emqx.io:8084/mqtt".to_string(),
                "wss://broker.hivemq.com:8884/mqtt".to_string(),
            ]
        );
        assert!(hub.mqtt.is_some());
    }

    #[tokio::test]
    async fn dual_active_failover_connects_and_operates_when_primary_broker_is_dead() {
        tokio::time::timeout(Duration::from_secs(6), async {
            let dead = TcpListener::bind("127.0.0.1:0").await.unwrap();
            let dead_ep = format!("ws://{}", dead.local_addr().unwrap());
            drop(dead);

            let live = TcpListener::bind("127.0.0.1:0").await.unwrap();
            let live_ep = format!("ws://{}", live.local_addr().unwrap());
            let room = "a".repeat(32);
            let hub = GroupHubClient::mqtt_multi_for_test(vec![dead_ep, live_ep], &room, "ctrl");
            let (commands, rx) = mpsc::channel(16);
            let (tx, mut events) = mpsc::channel(32);
            let worker = tokio::spawn(hub.run(rx, tx));

            let mut sock = accept_mock_mqtt(&live).await;
            let mut saw_connected = false;
            let mut saw_cards = false;
            while !(saw_connected && saw_cards) {
                match events.recv().await.unwrap() {
                    HubEvent::Connected => saw_connected = true,
                    HubEvent::Cards { cards } if cards.is_empty() => saw_cards = true,
                    HubEvent::ConnectError { .. } if !saw_connected => {}
                    other => panic!("unexpected startup event: {other:?}"),
                }
            }

            // Publish card + RtcSignal -> must land on live Broker B
            commands
                .send(HubCommand::UpsertCard {
                    ciphertext: "ctrl-card-b".into(),
                })
                .await
                .unwrap();
            let (topic, payload) = next_mqtt_publish(&mut sock).await;
            assert_eq!(topic, format!("strata/group/v1/{room}/card/ctrl"));
            let card: CardRecord = serde_json::from_slice(&payload).unwrap();
            assert_eq!(card.ciphertext, "ctrl-card-b");

            commands
                .send(HubCommand::RtcSignal {
                    target_device_id: "host".into(),
                    session_id: "sess1".into(),
                    ciphertext: "offer-1".into(),
                })
                .await
                .unwrap();
            let (sig_topic, sig_payload) = next_mqtt_publish(&mut sock).await;
            assert_eq!(sig_topic, format!("strata/group/v1/{room}/rtc/host"));
            let sig_ev: HubEvent = serde_json::from_slice(&sig_payload).unwrap();
            assert!(matches!(
                sig_ev,
                HubEvent::RtcSignal {
                    ref ciphertext, ..
                } if ciphertext == "offer-1"
            ));

            // Receive peer card & signal from Broker B
            let peer_card = serde_json::to_vec(&CardRecord {
                device_id: "host".into(),
                ciphertext: "host-card".into(),
                updated_at: u64::MAX / 2,
                online: true,
            })
            .unwrap();
            send_mqtt_publish(&mut sock, &format!("strata/group/v1/{room}/card/host"), &peer_card)
                .await;
            assert!(matches!(
                events.recv().await.unwrap(),
                HubEvent::CardUpdated(c) if c.device_id == "host" && c.online
            ));

            let answer = serde_json::to_vec(&HubEvent::RtcSignal {
                device_id: "host".into(),
                target_device_id: "ctrl".into(),
                session_id: "sess1".into(),
                ciphertext: "answer-1".into(),
            })
            .unwrap();
            send_mqtt_publish(&mut sock, &format!("strata/group/v1/{room}/rtc/ctrl"), &answer)
                .await;
            assert!(matches!(
                events.recv().await.unwrap(),
                HubEvent::RtcSignal { ref ciphertext, .. } if ciphertext == "answer-1"
            ));

            // Let dead Broker A retry (>600ms) while Broker B stays up: must NOT emit Disconnected or ConnectError
            tokio::time::sleep(Duration::from_millis(650)).await;
            while let Ok(ev) = events.try_recv() {
                assert!(
                    !matches!(ev, HubEvent::Disconnected | HubEvent::ConnectError { .. }),
                    "must not emit false Disconnected/ConnectError while Broker B is alive: {ev:?}"
                );
            }

            drop(commands);
            worker.await.unwrap();
        })
        .await
        .unwrap();
    }

    #[tokio::test]
    async fn dual_active_deduplicates_identical_rtc_signals_across_brokers() {
        tokio::time::timeout(Duration::from_secs(6), async {
            let l_a = TcpListener::bind("127.0.0.1:0").await.unwrap();
            let l_b = TcpListener::bind("127.0.0.1:0").await.unwrap();
            let ep_a = format!("ws://{}", l_a.local_addr().unwrap());
            let ep_b = format!("ws://{}", l_b.local_addr().unwrap());
            let room = "b".repeat(32);

            let hub = GroupHubClient::mqtt_multi_for_test(vec![ep_a, ep_b], &room, "ctrl");
            let (commands, rx) = mpsc::channel(16);
            let (tx, mut events) = mpsc::channel(32);
            let worker = tokio::spawn(hub.run(rx, tx));

            let (mut sock_a, mut sock_b) = tokio::join!(accept_mock_mqtt(&l_a), accept_mock_mqtt(&l_b));
            assert!(matches!(events.recv().await.unwrap(), HubEvent::Connected));
            assert!(matches!(events.recv().await.unwrap(), HubEvent::Cards { .. }));

            // Both brokers deliver the exact same RtcSignal
            let dup_payload = serde_json::to_vec(&HubEvent::RtcSignal {
                device_id: "host".into(),
                target_device_id: "ctrl".into(),
                session_id: "sess99".into(),
                ciphertext: "same-answer".into(),
            })
            .unwrap();
            let rtc_topic = format!("strata/group/v1/{room}/rtc/ctrl");
            send_mqtt_publish(&mut sock_a, &rtc_topic, &dup_payload).await;
            send_mqtt_publish(&mut sock_b, &rtc_topic, &dup_payload).await;

            // Sentinel delivered after both duplicates
            let sentinel_payload = serde_json::to_vec(&HubEvent::RtcSignal {
                device_id: "host".into(),
                target_device_id: "ctrl".into(),
                session_id: "sess99".into(),
                ciphertext: "sentinel-answer".into(),
            })
            .unwrap();
            tokio::time::sleep(Duration::from_millis(50)).await;
            send_mqtt_publish(&mut sock_b, &rtc_topic, &sentinel_payload).await;

            let mut received = Vec::new();
            while let Some(ev) = events.recv().await {
                if let HubEvent::RtcSignal { ciphertext, .. } = ev {
                    let done = ciphertext == "sentinel-answer";
                    received.push(ciphertext);
                    if done {
                        break;
                    }
                }
            }
            assert_eq!(received, vec!["same-answer", "sentinel-answer"]);

            drop(commands);
            worker.await.unwrap();
        })
        .await
        .unwrap();
    }

    #[tokio::test]
    async fn dual_active_prevents_split_brain_presence_and_stale_card_overwrite() {
        tokio::time::timeout(Duration::from_secs(6), async {
            let l_a = TcpListener::bind("127.0.0.1:0").await.unwrap();
            let l_b = TcpListener::bind("127.0.0.1:0").await.unwrap();
            let ep_a = format!("ws://{}", l_a.local_addr().unwrap());
            let ep_b = format!("ws://{}", l_b.local_addr().unwrap());
            let room = "c".repeat(32);

            let hub = GroupHubClient::mqtt_multi_for_test(vec![ep_a, ep_b], &room, "ctrl");
            let (commands, rx) = mpsc::channel(16);
            let (tx, mut events) = mpsc::channel(32);
            let worker = tokio::spawn(hub.run(rx, tx));

            let (mut sock_a, mut sock_b) = tokio::join!(accept_mock_mqtt(&l_a), accept_mock_mqtt(&l_b));
            assert!(matches!(events.recv().await.unwrap(), HubEvent::Connected));
            assert!(matches!(events.recv().await.unwrap(), HubEvent::Cards { .. }));

            let now_ms = std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH)
                .unwrap()
                .as_millis() as u64;
            let card_topic = format!("strata/group/v1/{room}/card/host");
            let fresh_a = serde_json::to_vec(&CardRecord {
                device_id: "host".into(),
                ciphertext: "fresh-v2".into(),
                updated_at: now_ms,
                online: true,
            })
            .unwrap();
            let fresh_b = serde_json::to_vec(&CardRecord {
                device_id: "host".into(),
                ciphertext: "fresh-v2".into(),
                updated_at: now_ms + 10,
                online: true,
            })
            .unwrap();
            send_mqtt_publish(&mut sock_a, &card_topic, &fresh_a).await;
            send_mqtt_publish(&mut sock_b, &card_topic, &fresh_b).await;

            assert!(matches!(
                events.recv().await.unwrap(),
                HubEvent::CardUpdated(c) if c.device_id == "host" && c.online
            ));
            assert!(matches!(
                events.recv().await.unwrap(),
                HubEvent::CardUpdated(c) if c.device_id == "host" && c.online
            ));

            // Broker A drops while Broker B stays up: must NOT mark peer offline or hub disconnected
            drop(sock_a);
            let mut sock_a2 = accept_mock_mqtt(&l_a).await;
            // Broker A delivers a stale expired card on reconnect; Broker B still sees host online
            let stale_a = serde_json::to_vec(&CardRecord {
                device_id: "host".into(),
                ciphertext: "stale-v1".into(),
                updated_at: 1,
                online: false,
            })
            .unwrap();
            send_mqtt_publish(&mut sock_a2, &card_topic, &stale_a).await;

            let ev = events.recv().await.unwrap();
            assert!(
                matches!(ev, HubEvent::CardUpdated(ref c) if c.ciphertext == "fresh-v2" && c.online),
                "stale card from Broker A must not overwrite fresh card or online status from Broker B: {ev:?}"
            );

            drop(sock_a2);
            drop(sock_b);
            drop(commands);
            worker.await.unwrap();
        })
        .await
        .unwrap();

        // Direct unit test of DualMuxState Presence aggregation across brokers
        let mut mux = DualMuxState::new(2);
        assert_eq!(mux.handle_broker_event(0, HubEvent::Connected).len(), 1);
        assert!(mux.handle_broker_event(1, HubEvent::Connected).is_empty());

        let card_a = CardRecord {
            device_id: "peer1".into(),
            ciphertext: "v1".into(),
            updated_at: 100,
            online: true,
        };
        let card_b = CardRecord {
            device_id: "peer1".into(),
            ciphertext: "v2".into(),
            updated_at: 200,
            online: true,
        };
        let _ = mux.handle_broker_event(0, HubEvent::CardUpdated(card_a));
        let _ = mux.handle_broker_event(1, HubEvent::CardUpdated(card_b));

        // Broker 0 marks peer1 offline while Broker 1 still sees peer1 online -> suppressed!
        assert!(mux
            .handle_broker_event(
                0,
                HubEvent::Presence {
                    device_id: "peer1".into(),
                    online: false,
                },
            )
            .is_empty());

        // Broker 1 ALSO marks peer1 offline -> now emitted!
        let evs = mux.handle_broker_event(
            1,
            HubEvent::Presence {
                device_id: "peer1".into(),
                online: false,
            },
        );
        assert!(matches!(
            evs.as_slice(),
            [HubEvent::Presence { device_id, online: false }] if device_id == "peer1"
        ));

        // CardRemoved deduplicates across both brokers
        let rem0 = mux.handle_broker_event(
            0,
            HubEvent::CardRemoved {
                device_id: "peer1".into(),
            },
        );
        assert_eq!(rem0.len(), 1);
        assert!(mux
            .handle_broker_event(
                1,
                HubEvent::CardRemoved {
                    device_id: "peer1".into(),
                },
            )
            .is_empty());
    }

    #[tokio::test]
    async fn parallel_probe_succeeds_on_healthy_broker_and_errors_include_hostnames() {
        let dead = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let dead_ep = format!("ws://{}", dead.local_addr().unwrap());
        drop(dead);

        let live = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let live_addr = live.local_addr().unwrap();
        let live_ep = format!("ws://{live_addr}");

        let server = tokio::spawn(async move {
            use tokio_tungstenite::accept_hdr_async;
            use tokio_tungstenite::tungstenite::handshake::server::{Request, Response};

            let (stream, _) = live.accept().await.unwrap();
            let mut ws = accept_hdr_async(stream, |_req: &Request, mut resp: Response| {
                resp.headers_mut()
                    .insert("Sec-WebSocket-Protocol", HeaderValue::from_static("mqtt"));
                Ok(resp)
            })
            .await
            .unwrap();
            let _ = ws.next().await;
            ws.send(Message::Binary(vec![0x20, 2, 0, 0])).await.unwrap();
            let _ = ws.next().await;
        });

        let res = probe_endpoints_parallel(
            &[dead_ep, live_ep],
            true,
            GroupHubClient::tls_config(),
        )
        .await;
        server.await.unwrap();
        let (host, rtt_ms, _rtt_int) = res.expect("parallel probe must succeed via live broker");
        assert_eq!(host, "127.0.0.1");
        assert!(rtt_ms >= 0.0);

        let reset_err = tokio_tungstenite::tungstenite::Error::Io(std::io::Error::new(
            std::io::ErrorKind::ConnectionReset,
            "reset by peer",
        ));
        let worker_msg = format_connect_error(&reset_err, "wss://edge.workers.dev/group/x");
        assert!(worker_msg.contains("edge.workers.dev"));
        assert!(worker_msg.contains("*.workers.dev"));

        let mqtt_msg = format_connect_error(&reset_err, "wss://broker.emqx.io:8084/mqtt");
        assert!(mqtt_msg.contains("broker.emqx.io"));
        assert!(mqtt_msg.contains("公共信令节点"));

        let timeout_msg = format_timeout_error("wss://broker.hivemq.com:8884/mqtt", 6);
        assert!(timeout_msg.contains("broker.hivemq.com"));
        assert!(timeout_msg.contains("6 秒"));
    }
}
