// Clean-room Kyrn JNI bridge over upstream MIT/Apache-2.0 Tor Arti (arti-client 0.49.0).
// Licensed under MPL-2.0.

use arti_client::config::TorClientConfigBuilder;
use arti_client::{BootstrapBehavior, TorClient};
use jni::objects::{JClass, JString};
use jni::sys::{jboolean, jint, jstring, JNI_FALSE, JNI_TRUE};
use jni::JNIEnv;
use std::net::{Ipv4Addr, Ipv6Addr};
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex, OnceLock};
use std::time::Duration;
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt};
use tokio::net::{TcpListener, TcpStream};
use tokio::runtime::Runtime;
use tokio::sync::{watch, Semaphore};
use tokio::task::{JoinHandle, JoinSet};
use tor_rtcompat::PreferredRuntime;

const ARTI_VERSION_BANNER: &str = "Arti 2.9.0 / arti-client 0.49.0";
const MAX_CONCURRENT_SOCKS_CONNS: usize = 128;
const BOOTSTRAP_TIMEOUT: Duration = Duration::from_secs(60);
const SOCKS_HANDSHAKE_TIMEOUT: Duration = Duration::from_secs(5);
const SOCKS_CONNECT_TIMEOUT: Duration = Duration::from_secs(60);
const TEARDOWN_AWAIT_TIMEOUT: Duration = Duration::from_secs(1);
const ACCEPT_RETRY_BACKOFF: Duration = Duration::from_millis(50);

enum BridgeState {
    Bootstrapping {
        generation: u64,
        stop_tx: watch::Sender<bool>,
    },
    Running {
        generation: u64,
        stop_tx: watch::Sender<bool>,
        client: Arc<TorClient<PreferredRuntime>>,
        socks_task: JoinHandle<()>,
    },
}

static RUNTIME: OnceLock<Result<Runtime, ()>> = OnceLock::new();
static CRYPTO_PROVIDER_INIT: OnceLock<()> = OnceLock::new();
static ACTIVE: Mutex<Option<BridgeState>> = Mutex::new(None);
static READY: AtomicBool = AtomicBool::new(false);
static GENERATION: AtomicU64 = AtomicU64::new(0);

fn runtime() -> Option<&'static Runtime> {
    RUNTIME
        .get_or_init(|| {
            tokio::runtime::Builder::new_multi_thread()
                .enable_all()
                .build()
                .map_err(|_| ())
        })
        .as_ref()
        .ok()
}

async fn wait_for_stop(stop_rx: &mut watch::Receiver<bool>) {
    if *stop_rx.borrow() {
        return;
    }
    while stop_rx.changed().await.is_ok() {
        if *stop_rx.borrow() {
            return;
        }
    }
}

fn teardown_state(state: BridgeState, rt: Option<&'static Runtime>) {
    match state {
        BridgeState::Bootstrapping { stop_tx, .. } => {
            let _ = stop_tx.send(true);
        }
        BridgeState::Running {
            stop_tx,
            client,
            mut socks_task,
            ..
        } => {
            let _ = stop_tx.send(true);
            if let Some(rt) = rt {
                let finished = rt.block_on(async {
                    tokio::time::timeout(TEARDOWN_AWAIT_TIMEOUT, &mut socks_task)
                        .await
                        .is_ok()
                });
                if !finished {
                    socks_task.abort();
                }
            } else {
                socks_task.abort();
            }
            drop(client);
        }
    }
}

