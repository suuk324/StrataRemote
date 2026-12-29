use std::collections::VecDeque;
use std::net::{SocketAddr, SocketAddrV4};
use std::sync::Arc;
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use aes_gcm::{
    aead::{Aead, KeyInit, Payload},
    Aes256Gcm, Nonce,
};
use anyhow::{anyhow, ensure, Context, Result};
use base64::{engine::general_purpose::STANDARD, Engine as _};
use futures_util::{stream::FuturesUnordered, SinkExt, StreamExt};
use lumadesk_proto::{
    crypto::{derive_v5_pin_key, random_bytes, verify_ed25519_bytes, HostIdentity},
    signaling::{
        is_default_public_mqtt_url, mqtt311, normalize_default_mqtt_url, DEFAULT_EMQX_WSS_URL,
        DEFAULT_PUBLIC_MQTT_BROKERS,
    },
};
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use tokio::net::TcpStream;
use tokio::sync::{mpsc, oneshot, watch};
use tokio_tungstenite::{
    tungstenite::{
        client::IntoClientRequest,
        http::{HeaderValue, Uri},
        Message,
    },
    MaybeTlsStream, WebSocketStream,
};
use zeroize::Zeroizing;

use super::{
    nat::{probe_default_nat, probe_nat, DirectPath, PunchCoordinator, LONG_PUNCH_WINDOW},
    relay::{ConnectionPath, HotUpgradeController, MigratingRoute, TurnNode, TurnTransportRace},
    session::{Role as SessionRole, Route, Session},
    signal::{
        Candidates, Mapping, NatProfile, PendingOffer, PunchUpdate, StreamProfile, V5Signal,
    },
    udp::{DualUdp, NetworkInventory},
};

const MAX_SIGNAL_ROOM_BYTES: usize = 8192;
const ASSIST_ENVELOPE_MAX_AGE_SECS: u64 = 60;

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum AssistRole {
    Host,
    Controller,
}

impl AssistRole {
    pub const fn as_str(self) -> &'static str {
        match self {
            Self::Host => "host",
            Self::Controller => "controller",
        }
    }
}

#[derive(Clone, Debug, Eq, PartialEq)]
pub enum AssistSignaling {
    /// Cloudflare Worker `SignalRoom` WebSocket origin (e.g. `wss://...` or `ws://127.0.0.1:...`).
    Worker(String),
    /// Public or custom MQTT-over-WSS broker (empty defaults to `DEFAULT_EMQX_WSS_URL`).
    Emqx(String),
}

impl Default for AssistSignaling {
    fn default() -> Self {
        Self::Emqx(DEFAULT_EMQX_WSS_URL.into())
    }
}

#[derive(Clone, Debug, Deserialize, Serialize)]
pub struct AssistSignalEnvelope {
    pub v: u32,
    pub ts: u64,
    pub seq: u64,
    pub sender: String,
    pub session: String,
    pub ct_b64: String,
    pub sig_b64: String,
}

pub fn valid_device_code(code: &str) -> bool {
    code.len() == 9 && code.bytes().all(|byte| byte.is_ascii_digit())
}

pub fn valid_assist_id(id: &str) -> bool {
    (1..=128).contains(&id.len())
        && id
            .bytes()
            .all(|byte| byte.is_ascii_alphanumeric() || matches!(byte, b'_' | b'-'))
}

/// Derives the 24-hex-char hidden signaling room ID from the 9-digit device code without
/// leaking the plaintext device code on the wire or in Worker/MQTT paths.
pub fn assist_room_id(device_code: &str) -> Result<String> {
    ensure!(
        valid_device_code(device_code),
        "device code must be 9 digits"
    );
    let mut hasher = Sha256::new();
    hasher.update(b"strata-v5-assist-room-v1:");
    hasher.update(device_code.as_bytes());
    let digest = hasher.finalize();
    Ok(hex::encode(&digest[..12]))
}

pub fn assist_mqtt_topics(room_id: &str) -> Result<(String, String)> {
    ensure!(
        room_id.len() == 24
            && room_id
                .bytes()
                .all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b)),
        "invalid assist room ID"
    );
    Ok((
        format!("strata/assist/v1/{room_id}/c2h"),
        format!("strata/assist/v1/{room_id}/h2c"),
    ))
}

pub fn assist_worker_room_url(worker_url: &str, room_id: &str) -> Result<String> {
    ensure!(
        room_id.len() == 24
            && room_id
                .bytes()
                .all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b)),
        "invalid assist room ID"
    );
    let uri: Uri = worker_url.trim().parse().context("invalid signaling URL")?;
    let authority = uri.authority().context("signaling URL missing host")?;
    ensure!(
        !authority.as_str().contains('@'),
        "signaling URL must not contain userinfo"
    );
    let scheme = match uri.scheme_str() {
        Some("https" | "wss") => "wss",
        Some("http" | "ws")
            if matches!(authority.host(), "localhost" | "127.0.0.1" | "[::1]") =>
        {
            "ws"
        }
        _ => anyhow::bail!("signaling URL must use TLS"),
    };
    let base_path = uri.path().trim_end_matches('/');
    let query = uri
        .query()
        .map(|q| format!("?{q}"))
        .unwrap_or_default();
    Ok(format!("{scheme}://{authority}{base_path}/{room_id}{query}"))
}

pub fn assist_pin_salt(device_code: &str) -> [u8; 16] {
    let mut hasher = Sha256::new();
    hasher.update(b"strata-v5-assist-pin-salt-v1:");
    hasher.update(device_code.as_bytes());
    hasher.finalize()[..16]
        .try_into()
        .expect("16-byte assist PIN salt")
}

#[derive(Clone)]
pub struct AssistPinKey(Zeroizing<[u8; 32]>);

impl AssistPinKey {
    pub fn derive(device_code: &str, pin: &str) -> Result<Self> {
        ensure!(
            valid_device_code(device_code),
            "device code must be 9 digits"
        );
        let salt = assist_pin_salt(device_code);
        let key = Zeroizing::new(derive_v5_pin_key(pin.trim(), &salt)?);
        Ok(Self(key))
    }

    fn cipher(&self) -> Aes256Gcm {
        Aes256Gcm::new_from_slice(self.0.as_ref()).expect("32-byte AES-256 key")
    }

    fn aad(ts: u64, seq: u64, sender: &str, session: &str) -> String {
        format!("strata-v5-assist-v2:{ts}:{seq}:{sender}:{session}")
    }

    pub fn seal(
        &self,
        sender: AssistRole,
        session_hex: &str,
        signal: &V5Signal,
        host_identity: Option<&HostIdentity>,
    ) -> Result<AssistSignalEnvelope> {
        let ts = now_unix();
        let seq = u64::from_le_bytes(random_bytes::<8>()) | 1;
        let nonce = random_bytes::<12>();
        let plaintext = Zeroizing::new(serde_json::to_vec(signal)?);
        let aad = Self::aad(ts, seq, sender.as_str(), session_hex);
        let ct = self
            .cipher()
            .encrypt(
                Nonce::from_slice(&nonce),
                Payload {
                    msg: &plaintext,
                    aad: aad.as_bytes(),
                },
            )
            .map_err(|_| anyhow!("assist AES-256-GCM encryption failed"))?;
        let mut raw = Vec::with_capacity(12 + ct.len());
        raw.extend_from_slice(&nonce);
        raw.extend_from_slice(&ct);
        let sig_b64 = match sender {
            AssistRole::Host => {
                let id = host_identity.context("host identity required to sign assist envelope")?;
                STANDARD.encode(id.sign_bytes(&raw))
            }
            AssistRole::Controller => String::new(),
        };
        let env = AssistSignalEnvelope {
            v: 2,
            ts,
            seq,
            sender: sender.as_str().into(),
            session: session_hex.into(),
            ct_b64: STANDARD.encode(&raw),
            sig_b64,
        };
        ensure!(
            serde_json::to_vec(&env)?.len() <= MAX_SIGNAL_ROOM_BYTES,
            "assist signaling envelope exceeds SignalRoom limit"
        );
        Ok(env)
    }

    fn verify_host_signature(
        env: &AssistSignalEnvelope,
        raw: &[u8],
        host_key: &[u8; 32],
    ) -> Result<()> {
        let sig: [u8; 64] = STANDARD
            .decode(&env.sig_b64)?
            .try_into()
            .map_err(|_| anyhow!("invalid assist Ed25519 signature length"))?;
        verify_ed25519_bytes(host_key, raw, &sig)?;
        Ok(())
    }

    pub fn open(
        &self,
        expected_sender: AssistRole,
        expected_session: Option<&str>,
        env: &AssistSignalEnvelope,
        max_age_secs: u64,
    ) -> Result<V5Signal> {
        ensure!(env.v == 2, "unsupported assist envelope version");
        ensure!(
            now_unix().abs_diff(env.ts) <= max_age_secs,
            "assist signaling envelope expired"
        );
        ensure!(
            env.sender == expected_sender.as_str(),
            "unexpected assist envelope sender"
        );
        if let Some(session) = expected_session {
            ensure!(env.session == session, "assist envelope session mismatch");
        }
        ensure!(
            (expected_sender == AssistRole::Host) == !env.sig_b64.is_empty(),
            "invalid assist envelope role signature presence"
        );
        let raw = STANDARD.decode(&env.ct_b64)?;
        ensure!(raw.len() >= 28, "truncated assist envelope");
        let (nonce, ct) = raw.split_at(12);
        let aad = Self::aad(env.ts, env.seq, &env.sender, &env.session);
        let plaintext = Zeroizing::new(
            self.cipher()
                .decrypt(
                    Nonce::from_slice(nonce),
                    Payload {
                        msg: ct,
                        aad: aad.as_bytes(),
                    },
                )
                .map_err(|_| anyhow!("assist envelope authentication failed"))?,
        );
        let signal: V5Signal = serde_json::from_slice(&plaintext)?;
        if expected_sender == AssistRole::Host {
            if let V5Signal::SessionAnswer(ref answer) = signal {
                Self::verify_host_signature(env, &raw, &answer.host_ed25519_pub)?;
            }
        }
        Ok(signal)
    }
}

#[derive(Clone)]
enum TransportKind {
    Worker,
    Mqtt {
        publish_topic: String,
        subscribe_topic: String,
    },
}

struct SingleRoomConnection {
    socket: WebSocketStream<MaybeTlsStream<TcpStream>>,
    kind: TransportKind,
    buffered: VecDeque<AssistSignalEnvelope>,
    pending_pong: Option<Vec<u8>>,
}

enum MultiClientCmd {
    SendEnvelope(AssistSignalEnvelope, oneshot::Sender<Result<()>>),
    SendKeepalive(oneshot::Sender<Result<()>>),
}

enum MultiWorkerMsg {
    Connected(usize),
    ConnectFailed(usize, String),
    Envelope(AssistSignalEnvelope),
    Disconnected(usize, String),
}

enum MultiWorkerCmd {
    SendEnvelope(AssistSignalEnvelope, oneshot::Sender<Result<()>>),
    SendKeepalive(oneshot::Sender<Result<()>>),
}

struct MultiRoomConnection {
    cmd_tx: mpsc::Sender<MultiClientCmd>,
    ev_rx: mpsc::Receiver<Result<AssistSignalEnvelope>>,
    _driver: AbortOnDrop,
}

pub struct AssistRoomClient {
    inner: AssistRoomInner,
}

enum AssistRoomInner {
    Single(SingleRoomConnection),
    Multi(MultiRoomConnection),
}

fn resolve_assist_mqtt_endpoints(url: &str) -> Vec<String> {
    let normalized = normalize_default_mqtt_url(url);
    if is_default_public_mqtt_url(normalized) {
        DEFAULT_PUBLIC_MQTT_BROKERS
            .iter()
            .map(|s| (*s).to_owned())
            .collect()
    } else {
        vec![normalized.to_owned()]
    }
}

fn assist_envelope_dedup_hash(env: &AssistSignalEnvelope) -> [u8; 32] {
    let mut hasher = Sha256::new();
    hasher.update(env.ts.to_le_bytes());
    hasher.update(env.seq.to_le_bytes());
    for part in [&env.sender, &env.session, &env.ct_b64] {
        hasher.update((part.len() as u64).to_le_bytes());
        hasher.update(part.as_bytes());
    }
    hasher.finalize().into()
}

#[allow(deprecated)] // Explicitly uses ring TLS provider without process-global state.
fn rustls_connector() -> tokio_tungstenite::Connector {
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
    tokio_tungstenite::Connector::Rustls(Arc::new(config))
}