#[no_mangle]
pub extern "C" fn Java_app_kyrn_net_KyrnArtiBridge_nativeVersion(
    env: JNIEnv,
    _class: JClass,
) -> jstring {
    match env.new_string(ARTI_VERSION_BANNER) {
        Ok(s) => s.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "C" fn Java_app_kyrn_net_KyrnArtiBridge_nativeIsReady(
    _env: JNIEnv,
    _class: JClass,
) -> jboolean {
    if READY.load(Ordering::Acquire) {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

#[no_mangle]
pub extern "C" fn Java_app_kyrn_net_KyrnArtiBridge_nativeStart(
    mut env: JNIEnv,
    _class: JClass,
    data_dir: JString,
) -> jint {
    let dir_str: String = match env.get_string(&data_dir) {
        Ok(s) => s.into(),
        Err(_) => return -1,
    };
    if dir_str.trim().is_empty() {
        return -1;
    }
    let Some(rt) = runtime() else {
        return -2;
    };

    CRYPTO_PROVIDER_INIT.get_or_init(|| {
        let _ = rustls::crypto::ring::default_provider().install_default();
    });

    let base = PathBuf::from(dir_str);
    let cache_dir = base.join("cache");
    let state_dir = base.join("state");
    if std::fs::create_dir_all(&cache_dir).is_err() || std::fs::create_dir_all(&state_dir).is_err()
    {
        return -3;
    }

    let generation = GENERATION.fetch_add(1, Ordering::AcqRel) + 1;
    let (stop_tx, stop_rx) = watch::channel(false);

    let previous = {
        READY.store(false, Ordering::Release);
        let mut guard = ACTIVE.lock().unwrap_or_else(|e| e.into_inner());
        guard.replace(BridgeState::Bootstrapping {
            generation,
            stop_tx: stop_tx.clone(),
        })
    };
    if let Some(prev) = previous {
        teardown_state(prev, Some(rt));
    }

    let mut bootstrap_stop_rx = stop_rx.clone();
    let bootstrapped = rt.block_on(async {
        if *bootstrap_stop_rx.borrow() {
            return Err(-6);
        }
        let mut cfg_builder = TorClientConfigBuilder::from_directories(state_dir, cache_dir);
        cfg_builder.storage().permissions().dangerously_trust_everyone();
        let cfg = cfg_builder
            .build()
            .map_err(|_| -3)?;
        let client = TorClient::builder()
            .config(cfg)
            .bootstrap_behavior(BootstrapBehavior::Manual)
            .create_unbootstrapped()
            .map_err(|_| -4)?;

        tokio::select! {
            biased;
            _ = wait_for_stop(&mut bootstrap_stop_rx) => return Err(-6),
            res = tokio::time::timeout(BOOTSTRAP_TIMEOUT, client.bootstrap()) => match res {
                Ok(Ok(())) => {}
                Ok(Err(_)) => return Err(-4),
                Err(_) => return Err(-7),
            },
        }

        if *bootstrap_stop_rx.borrow() {
            return Err(-6);
        }

        let listener = TcpListener::bind((Ipv4Addr::LOCALHOST, 0))
            .await
            .map_err(|_| -5)?;
        let assigned_port = listener.local_addr().map_err(|_| -5)?.port();
        if assigned_port == 0 {
            return Err(-5);
        }
        Ok::<_, jint>((client, listener, assigned_port))
    });

    let (client, listener, port) = match bootstrapped {
        Ok(v) => v,
        Err(code) => {
            let mut guard = ACTIVE.lock().unwrap_or_else(|e| e.into_inner());
            if matches!(
                guard.as_ref(),
                Some(BridgeState::Bootstrapping { generation: g, .. }) if *g == generation
            ) {
                *guard = None;
            }
            return code;
        }
    };

    let mut guard = ACTIVE.lock().unwrap_or_else(|e| e.into_inner());
    let still_active = matches!(
        guard.as_ref(),
        Some(BridgeState::Bootstrapping { generation: g, .. }) if *g == generation
    ) && !*stop_rx.borrow();
    if !still_active {
        drop(guard);
        drop(listener);
        drop(client);
        return -6;
    }

    let task_client = Arc::clone(&client);
    let mut task_stop_rx = stop_rx;
    let socks_task = rt.spawn(async move {
        let mut active_conns: JoinSet<()> = JoinSet::new();
        let permits = Arc::new(Semaphore::new(MAX_CONCURRENT_SOCKS_CONNS));
        loop {
            while active_conns.try_join_next().is_some() {}

            tokio::select! {
                biased;
                _ = wait_for_stop(&mut task_stop_rx) => {
                    break;
                }
                accept_res = listener.accept() => {
                    match accept_res {
                        Ok((stream, _peer)) => {
                            let Ok(permit) = Arc::clone(&permits).try_acquire_owned() else {
                                drop(stream);
                                continue;
                            };
                            let c = Arc::clone(&task_client);
                            let mut conn_stop_rx = task_stop_rx.clone();
                            active_conns.spawn(async move {
                                let _guard = permit;
                                tokio::select! {
                                    biased;
                                    _ = wait_for_stop(&mut conn_stop_rx) => {}
                                    _ = handle_socks5(stream, c) => {}
                                }
                            });
                        }
                        Err(_) => {
                            tokio::select! {
                                biased;
                                _ = wait_for_stop(&mut task_stop_rx) => break,
                                _ = tokio::time::sleep(ACCEPT_RETRY_BACKOFF) => {}
                            }
                        }
                    }
                }
            }
        }
        active_conns.abort_all();
        while active_conns.join_next().await.is_some() {}
        drop(task_client);
        if GENERATION.load(Ordering::Acquire) == generation {
            READY.store(false, Ordering::Release);
        }
    });

    *guard = Some(BridgeState::Running {
        generation,
        stop_tx,
        client,
        socks_task,
    });
    READY.store(true, Ordering::Release);
    drop(guard);
    port as jint
}

#[no_mangle]
pub extern "C" fn Java_app_kyrn_net_KyrnArtiBridge_nativeStop(
    _env: JNIEnv,
    _class: JClass,
) -> jint {
    stop_internal();
    0
}

fn stop_internal() {
    let prev = {
        let mut guard = ACTIVE.lock().unwrap_or_else(|e| e.into_inner());
        READY.store(false, Ordering::Release);
        guard.take()
    };
    if let Some(active) = prev {
        teardown_state(active, runtime());
    }
    let guard = ACTIVE.lock().unwrap_or_else(|e| e.into_inner());
    if guard.is_none() {
        READY.store(false, Ordering::Release);
    }
}

async fn read_socks5_request<S>(stream: &mut S) -> Result<(String, u16), ()>
where
    S: AsyncRead + AsyncWrite + Unpin,
{
    let mut greeting_hdr = [0u8; 2];
    stream.read_exact(&mut greeting_hdr).await.map_err(|_| ())?;
    if greeting_hdr[0] != 0x05 {
        return Err(());
    }
    let nmethods = greeting_hdr[1] as usize;
    if nmethods == 0 {
        let _ = stream.write_all(&[0x05, 0xFF]).await;
        return Err(());
    }
    let mut methods = [0u8; 255];
    stream
        .read_exact(&mut methods[..nmethods])
        .await
        .map_err(|_| ())?;
    if !methods[..nmethods].contains(&0x00) {
        let _ = stream.write_all(&[0x05, 0xFF]).await;
        return Err(());
    }
    stream.write_all(&[0x05, 0x00]).await.map_err(|_| ())?;

    let mut req_hdr = [0u8; 4];
    stream.read_exact(&mut req_hdr).await.map_err(|_| ())?;
    if req_hdr[0] != 0x05 || req_hdr[2] != 0x00 {
        return Err(());
    }
    if req_hdr[1] != 0x01 {
        let _ = stream
            .write_all(&[0x05, 0x07, 0x00, 0x01, 0, 0, 0, 0, 0, 0])
            .await;
        return Err(());
    }

    let host = match req_hdr[3] {
        0x01 => {
            let mut addr = [0u8; 4];
            stream.read_exact(&mut addr).await.map_err(|_| ())?;
            Ipv4Addr::from(addr).to_string()
        }
        0x03 => {
            let mut len_buf = [0u8; 1];
            stream.read_exact(&mut len_buf).await.map_err(|_| ())?;
            let len = len_buf[0] as usize;
            if len == 0 {
                let _ = stream
                    .write_all(&[0x05, 0x08, 0x00, 0x01, 0, 0, 0, 0, 0, 0])
                    .await;
                return Err(());
            }
            let mut domain_buf = [0u8; 255];
            stream
                .read_exact(&mut domain_buf[..len])
                .await
                .map_err(|_| ())?;
            let domain = std::str::from_utf8(&domain_buf[..len]).map_err(|_| ())?;
            if domain
                .bytes()
                .any(|b| b == 0 || b.is_ascii_control() || b.is_ascii_whitespace())
            {
                return Err(());
            }
            domain.to_string()
        }
        0x04 => {
            let mut octets = [0u8; 16];
            stream.read_exact(&mut octets).await.map_err(|_| ())?;
            Ipv6Addr::from(octets).to_string()
        }
        _ => {
            let _ = stream
                .write_all(&[0x05, 0x08, 0x00, 0x01, 0, 0, 0, 0, 0, 0])
                .await;
            return Err(());
        }
    };

    let mut port_buf = [0u8; 2];
    stream.read_exact(&mut port_buf).await.map_err(|_| ())?;
    let port = u16::from_be_bytes(port_buf);
    if port == 0 {
        let _ = stream
            .write_all(&[0x05, 0x05, 0x00, 0x01, 0, 0, 0, 0, 0, 0])
            .await;
        return Err(());
    }

    Ok((host, port))
}

async fn handle_socks5(
    mut stream: TcpStream,
    client: Arc<TorClient<PreferredRuntime>>,
) -> Result<(), ()> {
    let (host, port) = tokio::time::timeout(
        SOCKS_HANDSHAKE_TIMEOUT,
        read_socks5_request(&mut stream),
    )
    .await
    .map_err(|_| ())??;

    let mut tor_stream = match tokio::time::timeout(
        SOCKS_CONNECT_TIMEOUT,
        client.connect((host.as_str(), port)),
    )
    .await
    {
        Ok(Ok(s)) => s,
        Ok(Err(_)) | Err(_) => {
            let _ = stream
                .write_all(&[0x05, 0x05, 0x00, 0x01, 0, 0, 0, 0, 0, 0])
                .await;
            return Err(());
        }
    };

    stream
        .write_all(&[0x05, 0x00, 0x00, 0x01, 0, 0, 0, 0, 0, 0])
        .await
        .map_err(|_| ())?;

    let _ = tokio::io::copy_bidirectional(&mut stream, &mut tor_stream).await;
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use tokio::io::{duplex, AsyncReadExt, AsyncWriteExt};

    struct XorShift64(u64);

    impl XorShift64 {
        fn next_u64(&mut self) -> u64 {
            let mut x = self.0;
            x ^= x << 13;
            x ^= x >> 7;
            x ^= x << 17;
            self.0 = x;
            x
        }

        fn next_usize(&mut self, bound: usize) -> usize {
            if bound == 0 {
                return 0;
            }
            (self.next_u64() as usize) % bound
        }
    }

    fn build_domain_frame(domain: &[u8], port: u16) -> Vec<u8> {
        let mut out = vec![0x05, 0x01, 0x00, 0x05, 0x01, 0x00, 0x03, domain.len() as u8];
        out.extend_from_slice(domain);
        out.extend_from_slice(&port.to_be_bytes());
        out
    }

    async fn run_handshake(payload: &[u8]) -> Result<(String, u16), ()> {
        let (mut client, mut server) = duplex(4096);
        client.write_all(payload).await.unwrap();
        client.shutdown().await.unwrap();
        let res = read_socks5_request(&mut server).await;
        drop(client);
        res
    }

    #[tokio::test]
    async fn accepts_valid_ipv4_domain_and_ipv6_requests() {
        let ipv4 = [
            0x05, 0x01, 0x00, 0x05, 0x01, 0x00, 0x01, 93, 184, 216, 34, 0x01, 0xBB,
        ];
        assert_eq!(
            run_handshake(&ipv4).await,
            Ok(("93.184.216.34".to_string(), 443))
        );

        let domain = build_domain_frame(b"relay.kyrn.app", 443);
        assert_eq!(
            run_handshake(&domain).await,
            Ok(("relay.kyrn.app".to_string(), 443))
        );

        let mut ipv6 = vec![0x05, 0x02, 0x02, 0x00, 0x05, 0x01, 0x00, 0x04];
        ipv6.extend_from_slice(&Ipv6Addr::new(0x2606, 0x4700, 0, 0, 0, 0, 0, 1).octets());
        ipv6.extend_from_slice(&443u16.to_be_bytes());
        assert_eq!(
            run_handshake(&ipv6).await,
            Ok(("2606:4700::1".to_string(), 443))
        );
    }

    #[tokio::test]
    async fn reassembles_one_byte_split_reads() {
        let frame = build_domain_frame(b"example.onion", 8080);
        let (mut client, mut server) = duplex(4096);
        let writer = tokio::spawn(async move {
            for byte in &frame {
                client.write_all(&[*byte]).await.unwrap();
                tokio::task::yield_now().await;
            }
            let mut reply = [0u8; 2];
            client.read_exact(&mut reply).await.unwrap();
            assert_eq!(reply, [0x05, 0x00]);
            client
        });

        let parsed = read_socks5_request(&mut server).await;
        assert_eq!(parsed, Ok(("example.onion".to_string(), 8080)));
        let _client = writer.await.unwrap();
    }

    #[tokio::test]
    async fn preserves_pipelined_bytes_after_socks5_request() {
        let mut frame = build_domain_frame(b"relay.kyrn.app", 443);
        let trailing = b"TLS_CLIENT_HELLO_PAYLOAD";
        frame.extend_from_slice(trailing);

        let (mut client, mut server) = duplex(4096);
        client.write_all(&frame).await.unwrap();
        client.shutdown().await.unwrap();

        let parsed = read_socks5_request(&mut server).await;
        assert_eq!(parsed, Ok(("relay.kyrn.app".to_string(), 443)));

        let mut remaining = vec![0u8; trailing.len()];
        server.read_exact(&mut remaining).await.unwrap();
        assert_eq!(&remaining, trailing);
        drop(client);
    }

    #[tokio::test]
    async fn rejects_truncated_invalid_fields_port_zero_and_bad_utf8() {
        let valid = build_domain_frame(b"relay.kyrn.app", 443);
        for cut in 0..valid.len() {
            assert!(
                run_handshake(&valid[..cut]).await.is_err(),
                "truncated frame at {cut} must fail"
            );
        }

        assert!(run_handshake(&[0x04, 0x01, 0x00]).await.is_err());
        assert!(run_handshake(&[0x05, 0x00]).await.is_err());
        assert!(run_handshake(&[0x05, 0x01, 0x02]).await.is_err());
        assert!(
            run_handshake(&[0x05, 0x01, 0x00, 0x04, 0x01, 0x00, 0x01, 1, 1, 1, 1, 0, 80])
                .await
                .is_err()
        );
        assert!(
            run_handshake(&[0x05, 0x01, 0x00, 0x05, 0x02, 0x00, 0x01, 1, 1, 1, 1, 0, 80])
                .await
                .is_err()
        );
        assert!(
            run_handshake(&[0x05, 0x01, 0x00, 0x05, 0x03, 0x00, 0x01, 1, 1, 1, 1, 0, 80])
                .await
                .is_err()
        );
        assert!(
            run_handshake(&[0x05, 0x01, 0x00, 0x05, 0x01, 0x01, 0x01, 1, 1, 1, 1, 0, 80])
                .await
                .is_err()
        );
        assert!(
            run_handshake(&[0x05, 0x01, 0x00, 0x05, 0x01, 0x00, 0x09, 1, 1, 1, 1, 0, 80])
                .await
                .is_err()
        );
        assert!(run_handshake(&build_domain_frame(b"relay.kyrn.app", 0)).await.is_err());
        assert!(run_handshake(&build_domain_frame(b"", 443)).await.is_err());
        assert!(
            run_handshake(&build_domain_frame(&[0xFF, 0xFE, 0xFD], 443))
                .await
                .is_err()
        );
        assert!(
            run_handshake(&build_domain_frame(b"bad\r\nhost", 443))
                .await
                .is_err()
        );
        let mut oversized = vec![0x05, 0x01, 0x00, 0x05, 0x01, 0x00, 0x03, 255];
        oversized.extend_from_slice(b"short.host");
        oversized.extend_from_slice(&443u16.to_be_bytes());
        assert!(run_handshake(&oversized).await.is_err());
    }

    #[tokio::test]
    async fn handshake_timeout_aborts_stalled_client() {
        let (mut client, mut server) = duplex(64);
        client.write_all(&[0x05]).await.unwrap();
        let timed = tokio::time::timeout(
            Duration::from_millis(50),
            read_socks5_request(&mut server),
        )
        .await;
        assert!(timed.is_err(), "stalled handshake must time out");
        drop(client);
    }

    #[tokio::test]
    async fn fixed_seed_malformed_socks5_inputs_never_panic() {
        let mut rng = XorShift64(0x4B59_524E_B201);
        let seeds = [
            vec![0x05, 0x01, 0x00, 0x05, 0x01, 0x00, 0x01, 1, 1, 1, 1, 0x01, 0xBB],
            build_domain_frame(b"relay.kyrn.app", 443),
            build_domain_frame(&[b'a'; 255], 65535),
        ];

        for i in 0..500usize {
            let input: Vec<u8> = match i % 4 {
                0 => {
                    let base = &seeds[rng.next_usize(seeds.len())];
                    let cut = rng.next_usize(base.len());
                    base[..cut].to_vec()
                }
                1 => {
                    let mut buf = seeds[rng.next_usize(seeds.len())].clone();
                    let flips = 1 + rng.next_usize(4);
                    for _ in 0..flips {
                        let idx = rng.next_usize(buf.len());
                        buf[idx] = (rng.next_u64() & 0xFF) as u8;
                    }
                    buf
                }
                2 => {
                    let len = rng.next_usize(300);
                    (0..len).map(|_| (rng.next_u64() & 0xFF) as u8).collect()
                }
                _ => {
                    let mut buf = vec![0x05, 0x01, 0x00, 0x05, 0x01, 0x00, 0x03];
                    let claimed = (rng.next_u64() & 0xFF) as u8;
                    buf.push(claimed);
                    let actual = rng.next_usize(260);
                    for _ in 0..actual {
                        buf.push((rng.next_u64() & 0xFF) as u8);
                    }
                    buf
                }
            };

            if let Ok((host, port)) = run_handshake(&input).await {
                assert!(!host.is_empty());
                assert!(port > 0);
            }
        }
    }
}