impl SingleRoomConnection {
    async fn connect(endpoint: &str, kind: TransportKind, role: AssistRole) -> Result<Self> {
        let mut request = endpoint.into_client_request()?;
        match kind {
            TransportKind::Worker => {
                let header = match role {
                    AssistRole::Host => "host",
                    AssistRole::Controller => "client",
                };
                request
                    .headers_mut()
                    .insert("X-Strata-Signal-Role", HeaderValue::from_static(header));
            }
            TransportKind::Mqtt { .. } => {
                request
                    .headers_mut()
                    .insert("Sec-WebSocket-Protocol", HeaderValue::from_static("mqtt"));
            }
        }

        let (mut socket, _) = tokio::time::timeout(
            Duration::from_secs(10),
            tokio_tungstenite::connect_async_tls_with_config(
                request,
                None,
                false,
                Some(rustls_connector()),
            ),
        )
        .await
        .map_err(|_| anyhow!("assist signaling connect timeout ({endpoint})"))??;

        let mut buffered = VecDeque::new();
        if let TransportKind::Mqtt {
            ref subscribe_topic,
            ..
        } = kind
        {
            let nonce: [u8; 4] = random_bytes();
            let client_id = format!(
                "strata-assist-{}-{:02x}{:02x}{:02x}{:02x}",
                role.as_str(),
                nonce[0],
                nonce[1],
                nonce[2],
                nonce[3]
            );
            socket
                .send(Message::Binary(mqtt311::build_connect(&client_id)))
                .await?;
            match tokio::time::timeout(Duration::from_secs(6), socket.next()).await {
                Ok(Some(Ok(Message::Binary(ack)))) if ack.as_slice() == [0x20, 0x02, 0, 0] => {}
                _ => return Err(anyhow!("assist MQTT CONNACK failed ({endpoint})")),
            }
            socket
                .send(Message::Binary(mqtt311::build_subscribe(1, subscribe_topic)))
                .await?;
            let suback_deadline = tokio::time::Instant::now() + Duration::from_secs(5);
            let mut subacked = false;
            while !subacked {
                let rem = suback_deadline.saturating_duration_since(tokio::time::Instant::now());
                ensure!(!rem.is_zero(), "assist MQTT SUBACK timeout ({endpoint})");
                let frame = tokio::time::timeout(rem, socket.next())
                    .await
                    .map_err(|_| anyhow!("assist MQTT SUBACK timeout ({endpoint})"))?
                    .context("assist MQTT closed before SUBACK")??;
                if let Message::Binary(raw) = frame {
                    for pkt in mqtt311::parse_packets(&raw) {
                        match pkt {
                            mqtt311::MqttPacket::SubAck { packet_id: 1 } => subacked = true,
                            mqtt311::MqttPacket::SubRejected { packet_id: 1 } => {
                                anyhow::bail!("远程协助 MQTT 订阅被拒绝或应答无效");
                            }
                            mqtt311::MqttPacket::Publish { topic, payload }
                                if topic == *subscribe_topic =>
                            {
                                if payload.len() <= MAX_SIGNAL_ROOM_BYTES {
                                    if let Ok(env) =
                                        serde_json::from_slice::<AssistSignalEnvelope>(&payload)
                                    {
                                        buffered.push_back(env);
                                    }
                                }
                            }
                            _ => {}
                        }
                    }
                }
            }
        }

        Ok(Self {
            socket,
            kind,
            buffered,
            pending_pong: None,
        })
    }

    async fn send_envelope(&mut self, env: &AssistSignalEnvelope) -> Result<()> {
        let msg = match &self.kind {
            TransportKind::Worker => Message::Text(serde_json::to_string(env)?),
            TransportKind::Mqtt { publish_topic, .. } => {
                let json = serde_json::to_vec(env)?;
                Message::Binary(mqtt311::build_publish(publish_topic, &json, false))
            }
        };
        tokio::time::timeout(Duration::from_secs(4), self.socket.send(msg)).await??;
        Ok(())
    }

    async fn send_keepalive(&mut self) -> Result<()> {
        ensure!(
            self.pending_pong.is_none(),
            "assist signaling keepalive timed out"
        );
        let (msg, expected) = match &self.kind {
            TransportKind::Worker => {
                let challenge = lumadesk_proto::crypto::random_bytes::<8>().to_vec();
                (Message::Ping(challenge.clone()), challenge)
            }
            TransportKind::Mqtt { .. } => {
                (Message::Binary(mqtt311::build_pingreq().to_vec()), Vec::new())
            }
        };
        tokio::time::timeout(Duration::from_secs(4), self.socket.send(msg)).await??;
        self.pending_pong = Some(expected);
        Ok(())
    }

    async fn recv_envelope(&mut self) -> Result<AssistSignalEnvelope> {
        loop {
            if let Some(env) = self.buffered.pop_front() {
                return Ok(env);
            }
            let frame = self
                .socket
                .next()
                .await
                .context("assist signaling stream closed")??;
            match (&self.kind, frame) {
                (TransportKind::Worker, Message::Text(text)) => {
                    if text.len() <= MAX_SIGNAL_ROOM_BYTES {
                        if let Ok(env) = serde_json::from_str::<AssistSignalEnvelope>(&text) {
                            return Ok(env);
                        }
                    }
                }
                (
                    TransportKind::Mqtt {
                        subscribe_topic, ..
                    },
                    Message::Binary(raw),
                ) => {
                    for pkt in mqtt311::parse_packets(&raw) {
                        if matches!(pkt, mqtt311::MqttPacket::PingResp) {
                            self.pending_pong = None;
                        }
                        if let mqtt311::MqttPacket::Publish { topic, payload } = pkt {
                            if topic == *subscribe_topic
                                && payload.len() <= MAX_SIGNAL_ROOM_BYTES
                            {
                                if let Ok(env) =
                                    serde_json::from_slice::<AssistSignalEnvelope>(&payload)
                                {
                                    self.buffered.push_back(env);
                                }
                            }
                        }
                    }
                }
                (TransportKind::Worker, Message::Pong(payload))
                    if self.pending_pong.as_deref() == Some(payload.as_slice()) =>
                {
                    self.pending_pong = None;
                }
                (_, Message::Ping(p)) => {
                    tokio::time::timeout(
                        Duration::from_secs(4),
                        self.socket.send(Message::Pong(p)),
                    )
                    .await??;
                }
                (_, Message::Close(_)) => anyhow::bail!("assist signaling closed by peer"),
                _ => {}
            }
        }
    }
}

async fn run_multi_broker_worker(
    idx: usize,
    endpoint: String,
    kind: TransportKind,
    role: AssistRole,
    mut cmd_rx: mpsc::Receiver<MultiWorkerCmd>,
    msg_tx: mpsc::Sender<MultiWorkerMsg>,
) {
    let mut backoff = Duration::from_secs(3);
    loop {
        let connect_fut = SingleRoomConnection::connect(&endpoint, kind.clone(), role);
        tokio::pin!(connect_fut);
        let conn = loop {
            tokio::select! {
                res = &mut connect_fut => break res,
                cmd = cmd_rx.recv() => match cmd {
                    Some(MultiWorkerCmd::SendEnvelope(_, reply)) => {
                        let _ = reply.send(Err(anyhow!("assist broker not connected yet")));
                    }
                    Some(MultiWorkerCmd::SendKeepalive(reply)) => {
                        let _ = reply.send(Err(anyhow!("assist broker not connected yet")));
                    }
                    None => return,
                }
            }
        };

        let mut conn = match conn {
            Ok(mut conn) => {
                backoff = Duration::from_secs(3);
                if msg_tx.send(MultiWorkerMsg::Connected(idx)).await.is_err() {
                    return;
                }
                while let Some(env) = conn.buffered.pop_front() {
                    if msg_tx.send(MultiWorkerMsg::Envelope(env)).await.is_err() {
                        return;
                    }
                }
                conn
            }
            Err(err) => {
                let _ = msg_tx
                    .send(MultiWorkerMsg::ConnectFailed(idx, format!("{err:#}")))
                    .await;
                if role == AssistRole::Controller {
                    return;
                }
                let sleep = tokio::time::sleep(backoff);
                tokio::pin!(sleep);
                loop {
                    tokio::select! {
                        _ = &mut sleep => break,
                        cmd = cmd_rx.recv() => match cmd {
                            Some(MultiWorkerCmd::SendEnvelope(_, reply)) => {
                                let _ = reply.send(Err(anyhow!("assist broker offline")));
                            }
                            Some(MultiWorkerCmd::SendKeepalive(reply)) => {
                                let _ = reply.send(Err(anyhow!("assist broker offline")));
                            }
                            None => return,
                        }
                    }
                }
                backoff = (backoff * 2).min(Duration::from_secs(20));
                continue;
            }
        };

        loop {
            tokio::select! {
                cmd = cmd_rx.recv() => match cmd {
                    Some(MultiWorkerCmd::SendEnvelope(env, reply)) => {
                        let res = conn.send_envelope(&env).await;
                        let failed = res.is_err();
                        let _ = reply.send(res);
                        if failed {
                            let _ = msg_tx
                                .send(MultiWorkerMsg::Disconnected(idx, "send failed".into()))
                                .await;
                            break;
                        }
                    }
                    Some(MultiWorkerCmd::SendKeepalive(reply)) => {
                        let res = conn.send_keepalive().await;
                        let failed = res.is_err();
                        let _ = reply.send(res);
                        if failed {
                            let _ = msg_tx
                                .send(MultiWorkerMsg::Disconnected(idx, "keepalive failed".into()))
                                .await;
                            break;
                        }
                    }
                    None => return,
                },
                recv = conn.recv_envelope() => match recv {
                    Ok(env) => {
                        if msg_tx.send(MultiWorkerMsg::Envelope(env)).await.is_err() {
                            return;
                        }
                    }
                    Err(err) => {
                        let _ = msg_tx
                            .send(MultiWorkerMsg::Disconnected(idx, format!("{err:#}")))
                            .await;
                        break;
                    }
                }
            }
        }

        if role == AssistRole::Controller {
            return;
        }
        let sleep = tokio::time::sleep(backoff);
        tokio::pin!(sleep);
        loop {
            tokio::select! {
                _ = &mut sleep => break,
                cmd = cmd_rx.recv() => match cmd {
                    Some(MultiWorkerCmd::SendEnvelope(_, reply)) => {
                        let _ = reply.send(Err(anyhow!("assist broker reconnecting")));
                    }
                    Some(MultiWorkerCmd::SendKeepalive(reply)) => {
                        let _ = reply.send(Err(anyhow!("assist broker reconnecting")));
                    }
                    None => return,
                }
            }
        }
        backoff = (backoff * 2).min(Duration::from_secs(20));
    }
}

async fn fanout_worker_command(
    targets: Vec<mpsc::Sender<MultiWorkerCmd>>,
    make_cmd: impl Fn(oneshot::Sender<Result<()>>) -> MultiWorkerCmd,
    reply: oneshot::Sender<Result<()>>,
) {
    if targets.is_empty() {
        let _ = reply.send(Err(anyhow!("no assist MQTT brokers connected")));
        return;
    }
    let mut rxs = FuturesUnordered::new();
    for tx in targets {
        let (ok_tx, ok_rx) = oneshot::channel();
        if tx.try_send(make_cmd(ok_tx)).is_ok() {
            rxs.push(ok_rx);
        }
    }
    if rxs.is_empty() {
        let _ = reply.send(Err(anyhow!("assist MQTT broker command queue full")));
        return;
    }
    let mut last_err = anyhow!("assist MQTT send failed");
    // Every worker already has its own copy. A slow first socket must not
    // delay an answer that has already been sent on the other broker.
    while let Some(result) = rxs.next().await {
        match result {
            Ok(Ok(())) => {
                let _ = reply.send(Ok(()));
                return;
            }
            Ok(Err(err)) => last_err = err,
            Err(_) => {}
        }
    }
    let _ = reply.send(Err(last_err));
}

impl MultiRoomConnection {
    async fn connect(
        endpoints: Vec<String>,
        publish_topic: String,
        subscribe_topic: String,
        role: AssistRole,
    ) -> Result<Self> {
        let n = endpoints.len();
        let (cmd_tx, mut cmd_rx) = mpsc::channel::<MultiClientCmd>(32);
        let (ev_tx, ev_rx) = mpsc::channel::<Result<AssistSignalEnvelope>>(64);
        let (ready_tx, ready_rx) = oneshot::channel::<Result<()>>();

        let driver = tokio::spawn(async move {
            let mut ready_tx = Some(ready_tx);
            let mut connected = vec![false; n];
            let mut initial_settled = vec![false; n];
            let mut initial_errors: Vec<Option<String>> = vec![None; n];
            let mut worker_cmd_txs = Vec::with_capacity(n);
            let (msg_tx, mut msg_rx) = mpsc::channel::<MultiWorkerMsg>(128);
            let mut workers = tokio::task::JoinSet::new();

            let kind = TransportKind::Mqtt {
                publish_topic,
                subscribe_topic,
            };
            for (idx, endpoint) in endpoints.into_iter().enumerate() {
                let (w_tx, w_rx) = mpsc::channel(32);
                worker_cmd_txs.push(w_tx);
                workers.spawn(run_multi_broker_worker(
                    idx,
                    endpoint,
                    kind.clone(),
                    role,
                    w_rx,
                    msg_tx.clone(),
                ));
            }
            drop(msg_tx);

            let mut dedup: VecDeque<[u8; 32]> = VecDeque::with_capacity(256);
            let mut outbound_replay: VecDeque<AssistSignalEnvelope> = VecDeque::with_capacity(8);

            loop {
                tokio::select! {
                    msg = msg_rx.recv() => match msg {
                        Some(MultiWorkerMsg::Connected(idx)) => {
                            connected[idx] = true;
                            initial_settled[idx] = true;
                            if let Some(tx) = ready_tx.take() {
                                let _ = tx.send(Ok(()));
                            }
                            if role == AssistRole::Controller {
                                for env in &outbound_replay {
                                    let (ok_tx, _ok_rx) = oneshot::channel();
                                    let _ = worker_cmd_txs[idx]
                                        .try_send(MultiWorkerCmd::SendEnvelope(env.clone(), ok_tx));
                                }
                            }
                        }
                        Some(MultiWorkerMsg::ConnectFailed(idx, err))
                        | Some(MultiWorkerMsg::Disconnected(idx, err)) => {
                            connected[idx] = false;
                            initial_settled[idx] = true;
                            initial_errors[idx] = Some(err);
                            if initial_settled.iter().all(|s| *s)
                                && !connected.iter().any(|c| *c)
                            {
                                let joined = initial_errors
                                    .iter()
                                    .flatten()
                                    .cloned()
                                    .collect::<Vec<_>>()
                                    .join("; ");
                                if let Some(tx) = ready_tx.take() {
                                    let _ = tx.send(Err(anyhow!(
                                        "assist signaling failed across all brokers: {joined}"
                                    )));
                                } else {
                                    let _ = ev_tx.send(Err(anyhow!(
                                        "all assist signaling brokers disconnected: {joined}"
                                    ))).await;
                                }
                                return;
                            }
                        }
                        Some(MultiWorkerMsg::Envelope(env)) => {
                            let digest = assist_envelope_dedup_hash(&env);
                            if !dedup.contains(&digest) {
                                if dedup.len() >= 256 {
                                    dedup.pop_front();
                                }
                                dedup.push_back(digest);
                                if ev_tx.send(Ok(env)).await.is_err() {
                                    return;
                                }
                            }
                        }
                        None => return,
                    },
                    // If the first broker drops while another is handshaking,
                    // keep new commands in the bounded queue. Replay the offer
                    // before dequeuing any later controller messages.
                    cmd = cmd_rx.recv(), if connected.iter().any(|c| *c) => match cmd {
                        Some(MultiClientCmd::SendEnvelope(env, reply)) => {
                            if role == AssistRole::Controller {
                                if outbound_replay.len() >= 8 {
                                    outbound_replay.pop_front();
                                }
                                outbound_replay.push_back(env.clone());
                            }
                            let targets: Vec<_> = worker_cmd_txs
                                .iter()
                                .enumerate()
                                .filter_map(|(i, tx)| connected[i].then(|| tx.clone()))
                                .collect();
                            tokio::spawn(fanout_worker_command(
                                targets,
                                move |ok_tx| MultiWorkerCmd::SendEnvelope(env.clone(), ok_tx),
                                reply,
                            ));
                        }
                        Some(MultiClientCmd::SendKeepalive(reply)) => {
                            let targets: Vec<_> = worker_cmd_txs
                                .iter()
                                .enumerate()
                                .filter_map(|(i, tx)| connected[i].then(|| tx.clone()))
                                .collect();
                            tokio::spawn(fanout_worker_command(
                                targets,
                                MultiWorkerCmd::SendKeepalive,
                                reply,
                            ));
                        }
                        None => return,
                    }
                }
            }
        });

        let guard = AbortOnDrop(Some(driver));
        match ready_rx.await {
            Ok(Ok(())) => Ok(Self {
                cmd_tx,
                ev_rx,
                _driver: guard,
            }),
            Ok(Err(err)) => Err(err),
            Err(_) => Err(anyhow!("assist signaling driver exited during connect")),
        }
    }

    async fn send_envelope(&mut self, env: &AssistSignalEnvelope) -> Result<()> {
        let (tx, rx) = oneshot::channel();
        self.cmd_tx
            .send(MultiClientCmd::SendEnvelope(env.clone(), tx))
            .await
            .map_err(|_| anyhow!("assist signaling driver closed"))?;
        rx.await
            .map_err(|_| anyhow!("assist signaling driver closed"))?
    }

    async fn send_keepalive(&mut self) -> Result<()> {
        let (tx, rx) = oneshot::channel();
        self.cmd_tx
            .send(MultiClientCmd::SendKeepalive(tx))
            .await
            .map_err(|_| anyhow!("assist signaling driver closed"))?;
        rx.await
            .map_err(|_| anyhow!("assist signaling driver closed"))?
    }

    async fn recv_envelope(&mut self) -> Result<AssistSignalEnvelope> {
        match self.ev_rx.recv().await {
            Some(res) => res,
            None => anyhow::bail!("assist signaling stream closed"),
        }
    }
}

impl AssistRoomClient {
    pub async fn connect(
        signaling: &AssistSignaling,
        device_code: &str,
        role: AssistRole,
    ) -> Result<Self> {
        let room_id = assist_room_id(device_code)?;
        match signaling {
            AssistSignaling::Worker(base) => {
                let endpoint = assist_worker_room_url(base, &room_id)?;
                let conn =
                    SingleRoomConnection::connect(&endpoint, TransportKind::Worker, role).await?;
                Ok(Self {
                    inner: AssistRoomInner::Single(conn),
                })
            }
            AssistSignaling::Emqx(url) => {
                let (c2h, h2c) = assist_mqtt_topics(&room_id)?;
                let (publish_topic, subscribe_topic) = match role {
                    AssistRole::Host => (h2c, c2h),
                    AssistRole::Controller => (c2h, h2c),
                };
                let endpoints = resolve_assist_mqtt_endpoints(url);
                if endpoints.len() <= 1 {
                    let endpoint = endpoints
                        .into_iter()
                        .next()
                        .unwrap_or_else(|| DEFAULT_EMQX_WSS_URL.to_owned());
                    let conn = SingleRoomConnection::connect(
                        &endpoint,
                        TransportKind::Mqtt {
                            publish_topic,
                            subscribe_topic,
                        },
                        role,
                    )
                    .await?;
                    Ok(Self {
                        inner: AssistRoomInner::Single(conn),
                    })
                } else {
                    let multi = MultiRoomConnection::connect(
                        endpoints,
                        publish_topic,
                        subscribe_topic,
                        role,
                    )
                    .await?;
                    Ok(Self {
                        inner: AssistRoomInner::Multi(multi),
                    })
                }
            }
        }
    }

    pub async fn send_envelope(&mut self, env: &AssistSignalEnvelope) -> Result<()> {
        match &mut self.inner {
            AssistRoomInner::Single(conn) => conn.send_envelope(env).await,
            AssistRoomInner::Multi(multi) => multi.send_envelope(env).await,
        }
    }

    pub async fn send_keepalive(&mut self) -> Result<()> {
        match &mut self.inner {
            AssistRoomInner::Single(conn) => conn.send_keepalive().await,
            AssistRoomInner::Multi(multi) => multi.send_keepalive().await,
        }
    }

    pub async fn recv_envelope(&mut self) -> Result<AssistSignalEnvelope> {
        match &mut self.inner {
            AssistRoomInner::Single(conn) => conn.recv_envelope().await,
            AssistRoomInner::Multi(multi) => multi.recv_envelope().await,
        }
    }
}

pub struct AssistConnectConfig {
    pub device_code: String,
    pub pin: Zeroizing<String>,
    pub controller_id: String,
    pub identity: HostIdentity,
    pub signaling: AssistSignaling,
    pub stream_profile: StreamProfile,
    pub local_turn: Option<TurnNode>,
    pub cloudflare_turn: Option<TurnNode>,
    pub stun_servers: Option<Vec<SocketAddr>>,
    pub stun_timeout: Duration,
    pub offer_timeout: Duration,
    pub upnp_candidates: Vec<SocketAddrV4>,
    pub network_inventory: Option<NetworkInventory>,
}

struct AbortOnDrop(Option<tokio::task::JoinHandle<()>>);

impl Drop for AbortOnDrop {
    fn drop(&mut self) {
        if let Some(handle) = self.0.take() {
            handle.abort();
        }
    }
}

pub struct AssistConnection {
    pub session_id: [u8; 16],
    pub session: Session,
    pub route: MigratingRoute,
    pub negotiated_profile: StreamProfile,
    pub host_ed25519_pub: [u8; 32],
    pub peer_candidates: Candidates,
    pub upgrade_rx: watch::Receiver<Option<DirectPath>>,
}

fn build_assist_turn_race(
    advertised: &[TurnNode],
    local_turn: Option<TurnNode>,
    cloudflare_turn: Option<TurnNode>,
) -> TurnTransportRace {
    let mut nodes: Vec<TurnNode> = Vec::new();
    for node in advertised
        .iter()
        .cloned()
        .chain(local_turn)
        .chain(cloudflare_turn)
    {
        if node.valid() && !nodes.contains(&node) {
            nodes.push(node);
        }
    }
    let mut iter = nodes.into_iter();
    TurnTransportRace {
        custom: iter.next(),
        cloudflare: iter.next(),
        transaction_timeout: Duration::from_secs(3),
    }
}

/// Reusable controller-side Mode 5 remote assistance entrypoint:
/// connects to the device-code-derived room, authenticates with the 6-digit one-time PIN
/// via PBKDF2-HMAC-SHA256 + AES-256-GCM, executes T0+T1 PunchCoordinator + 900ms TURN
/// fallback + 15s hot upgrade, and returns an authenticated v5 `Session` + `MigratingRoute`.
pub async fn connect_assist(config: AssistConnectConfig) -> Result<AssistConnection> {
    connect_assist_with_policy(config, false).await
}

/// Direct-only callers must also ignore TURN nodes advertised by the host.
pub async fn connect_assist_with_policy(
    config: AssistConnectConfig,
    require_direct: bool,
) -> Result<AssistConnection> {
    ensure!(
        valid_device_code(&config.device_code),
        "device code must be 9 digits"
    );
    ensure!(
        valid_assist_id(&config.controller_id),
        "invalid controller device ID"
    );
    let device_code = config.device_code.clone();
    let pin = config.pin.clone();
    let pin_key = tokio::task::spawn_blocking(move || AssistPinKey::derive(&device_code, &pin))
        .await
        .context("assist PIN key derivation panicked")??;

    let mut room = AssistRoomClient::connect(
        &config.signaling,
        &config.device_code,
        AssistRole::Controller,
    )
    .await?;

    let udp = Arc::new(match config.network_inventory {
        Some(inv) => DualUdp::bind_with_inventory(0, inv)?,
        None => DualUdp::bind(0)?,
    });
    let mut candidates = udp.inventory().candidates(udp.local_port()?);
    for upnp in config.upnp_candidates {
        if !candidates.upnp_v4.contains(&upnp) {
            candidates.upnp_v4.push(upnp);
        }
    }

    let measurement = match &config.stun_servers {
        Some(servers) if servers.is_empty() => None,
        Some(servers) => Some(probe_nat(&udp, servers, config.stun_timeout).await),
        None => Some(probe_default_nat(&udp, config.stun_timeout).await),
    };
    let local_nat = measurement
        .as_ref()
        .and_then(|m| m.profile)
        .unwrap_or(NatProfile {
            mapping: Mapping::Symmetric,
            port_stride: None,
        });
    if let Some(mut measurement) = measurement {
        measurement.samples.sort_unstable_by_key(|s| s.rtt);
        for sample in measurement.samples {
            if let SocketAddr::V4(endpoint) = sample.mapped {
                if !candidates.srflx_v4.contains(&endpoint) {
                    candidates.srflx_v4.push(endpoint);
                }
            }
        }
    }

    let pending = PendingOffer::new(
        &config.identity,
        config.controller_id.clone(),
        local_nat,
        candidates,
        config.stream_profile.clone(),
    )?;
    let session_id = pending.offer().session_id;
    let session_hex = hex::encode(session_id);
    let offer_env = pin_key.seal(
        AssistRole::Controller,
        &session_hex,
        &V5Signal::SessionOffer(pending.offer().clone()),
        None,
    )?;
    room.send_envelope(&offer_env).await?;

    // A second broker may deliver the relay update before the answer. Keep
    // just one sealed envelope so we can check its signer once we know the host.
    let mut early_update = None;
    let answer = tokio::time::timeout(config.offer_timeout, async {
        loop {
            let env = room.recv_envelope().await?;
            let Ok(signal) = pin_key.open(
                AssistRole::Host,
                Some(&session_hex),
                &env,
                ASSIST_ENVELOPE_MAX_AGE_SECS,
            ) else {
                continue;
            };
            match signal {
                V5Signal::SessionAnswer(answer) if answer.session_id == session_id => {
                    return Ok::<_, anyhow::Error>(answer);
                }
                V5Signal::PunchUpdate(update) if update.relay_for(session_id).is_some() => {
                    early_update = Some(env);
                }
                _ => {}
            }
        }
    })
    .await
    .map_err(|_| anyhow!("assist SessionAnswer timed out (wrong/expired PIN or host offline)"))??;

    let host_ed25519_pub = answer.host_ed25519_pub;
    let punch_token = pending.offer().punch_token;
    let peer_mapping = answer.nat_profile.mapping;
    let peer_candidates = answer.candidates.clone();
    let negotiated_profile = answer.negotiated_profile.clone();
    let advertised_turns = answer.turn_servers.clone();
    let keys = pending.finish(&answer, &host_ed25519_pub)?;

    let coordinator = Arc::new(PunchCoordinator {
        udp,
        auth: keys.punch_authenticator(punch_token),
        controller: true,
        local_mapping: local_nat.mapping,
        peer_mapping,
    });
    let race = build_assist_turn_race(&advertised_turns, config.local_turn, config.cloudflare_turn);
    let has_turn = !require_direct && (race.custom.is_some() || race.cloudflare.is_some());
    let started = tokio::time::Instant::now();
    let choice = if has_turn {
        let direct = coordinator.run(&peer_candidates);
        let relay = race.activate(started);
        tokio::pin!(direct, relay);
        tokio::select! {
            biased;
            Some(path) = &mut direct => ConnectionPath::Direct(path),
            relay = &mut relay => ConnectionPath::Relay(relay?),
        }
    } else {
        let direct = tokio::time::timeout(
            Duration::from_secs(8),
            coordinator.run_with_window(&peer_candidates, LONG_PUNCH_WINDOW),
        )
        .await
        .map_err(|_| anyhow!("直连穿透超时（8s），未启用或未配置 TURN 中继"))?
        .ok_or_else(|| anyhow!("未能建立 P2P 直连且无可用 TURN 中继"))?;
        ConnectionPath::Direct(direct)
    };

    let (upgrade_tx, upgrade_rx) = watch::channel(None);
    let mut session = Session::new(
        session_id,
        negotiated_profile.mode,
        Route::Wan,
        SessionRole::Controller,
        keys,
    );

    let route = match choice {
        ConnectionPath::Direct(path) => {
            let route = MigratingRoute::direct(path);
            session.set_route(route.current_route());
            route
        }
        ConnectionPath::Relay(allocation) => {
            let SocketAddr::V4(endpoint) = allocation.relayed_addr else {
                anyhow::bail!("assist TURN relay requires IPv4 allocation");
            };
            let update = V5Signal::PunchUpdate(PunchUpdate {
                session_id,
                candidates: Candidates {
                    relay_v4: vec![endpoint],
                    ..Candidates::default()
                },
            });
            let update_env = pin_key.seal(AssistRole::Controller, &session_hex, &update, None)?;
            room.send_envelope(&update_env).await?;

            let remote_relay = if let Some(addr) = peer_candidates.relay_v4.first().copied() {
                addr
            } else {
                tokio::time::timeout(Duration::from_secs(10), async {
                    loop {
                        let env = match early_update.take() {
                            Some(env) => env,
                            None => room.recv_envelope().await?,
                        };
                        let Ok(signal) = pin_key.open(
                            AssistRole::Host,
                            Some(&session_hex),
                            &env,
                            ASSIST_ENVELOPE_MAX_AGE_SECS,
                        ) else {
                            continue;
                        };
                        let raw = STANDARD.decode(&env.ct_b64)?;
                        if AssistPinKey::verify_host_signature(&env, &raw, &host_ed25519_pub).is_err() {
                            continue;
                        }
                        match signal {
                            V5Signal::PunchUpdate(update) => {
                                if let Some(addr) = update.relay_for(session_id) {
                                    return Ok::<_, anyhow::Error>(addr);
                                }
                            }
                            V5Signal::SessionClose(close) if close.session_id == session_id => {
                                anyhow::bail!(close.reason);
                            }
                            _ => {}
                        }
                    }
                })
                .await
                .map_err(|_| anyhow!("host TURN relay candidate timed out"))??
            };

            let route = MigratingRoute::new(
                allocation.attach(remote_relay.into()).await.context("远程协助建立 TURN 中继通道失败")?,
            );
            session.set_route(Route::Relay);
            let upgrade_coord = coordinator.clone();
            let upgrade_cands = peer_candidates.clone();
            // The receiving session owns the lifetime. HotUpgradeController
            // watches upgrade_tx.closed() while sleeping, probing and validating.
            // Dropping the temporary AssistConnection must not cancel this task.
            tokio::spawn(async move {
                let _ = HotUpgradeController::new(
                    tokio::time::Instant::now(),
                    Duration::from_millis(6),
                )
                .run_coordinated(
                    &upgrade_coord,
                    &upgrade_cands,
                    Duration::from_millis(800),
                    upgrade_tx,
                )
                .await;
            });
            route
        }
    };
    session.set_route(route.current_route());

    Ok(AssistConnection {
        session_id,
        session,
        route,
        negotiated_profile,
        host_ed25519_pub,
        peer_candidates,
        upgrade_rx,
    })
}

fn now_unix() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(0)
}

#[cfg(test)]
mod tests {
    use super::*;
    use tokio::net::TcpListener;
    use tokio_tungstenite::accept_hdr_async;
    use tokio_tungstenite::tungstenite::handshake::server::{Request, Response};

    #[test]
    fn room_id_and_salt_hide_device_code() -> Result<()> {
        let room = assist_room_id("482910334")?;
        assert_eq!(room.len(), 24);
        assert!(room.bytes().all(|b| b.is_ascii_hexdigit()));
        assert!(!room.contains("482910334"));
        assert_eq!(room, assist_room_id("482910334")?);
        assert_ne!(room, assist_room_id("482910335")?);
        assert!(assist_room_id("12345").is_err());

        let (c2h, h2c) = assist_mqtt_topics(&room)?;
        assert!(!c2h.contains("482910334"));
        assert!(!h2c.contains("482910334"));

        assert_eq!(
            assist_worker_room_url("wss://signal.example.com/", &room)?,
            format!("wss://signal.example.com/{room}")
        );
        assert_eq!(
            assist_worker_room_url("http://127.0.0.1:8787/prefix/", &room)?,
            format!("ws://127.0.0.1:8787/prefix/{room}")
        );
        assert!(assist_worker_room_url("http://remote.example.com", &room).is_err());
        Ok(())
    }

    #[test]
    fn resolve_assist_mqtt_endpoints_expands_default_and_preserves_custom() {
        let expected_dual = vec![
            "wss://broker.emqx.io:8084/mqtt".to_string(),
            "wss://broker.hivemq.com:8884/mqtt".to_string(),
        ];
        assert_eq!(resolve_assist_mqtt_endpoints(""), expected_dual);
        assert_eq!(
            resolve_assist_mqtt_endpoints("wss://broker-cn.emqx.io:8084/mqtt"),
            expected_dual
        );
        assert_eq!(
            resolve_assist_mqtt_endpoints("wss://broker.emqx.io:8084/mqtt"),
            expected_dual
        );
        assert_eq!(
            resolve_assist_mqtt_endpoints("ws://127.0.0.1:18083"),
            vec!["ws://127.0.0.1:18083".to_string()]
        );
        assert_eq!(
            resolve_assist_mqtt_endpoints("wss://custom.example.org:8084/mqtt"),
            vec!["wss://custom.example.org:8084/mqtt".to_string()]
        );
    }

    #[tokio::test]
    async fn fanout_returns_when_any_broker_succeeds_even_if_the_first_is_stalled() {
        let (slow, mut slow_rx) = mpsc::channel(1);
        let (fast, mut fast_rx) = mpsc::channel(1);
        let (reply, result) = oneshot::channel();
        tokio::spawn(fanout_worker_command(
            vec![slow, fast],
            MultiWorkerCmd::SendKeepalive,
            reply,
        ));
        let _held = slow_rx.recv().await.unwrap();
        let Some(MultiWorkerCmd::SendKeepalive(ack)) = fast_rx.recv().await else {
            panic!("missing second keepalive");
        };
        ack.send(Ok(())).unwrap();
        tokio::time::timeout(Duration::from_secs(1), result)
            .await
            .expect("healthy broker must not wait for stalled broker")
            .unwrap()
            .unwrap();
    }

    async fn serve_assist_mqtt(
        listener: &TcpListener,
        expected_sub_topic: &str,
        pub_topic: &str,
        deliver: &[AssistSignalEnvelope],
    ) -> WebSocketStream<TcpStream> {
        let (stream, _) = listener.accept().await.unwrap();
        let mut ws = accept_hdr_async(stream, |_req: &Request, mut resp: Response| {
            resp.headers_mut()
                .insert("Sec-WebSocket-Protocol", HeaderValue::from_static("mqtt"));
            Ok(resp)
        })
        .await
        .unwrap();
        let _ = ws.next().await; // CONNECT
        ws.send(Message::Binary(vec![0x20, 2, 0, 0])).await.unwrap();
        let Some(Ok(Message::Binary(sub))) = ws.next().await else {
            panic!("expected SUBSCRIBE");
        };
        assert!(String::from_utf8_lossy(&sub).contains(expected_sub_topic));
        ws.send(Message::Binary(vec![0x90, 3, sub[2], sub[3], 0]))
            .await
            .unwrap();
        for env in deliver {
            let bytes = serde_json::to_vec(env).unwrap();
            ws.send(Message::Binary(mqtt311::build_publish(
                pub_topic, &bytes, false,
            )))
            .await
            .unwrap();
        }
        ws
    }

    #[tokio::test]
    async fn multi_room_handoff_waits_for_pending_broker_and_replays_offer() {
        let room = assist_room_id("482910334").unwrap();
        let (c2h, h2c) = assist_mqtt_topics(&room).unwrap();
        let first = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let second = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let endpoints = [&first, &second]
            .map(|listener| format!("ws://{}", listener.local_addr().unwrap()));
        let (client, mut socket) = tokio::join!(
            MultiRoomConnection::connect(
                endpoints.into(),
                c2h.clone(),
                h2c.clone(),
                AssistRole::Controller,
            ),
            serve_assist_mqtt(&first, &h2c, &h2c, &[]),
        );
        let mut client = client.unwrap();
        let mut message = AssistSignalEnvelope {
            v: 2,
            ts: 1000,
            seq: 1,
            sender: "controller".into(),
            session: "sess1".into(),
            ct_b64: "offer".into(),
            sig_b64: String::new(),
        };
        client.send_envelope(&message).await.unwrap();
        assert!(matches!(socket.next().await, Some(Ok(Message::Binary(_)))));
        drop(socket);
        // Hold the second WebSocket handshake until the first has gone away.
        assert!(
            tokio::time::timeout(Duration::from_millis(150), client.recv_envelope())
                .await
                .is_err(),
            "room closed while another broker was still handshaking"
        );
        message.seq += 1;
        message.ct_b64 = "update".into();
        tokio::time::timeout(Duration::from_secs(3), async {
            let (result, mut socket) = tokio::join!(
                client.send_envelope(&message),
                serve_assist_mqtt(&second, &h2c, &h2c, &[]),
            );
            result.unwrap();
            for expected in ["offer", "update"] {
                let Some(Ok(Message::Binary(raw))) = socket.next().await else {
                    panic!("expected PUBLISH");
                };
                let (topic, bytes) = mqtt311::extract_publish_payload(&raw).unwrap();
                assert_eq!(topic, c2h);
                let delivered: AssistSignalEnvelope = serde_json::from_slice(&bytes).unwrap();
                assert_eq!(delivered.ct_b64, expected);
            }
            drop(socket);
            assert!(client.recv_envelope().await.is_err());
        })
        .await
        .expect("handoff or final disconnect stalled");
    }

    #[tokio::test]
    async fn multi_room_reports_disconnect_if_the_pending_broker_also_fails() {
        let room = assist_room_id("482910334").unwrap();
        let (c2h, h2c) = assist_mqtt_topics(&room).unwrap();
        let first = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let second = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let endpoints = [&first, &second]
            .map(|listener| format!("ws://{}", listener.local_addr().unwrap()));
        let (client, socket, pending) = tokio::join!(
            MultiRoomConnection::connect(endpoints.into(), c2h, h2c.clone(), AssistRole::Controller),
            serve_assist_mqtt(&first, &h2c, &h2c, &[]),
            second.accept(),
        );
        let mut client = client.unwrap();
        drop(socket);
        assert!(tokio::time::timeout(Duration::from_millis(150), client.recv_envelope())
            .await
            .is_err());
        drop(pending.unwrap());
        let error = tokio::time::timeout(Duration::from_secs(3), client.recv_envelope())
            .await
            .expect("no failure reported after the last broker closed")
            .unwrap_err();
        assert!(error.to_string().contains("all assist signaling brokers disconnected"));
    }

    #[tokio::test]
    async fn multi_room_connection_fails_over_and_deduplicates_envelopes() {

        let room = assist_room_id("482910334").unwrap();
        let (c2h, h2c) = assist_mqtt_topics(&room).unwrap();

        // 1. Dead broker + live broker failover
        let dead = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let dead_ep = format!("ws://{}", dead.local_addr().unwrap());
        drop(dead);

        let live_a = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let live_b = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let ep_a = format!("ws://{}", live_a.local_addr().unwrap());
        let ep_b = format!("ws://{}", live_b.local_addr().unwrap());

        let env1 = AssistSignalEnvelope {
            v: 2,
            ts: 1000,
            seq: 1,
            sender: "controller".into(),
            session: "sess1".into(),
            ct_b64: "ct1".into(),
            sig_b64: String::new(),
        };
        let env_sentinel = AssistSignalEnvelope {
            v: 2,
            ts: 1001,
            seq: 3,
            sender: "controller".into(),
            session: "sess1".into(),
            ct_b64: "ct2".into(),
            sig_b64: String::new(),
        };

        let srv_a = tokio::spawn({
            let c2h = c2h.clone();
            let env1 = env1.clone();
            async move { serve_assist_mqtt(&live_a, &c2h, &c2h, &[env1]).await }
        });
        let mut client = MultiRoomConnection::connect(
            vec![dead_ep, ep_a.clone()],
            h2c.clone(),
            c2h.clone(),
            AssistRole::Host,
        )
        .await
        .unwrap();
        let mut ws_a = srv_a.await.unwrap();
        let got = client.recv_envelope().await.unwrap();
        assert_eq!(got.ct_b64, "ct1");

        let reply_env = AssistSignalEnvelope {
            v: 2,
            ts: 1002,
            seq: 2,
            sender: "host".into(),
            session: "sess1".into(),
            ct_b64: "ans1".into(),
            sig_b64: "sig".into(),
        };
        client.send_envelope(&reply_env).await.unwrap();
        let Some(Ok(Message::Binary(raw_pub))) = ws_a.next().await else {
            panic!("expected outbound PUBLISH");
        };
        let (pub_t, pub_p) = mqtt311::extract_publish_payload(&raw_pub).unwrap();
        assert_eq!(pub_t, h2c);
        let parsed: AssistSignalEnvelope = serde_json::from_slice(&pub_p).unwrap();
        assert_eq!(parsed.ct_b64, "ans1");
        drop(client);
        drop(ws_a);

        // 2. Two live brokers delivering identical envelope -> deduplicated to 1
        let live_a2 = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let ep_a2 = format!("ws://{}", live_a2.local_addr().unwrap());
        let srv1 = tokio::spawn({
            let c2h = c2h.clone();
            let env1 = env1.clone();
            async move { serve_assist_mqtt(&live_a2, &c2h, &c2h, &[env1]).await }
        });
        let srv2 = tokio::spawn({
            let c2h = c2h.clone();
            let env1 = env1.clone();
            let env_s = env_sentinel.clone();
            async move { serve_assist_mqtt(&live_b, &c2h, &c2h, &[env1, env_s]).await }
        });

        let mut dedup_client = MultiRoomConnection::connect(
            vec![ep_a2, ep_b],
            h2c,
            c2h,
            AssistRole::Host,
        )
        .await
        .unwrap();
        let (_ws1, _ws2) = tokio::join!(srv1, srv2);
        let first = dedup_client.recv_envelope().await.unwrap();
        let second = dedup_client.recv_envelope().await.unwrap();
        assert_eq!(first.ct_b64, "ct1");
        assert_eq!(second.ct_b64, "ct2");
    }
}
