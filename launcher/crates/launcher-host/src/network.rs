use anyhow::{Context, Result, bail};
use bscp_launcher_core::LocalIdentity;
use sha2::{Digest, Sha256};
use std::{
    sync::Arc,
    time::{Duration, SystemTime, UNIX_EPOCH},
};
use tokio::{
    io::{AsyncReadExt, AsyncWriteExt},
    net::{TcpListener, TcpStream},
    sync::Semaphore,
};
pub fn endpoint(a: &str) -> Result<reqwest::Url> {
    let raw = if a.contains("://") {
        a.to_owned()
    } else {
        format!("http://{a}")
    };
    let mut u = reqwest::Url::parse(&raw)?;
    if !matches!(u.scheme(), "http" | "https")
        || !u.username().is_empty()
        || u.password().is_some()
        || u.path() != "/"
        || u.query().is_some()
        || u.fragment().is_some()
        || matches!(u.host_str(), Some("0.0.0.0" | "::"))
    {
        bail!("ADDRESS_INVALID: IP or domain and port required")
    }
    let authority = raw
        .split_once("://")
        .map(|(_, tail)| tail)
        .unwrap_or(&raw)
        .split('/')
        .next()
        .unwrap_or("");
    let explicit_port = authority
        .rsplit_once(':')
        .is_some_and(|(_, port)| !port.is_empty() && port.bytes().all(|b| b.is_ascii_digit()));
    if u.port().is_none() && !explicit_port {
        u.set_port(Some(29545))
            .map_err(|_| anyhow::anyhow!("port"))?
    }
    Ok(u)
}
pub fn normalize_address(a: &str) -> Result<String> {
    if crate::relay::is_invite(a) {
        crate::relay::normalize(a)
    } else {
        Ok(endpoint(a)?.to_string())
    }
}
pub async fn server_mods(
    client: &reqwest::Client,
    endpoint: &reqwest::Url,
) -> Result<bscp_launcher_core::ServerModSet> {
    let mut response = client
        .get(endpoint.join("bscp-mods")?)
        .send()
        .await
        .context("SERVER_MODS: не удалось запросить список модов сервера")?;
    if response.status() == reqwest::StatusCode::NOT_FOUND {
        return Ok(bscp_launcher_core::ServerModSet::default());
    }
    response
        .error_for_status_ref()
        .context("SERVER_MODS: сервер не отдал список модов")?;
    anyhow::ensure!(
        response.status() == reqwest::StatusCode::OK,
        "SERVER_MODS: неверный ответ сервера"
    );
    let mut bytes = Vec::new();
    while let Some(chunk) = response.chunk().await? {
        anyhow::ensure!(
            bytes.len() + chunk.len() <= 64 * 1024,
            "SERVER_MODS: список слишком большой"
        );
        bytes.extend_from_slice(&chunk);
    }
    let set: bscp_launcher_core::ServerModSet =
        serde_json::from_slice(&bytes).context("SERVER_MODS: неверный список модов")?;
    anyhow::ensure!(
        set.format == 1 && set.mods.len() <= 256,
        "SERVER_MODS: неподдерживаемый список модов"
    );
    Ok(set)
}
pub fn check_ports(base: u16) -> Result<()> {
    if !(1024..=65000).contains(&base) {
        bail!("PORT_INVALID")
    }
    let _a = std::net::TcpListener::bind(("0.0.0.0", base))
        .map_err(|err| port_error("HTTP", "TCP", base, err))?;
    // On Windows a check of all addresses misses a port held on one address, as by the tunnel to a friend's world.
    for address in [crate::relay::RUST_ADDRESS, std::net::Ipv4Addr::UNSPECIFIED] {
        let _b = std::net::TcpListener::bind((address, base + 1))
            .map_err(|err| port_error("игровой шлюз", "TCP", base + 1, err))?;
        let _c = std::net::UdpSocket::bind((address, base + 2))
            .map_err(|err| port_error("игровой мир", "UDP", base + 2, err))?;
    }
    let _d = std::net::TcpListener::bind(("127.0.0.1", base + 100))
        .map_err(|err| port_error("управление", "TCP", base + 100, err))?;
    Ok(())
}
fn port_error(role: &str, protocol: &str, port: u16, error: std::io::Error) -> anyhow::Error {
    use std::io::ErrorKind;
    let reason = match error.kind() {
        ErrorKind::AddrInUse => "Порт занят другим процессом.",
        ErrorKind::PermissionDenied => {
            "Система запретила открыть порт. Возможно, он зарезервирован."
        }
        _ => {
            return anyhow::Error::new(error)
                .context(format!("SERVER_PORT_BIND: {role}, {protocol} {port}"));
        }
    };
    anyhow::Error::new(error).context(format!(
        "SERVER_PORT_BIND: {role}, {protocol} {port}. {reason} Смените базовый порт в настройках сервера."
    ))
}
pub fn local_addresses() -> Vec<String> {
    // Connecting a UDP socket selects a route without transmitting any datagram.
    let address = std::net::UdpSocket::bind("0.0.0.0:0").ok().and_then(|s| {
        s.connect("192.0.2.1:9").ok()?;
        s.local_addr().ok().map(|a| a.ip().to_string())
    });
    address.into_iter().filter(|a| a != "0.0.0.0").collect()
}
pub struct SignedProxy {
    pub port: u16,
    stop: tokio_util::sync::CancellationToken,
}
impl Drop for SignedProxy {
    fn drop(&mut self) {
        self.stop.cancel();
    }
}
impl SignedProxy {
    pub async fn start(
        remote: reqwest::Url,
        id: LocalIdentity,
        fixed: Option<u16>,
    ) -> Result<Self> {
        Self::start_mode(remote, id, fixed, None).await
    }
    pub async fn start_delayed(
        remote: reqwest::Url,
        id: LocalIdentity,
        nickname: &str,
        session_file: std::path::PathBuf,
        alias_supported: bool,
    ) -> Result<(Self, String)> {
        let helper = Self::start(remote.clone(), id.clone(), None).await?;
        let (tx, rx) = tokio::sync::watch::channel(None::<String>);
        let mut random = [0; 32];
        rand::RngCore::fill_bytes(&mut rand::rngs::OsRng, &mut random);
        let alias = format!("bscp-start-{}", hex::encode(random));
        let proxy = Self::start_mode(remote.clone(), id, None, Some((alias.clone(), rx))).await?;
        let stop = proxy.stop.clone();
        let nickname = nickname.to_owned();
        let startup_alias = alias_supported.then(|| alias.clone());
        tokio::spawn(async move {
            tokio::select! {_=stop.cancelled()=>{},_=async{
                let health=reqwest::Client::builder().no_proxy().timeout(Duration::from_secs(2)).build().unwrap();
                for _ in 0..600 {
                    if health.get(remote.join("health").unwrap()).send().await.is_ok_and(|r|r.status().is_success()) { break; }
                    tokio::time::sleep(Duration::from_secs(1)).await;
                }
                match helper.session_with_alias(&nickname,startup_alias.as_deref()).await {
                    Ok(session)=>{use base64::Engine;if bscp_launcher_core::write_json(&session_file,&base64::engine::general_purpose::STANDARD.encode(session.as_bytes())).is_ok(){let _=tx.send(Some(session));}}
                    Err(_)=>{let _=bscp_launcher_core::write_json(&session_file,&String::new());}
                }
            }=>{}}
        });
        Ok((proxy, alias))
    }
    async fn start_mode(
        remote: reqwest::Url,
        id: LocalIdentity,
        fixed: Option<u16>,
        deferred: Option<(String, tokio::sync::watch::Receiver<Option<String>>)>,
    ) -> Result<Self> {
        let listener = TcpListener::bind(("127.0.0.1", fixed.unwrap_or(0))).await?;
        let port = listener.local_addr()?.port();
        let stop = tokio_util::sync::CancellationToken::new();
        let signal = stop.clone();
        let id = Arc::new(id);
        let http = reqwest::Client::builder()
            .no_proxy()
            .redirect(reqwest::redirect::Policy::none())
            .timeout(Duration::from_secs(30))
            .build()?;
        tokio::spawn(async move {
            let cap = Arc::new(Semaphore::new(8));
            loop {
                let accepted = tokio::select! {r=listener.accept()=>r,_=signal.cancelled()=>break};
                let Ok((mut stream, _)) = accepted else { break };
                let Ok(permit) = cap.clone().try_acquire_owned() else {
                    let _ = stream
                        .write_all(
                            b"HTTP/1.1 503 Busy\r\nContent-Length: 0\r\nConnection: close\r\n\r\n",
                        )
                        .await;
                    continue;
                };
                let http = http.clone();
                let id = id.clone();
                let remote = remote.clone();
                let deferred = deferred.clone();
                tokio::spawn(async move {
                    let _permit = permit;
                    let response = tokio::time::timeout(
                        Duration::from_secs(if deferred.is_some() { 650 } else { 35 }),
                        forward_mode(&mut stream, &http, &id, &remote, deferred),
                    )
                    .await;
                    let (code, ct, body, reason) = match response {
                        Ok(Ok((status, content_type, body))) => (status, content_type, body, None),
                        Ok(Err(error)) => proxy_failure(proxy_error_kind(&error)),
                        Err(_) => proxy_failure("proxy_deadline"),
                    };
                    let diagnostic = reason.map_or_else(String::new, |reason| {
                        format!("X-BSCP-Proxy-Error: {reason}\r\n")
                    });
                    let header = format!(
                        "HTTP/1.1 {code} Result\r\nContent-Type: {ct}\r\nContent-Length: {}\r\n{diagnostic}Connection: close\r\n\r\n",
                        body.len()
                    );
                    let _ = stream.write_all(header.as_bytes()).await;
                    let _ = stream.write_all(&body).await;
                    let _ = stream.shutdown().await;
                });
            }
        });
        Ok(Self { port, stop })
    }
    pub fn url(&self) -> String {
        format!("http://127.0.0.1:{}/", self.port)
    }
    pub async fn session(&self, nickname: &str) -> Result<String> {
        self.session_with_alias(nickname, None).await
    }
    async fn session_with_alias(&self, nickname: &str, alias: Option<&str>) -> Result<String> {
        let mut fields = vec![("login", nickname)];
        if let Some(alias) = alias {
            fields.push(("nativeSessionAlias", alias));
        }
        let http = reqwest::Client::builder()
            .no_proxy()
            .redirect(reqwest::redirect::Policy::none())
            .timeout(Duration::from_secs(40))
            .build()?;
        let u = self.url();
        let auth = http.post(format!("{u}session/game")).form(&fields);
        let v: serde_json::Value = session_request(auth, "session/game").await?.json().await?;
        let session = v["session"]
            .as_str()
            .ok_or_else(|| anyhow::anyhow!("SESSION_INVALID"))?
            .to_owned();
        if session.is_empty() || session.len() > 1024 || session.chars().any(char::is_control) {
            bail!("SESSION_INVALID")
        }
        let list = http
            .get(format!("{u}characters/list"))
            .query(&[("session", &session)]);
        let v: serde_json::Value = session_request(list, "characters/list")
            .await?
            .json()
            .await?;
        if v["characters"]
            .as_array()
            .ok_or_else(|| anyhow::anyhow!("CHARACTERS_INVALID"))?
            .is_empty()
        {
            let create = http
                .post(format!("{u}characters/create"))
                .form(&[("session", session.as_str()), ("character", nickname)]);
            session_request(create, "characters/create").await?;
        }
        Ok(session)
    }
}
fn proxy_error_kind(error: &anyhow::Error) -> &'static str {
    if let Some(http) = error.downcast_ref::<reqwest::Error>() {
        if http.is_timeout() {
            return "upstream_timeout";
        }
        if http.is_connect() {
            return "upstream_connect";
        }
        return "upstream_io";
    }
    "proxy_request"
}

fn proxy_failure(reason: &'static str) -> (u16, String, Vec<u8>, Option<&'static str>) {
    (
        502,
        "application/json".into(),
        br#"{"error":"Backend request failed"}"#.to_vec(),
        Some(reason),
    )
}

async fn session_request(
    request: reqwest::RequestBuilder,
    stage: &str,
) -> Result<reqwest::Response> {
    // Retry through the signing proxy so each attempt gets a fresh nonce.
    // Character creation cannot safely be replayed after a lost response.
    let retry = matches!(stage, "session/game" | "characters/list")
        .then(|| request.try_clone())
        .flatten();
    let mut response = request
        .send()
        .await
        .context(format!("BACKEND_SESSION: {stage}"))?;
    if response.status() == 502 && matches!(
        response.headers().get("X-BSCP-Proxy-Error").and_then(|v| v.to_str().ok()),
        Some("upstream_timeout" | "upstream_connect")
    ) {
        if let Some(retry) = retry {
            tokio::time::sleep(Duration::from_millis(300)).await;
            response = retry.send().await.context(format!("BACKEND_SESSION: {stage}"))?;
        }
    }
    let status = response.status();
    if stage == "characters/create" && status == 409 {
        bail!("NICKNAME_TAKEN: choose another nickname for your first character");
    }
    if status == 401 {
        let code = response
            .json::<serde_json::Value>()
            .await
            .ok()
            .and_then(|value| match value["error"].as_str()? {
                "launcher_clock_skew" => Some("BACKEND_CLOCK_SKEW"),
                "launcher_identity_required" => Some("BACKEND_IDENTITY_REQUIRED"),
                "launcher_identity_invalid" => Some("BACKEND_IDENTITY_INVALID"),
                "launcher_request_replayed" => Some("BACKEND_REQUEST_REPLAYED"),
                "launcher_identity_busy" => Some("BACKEND_IDENTITY_BUSY"),
                "launcher_route_invalid" => Some("BACKEND_ROUTE_INVALID"),
                _ => None,
            })
            .unwrap_or("BACKEND_UNAUTHORIZED");
        bail!("{code}: {stage} returned HTTP 401");
    }
    if !status.is_success() {
        // The loopback proxy generates this header itself and never relays it from upstream.
        let source = response
            .headers()
            .get("X-BSCP-Proxy-Error")
            .and_then(|v| v.to_str().ok())
            .unwrap_or("upstream_response");
        bail!(
            "BACKEND_SESSION: {stage} returned HTTP {} ({source})",
            status.as_u16()
        );
    }
    Ok(response)
}

async fn forward_mode(
    stream: &mut TcpStream,
    http: &reqwest::Client,
    id: &LocalIdentity,
    remote: &reqwest::Url,
    deferred: Option<(String, tokio::sync::watch::Receiver<Option<String>>)>,
) -> Result<(u16, String, Vec<u8>)> {
    let mut header = Vec::new();
    while !header.ends_with(b"\r\n\r\n") {
        if header.len() >= 16384 {
            bail!("HEADER_LIMIT")
        }
        header.push(stream.read_u8().await?);
    }
    let text = std::str::from_utf8(&header)?;
    let mut lines = text.split("\r\n");
    let mut first = lines.next().unwrap_or("").split(' ');
    let method = first.next().unwrap_or("");
    let path = first.next().unwrap_or("");
    if !matches!(method, "GET" | "POST")
        || !path.starts_with('/')
        || path.starts_with("//")
        || path.contains(['\r', '\n', '#'])
    {
        bail!("PROXY_REQUEST")
    }
    let mut length = 0;
    let mut ct = "application/x-www-form-urlencoded";
    let mut seen = false;
    for l in lines.filter(|s| !s.is_empty()) {
        let (k, v) = l.split_once(':').ok_or_else(|| anyhow::anyhow!("header"))?;
        match k.to_ascii_lowercase().as_str() {
            "origin" | "sec-fetch-site" | "transfer-encoding" => bail!("PROXY_FORBIDDEN"),
            "content-length" => {
                if seen {
                    bail!("duplicate length")
                }
                seen = true;
                length = v.trim().parse::<usize>()?
            }
            "content-type" => ct = v.trim(),
            _ => {}
        }
    }
    if length > 8192 {
        bail!("PROXY_BODY")
    }
    let mut body = vec![0; length];
    stream.read_exact(&mut body).await?;
    // The connection target belongs to this proxy, never to a browser header or
    // game-supplied field. Keep the existing v1 signature and bind the route by
    // including it in the signed form body / raw query.
    let mut path = path.to_owned();
    if let Some((alias, mut ready)) = deferred {
        loop {
            if ready.borrow().is_some() {
                break;
            };
            ready.changed().await.context("LOCAL_SERVER_NOT_READY")?;
        }
        let native = ready.borrow().clone().context("LOCAL_SERVER_NOT_READY")?;
        path = path.replace(&alias, &native);
        if body.windows(alias.len()).any(|s| s == alias.as_bytes()) {
            body = String::from_utf8(body)?
                .replace(&alias, &native)
                .into_bytes();
        }
    }
    let route = route_parameter(remote)?;
    if method == "GET" {
        path.push(if path.contains('?') { '&' } else { '?' });
        path.push_str(&route);
    } else {
        if !body.is_empty() && !body.ends_with(b"&") {
            body.push(b'&');
        }
        body.extend_from_slice(route.as_bytes());
        if body.len() > 8192 {
            bail!("PROXY_BODY");
        }
    }
    let time = SystemTime::now()
        .duration_since(UNIX_EPOCH)?
        .as_secs()
        .to_string();
    let mut nonce_bytes = [0u8; 20];
    rand::RngCore::fill_bytes(&mut rand::rngs::OsRng, &mut nonce_bytes);
    let nonce = hex::encode(nonce_bytes);
    let message = format!(
        "{method}\n{path}\n{time}\n{nonce}\n{}",
        hex::encode(Sha256::digest(&body))
    );
    let target = format!("{}{path}", remote.as_str().trim_end_matches('/'));
    let mut r = http
        .request(reqwest::Method::from_bytes(method.as_bytes())?, target)
        .header("X-BSCP-Key", &id.public_key)
        .header("X-BSCP-Time", time)
        .header("X-BSCP-Nonce", nonce)
        .header("X-BSCP-Signature", id.sign(&message)?);
    if !body.is_empty() {
        r = r.header("Content-Type", ct).body(body)
    }
    let mut response = r.send().await?;
    let status = response.status().as_u16();
    let ct = response
        .headers()
        .get("content-type")
        .and_then(|v| v.to_str().ok())
        .unwrap_or("application/json")
        .to_owned();
    if response.content_length().unwrap_or(0) > 4 * 1024 * 1024 {
        bail!("PROXY_LIMIT")
    }
    let mut out = Vec::new();
    while let Some(chunk) = response.chunk().await? {
        if out.len() + chunk.len() > 4 * 1024 * 1024 {
            bail!("PROXY_LIMIT")
        }
        out.extend_from_slice(&chunk)
    }
    Ok((status, ct, out))
}
fn route_parameter(remote: &reqwest::Url) -> Result<String> {
    if !matches!(remote.scheme(), "http" | "https")
        || remote.path() != "/"
        || remote.query().is_some()
        || remote.fragment().is_some()
        || !remote.username().is_empty()
        || remote.password().is_some()
        || remote.host_str().is_none()
    {
        bail!("ADDRESS_INVALID");
    }
    let authority = remote
        .as_str()
        .split_once("://")
        .ok_or_else(|| anyhow::anyhow!("ADDRESS_INVALID"))?
        .1
        .trim_end_matches('/');
    let mut encoder = reqwest::Url::parse("http://route.invalid/")?;
    encoder
        .query_pairs_mut()
        .append_pair("__bscp_route", authority);
    Ok(encoder.query().unwrap().into())
}
#[cfg(test)]
mod tests {
    use super::*;
    #[tokio::test]
    async fn server_mod_discovery_supports_legacy_and_bounds_untrusted_responses() {
        let dir = tempfile::tempdir().unwrap();
        let identity = LocalIdentity::load(&bscp_launcher_core::Layout::new(dir.path())).unwrap();
        let client = reqwest::Client::builder()
            .timeout(Duration::from_secs(2))
            .redirect(reqwest::redirect::Policy::none())
            .build()
            .unwrap();
        let cases = [
            ("404 Not Found", String::new(), Some(0)),
            (
                "200 OK",
                r#"{"format":1,"branch":"main","mods":[]}"#.to_string(),
                Some(1),
            ),
            (
                "200 OK",
                r#"{"format":2,"branch":"main","mods":[]}"#.to_string(),
                None,
            ),
            ("200 OK", "x".repeat(65537), None),
        ];
        for (status, body, expected) in cases {
            let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
            let remote = endpoint(&listener.local_addr().unwrap().to_string()).unwrap();
            let proxy = SignedProxy::start(remote, identity.clone(), None).await.unwrap();
            let url = endpoint(&proxy.url()).unwrap();
            let task = tokio::spawn(async move {
                let (mut stream, _) = listener.accept().await.unwrap();
                let mut request = Vec::new();
                while !request.ends_with(b"\r\n\r\n") {
                    request.push(stream.read_u8().await.unwrap());
                }
                assert!(request.starts_with(b"GET /bscp-mods?__bscp_route="));
                let headers = String::from_utf8(request).unwrap().to_ascii_lowercase();
                assert!(headers.contains("\r\nx-bscp-signature: "));
                let response = format!(
                    "HTTP/1.1 {status}\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}",
                    body.len()
                );
                let _ = stream.write_all(response.as_bytes()).await;
            });
            assert_eq!(
                server_mods(&client, &url).await.ok().map(|set| set.format),
                expected
            );
            task.await.unwrap();
        }
    }
    #[test]
    fn port_conflicts_report_the_exact_socket_and_how_to_continue() {
        let error = port_error(
            "HTTP",
            "TCP",
            29545,
            std::io::ErrorKind::PermissionDenied.into(),
        );
        let message = error.to_string();
        assert!(message.contains("TCP 29545") && message.contains("зарезервирован"));
        assert!(message.contains("Смените базовый порт"));
        let busy = port_error(
            "игровой мир",
            "UDP",
            29547,
            std::io::ErrorKind::AddrInUse.into(),
        );
        assert!(busy.to_string().contains("UDP 29547. Порт занят"));
    }
    #[test]
    fn reject_unsafe_endpoints() {
        for a in [
            "http://user:pw@host/",
            "http://host/path",
            "http://0.0.0.0/",
            "file:///x",
        ] {
            assert!(endpoint(a).is_err())
        }
        assert_eq!(endpoint("127.0.0.1").unwrap().port(), Some(29545));
    }
    #[test]
    fn missing_port_uses_game_default_and_explicit_ports_are_preserved() {
        for address in [
            "127.0.0.1",
            "play.example.test",
            "http://play.example.test",
            "[::1]",
        ] {
            assert_eq!(
                endpoint(address).unwrap().port_or_known_default(),
                Some(29545)
            );
        }
        for (address, expected) in [
            ("127.0.0.1:30000", 30000),
            ("http://play.example.test:80", 80),
            ("https://play.example.test:443", 443),
            ("[::1]:30001", 30001),
        ] {
            assert_eq!(
                endpoint(address).unwrap().port_or_known_default(),
                Some(expected)
            );
        }
    }
    #[test]
    fn route_field_preserves_ipv6_and_encodes_authority_as_one_value() {
        let field =
            route_parameter(&reqwest::Url::parse("https://[2001:db8::7]:8443/").unwrap()).unwrap();
        let mut url = reqwest::Url::parse("http://fixture.invalid/").unwrap();
        url.set_query(Some(&field));
        let fields = url.query_pairs().collect::<Vec<_>>();
        assert_eq!(fields.len(), 1);
        assert_eq!(fields[0].0, "__bscp_route");
        assert_eq!(fields[0].1, "[2001:db8::7]:8443");
        assert!(route_parameter(&reqwest::Url::parse("https://user:pw@host/").unwrap()).is_err());
    }
}
#[cfg(test)]
mod integration_tests {
    use super::*;
    use tokio::io::{AsyncReadExt, AsyncWriteExt};
    #[tokio::test]
    async fn signing_preserves_raw_url_and_uses_p1363() {
        let root =
            std::env::temp_dir().join(format!("bscp-rust-proxy-test-{}", uuid::Uuid::new_v4()));
        let layout = bscp_launcher_core::Layout::new(&root);
        layout.init().unwrap();
        let id = LocalIdentity::load(&layout).unwrap();
        let public = id.public_key.clone();
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let port = listener.local_addr().unwrap().port();
        let server = tokio::spawn(async move {
            let (mut s, _) = listener.accept().await.unwrap();
            let mut b = Vec::new();
            while !b.ends_with(b"\r\n\r\n") {
                b.push(s.read_u8().await.unwrap());
            }
            let raw = String::from_utf8(b).unwrap();
            let header = |key: &str| {
                raw.lines()
                    .find_map(|l| {
                        l.split_once(':')
                            .filter(|(k, _)| k.eq_ignore_ascii_case(key))
                            .map(|(_, v)| v.trim().to_owned())
                    })
                    .unwrap()
            };
            let mut body = vec![0; header("content-length").parse::<usize>().unwrap()];
            s.read_exact(&mut body).await.unwrap();
            assert!(raw.starts_with("POST /session/game?x=%2f&x=+ HTTP/1.1"));
            let mut form = reqwest::Url::parse("http://fixture.invalid/").unwrap();
            form.set_query(Some(std::str::from_utf8(&body).unwrap()));
            assert_eq!(
                form.query_pairs()
                    .filter(|(k, _)| k == "__bscp_route")
                    .last()
                    .unwrap()
                    .1,
                format!("127.0.0.1:{port}")
            );
            assert_eq!(header("X-BSCP-Nonce").len(), 40);
            assert!(
                header("X-BSCP-Nonce")
                    .bytes()
                    .all(|c| c.is_ascii_hexdigit() && !c.is_ascii_uppercase())
            );
            let msg = format!(
                "POST\n/session/game?x=%2f&x=+\n{}\n{}\n{}",
                header("X-BSCP-Time"),
                header("X-BSCP-Nonce"),
                hex::encode(Sha256::digest(&body))
            );
            assert!(LocalIdentity::verify(
                &public,
                &msg,
                &header("X-BSCP-Signature")
            ));
            s.write_all(b"HTTP/1.1 200 OK\r\nContent-Length: 15\r\nConnection: close\r\n\r\n{\"session\":\"s\"}").await.unwrap();
        });
        let proxy = SignedProxy::start(
            reqwest::Url::parse(&format!("http://127.0.0.1:{port}/")).unwrap(),
            id,
            None,
        )
        .await
        .unwrap();
        let r = reqwest::Client::new()
            .post(format!("{}session/game?x=%2f&x=+", proxy.url()))
            .body("login=Player&__bscp_route=attacker.invalid")
            .send()
            .await
            .unwrap();
        assert_eq!(r.status(), 200);
        assert_eq!(r.text().await.unwrap(), "{\"session\":\"s\"}");
        server.await.unwrap();
        drop(proxy);
        std::fs::remove_dir_all(root).unwrap();
    }
    #[tokio::test]
    async fn transient_proxy_failure_retries_only_replayable_session_operations() {
        for (stage, attempts) in [("session/game", 2), ("characters/list", 2), ("characters/create", 1)] {
            let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
            let url = format!("http://{}/{stage}", listener.local_addr().unwrap());
            let server = tokio::spawn(async move {
                for n in 0..attempts {
                    let (mut stream, _) = listener.accept().await.unwrap();
                    let mut header = Vec::new();
                    while !header.ends_with(b"\r\n\r\n") { header.push(stream.read_u8().await.unwrap()); }
                    let status = if n == 0 { "502 Bad Gateway\r\nX-BSCP-Proxy-Error: upstream_timeout" } else { "200 OK" };
                    stream.write_all(format!("HTTP/1.1 {status}\r\nContent-Length: 0\r\nConnection: close\r\n\r\n").as_bytes()).await.unwrap();
                }
            });
            let http = reqwest::Client::builder().no_proxy().build().unwrap();
            let result = session_request(http.post(url), stage).await;
            if attempts == 1 { assert!(result.unwrap_err().to_string().contains("upstream_timeout")); }
            else { assert!(result.unwrap().status().is_success()); }
            server.await.unwrap();
        }
    }

    #[tokio::test]
    async fn session_failure_distinguishes_backend_response_from_connection_failure() {
        let root = tempfile::tempdir().unwrap();
        let layout = bscp_launcher_core::Layout::new(root.path());
        layout.init().unwrap();
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let port = listener.local_addr().unwrap().port();
        let server = tokio::spawn(async move {
            let (mut stream, _) = listener.accept().await.unwrap();
            let mut header = Vec::new();
            while !header.ends_with(b"\r\n\r\n") {
                header.push(stream.read_u8().await.unwrap());
            }
            let text = std::str::from_utf8(&header).unwrap();
            let length = text
                .lines()
                .find_map(|line| {
                    let (key, value) = line.split_once(':')?;
                    key.eq_ignore_ascii_case("content-length")
                        .then(|| value.trim().parse::<usize>().unwrap())
                })
                .unwrap_or(0);
            stream.read_exact(&mut vec![0; length]).await.unwrap();
            stream.write_all(b"HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\nX-BSCP-Proxy-Error: spoofed\r\nConnection: close\r\n\r\n")
                .await.unwrap();
        });
        let proxy = SignedProxy::start(
            endpoint(&format!("127.0.0.1:{port}")).unwrap(),
            LocalIdentity::load(&layout).unwrap(),
            None,
        )
        .await
        .unwrap();
        let upstream = proxy.session("QA").await.unwrap_err().to_string();
        assert_eq!(
            upstream,
            "BACKEND_SESSION: session/game returned HTTP 502 (upstream_response)"
        );
        server.await.unwrap();
        let refused = proxy.session("QA").await.unwrap_err().to_string();
        assert_eq!(
            refused,
            "BACKEND_SESSION: session/game returned HTTP 502 (upstream_connect)"
        );
    }

    #[tokio::test]
    async fn session_reports_only_known_unauthorized_reasons() {
        let root = tempfile::tempdir().unwrap();
        let layout = bscp_launcher_core::Layout::new(root.path());
        layout.init().unwrap();
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let port = listener.local_addr().unwrap().port();
        let server = tokio::spawn(async move {
            for body in [
                r#"{"error":"launcher_clock_skew"}"#,
                r#"{"error":"launcher_identity_invalid"}"#,
                r#"{"error":"private server details"}"#,
                "<html>access denied</html>",
            ] {
                let (mut stream, _) = listener.accept().await.unwrap();
                let mut header = Vec::new();
                while !header.ends_with(b"\r\n\r\n") {
                    header.push(stream.read_u8().await.unwrap());
                }
                let length = std::str::from_utf8(&header)
                    .unwrap()
                    .lines()
                    .find_map(|line| {
                        let (key, value) = line.split_once(':')?;
                        key.eq_ignore_ascii_case("content-length")
                            .then(|| value.trim().parse::<usize>().unwrap())
                    })
                    .unwrap();
                stream.read_exact(&mut vec![0; length]).await.unwrap();
                let reply = format!(
                    "HTTP/1.1 401 Unauthorized\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}",
                    body.len()
                );
                stream.write_all(reply.as_bytes()).await.unwrap();
            }
        });
        let proxy = SignedProxy::start(
            endpoint(&format!("127.0.0.1:{port}")).unwrap(),
            LocalIdentity::load(&layout).unwrap(),
            None,
        )
        .await
        .unwrap();
        for code in [
            "BACKEND_CLOCK_SKEW",
            "BACKEND_IDENTITY_INVALID",
            "BACKEND_UNAUTHORIZED",
            "BACKEND_UNAUTHORIZED",
        ] {
            assert_eq!(
                proxy.session("QA").await.unwrap_err().to_string(),
                format!("{code}: session/game returned HTTP 401")
            );
        }
        server.await.unwrap();
    }

    #[tokio::test]
    async fn rejects_browser_origin_without_forwarding() {
        let root =
            std::env::temp_dir().join(format!("bscp-rust-origin-test-{}", uuid::Uuid::new_v4()));
        let l = bscp_launcher_core::Layout::new(&root);
        l.init().unwrap();
        let proxy = SignedProxy::start(
            endpoint("127.0.0.1:9").unwrap(),
            LocalIdentity::load(&l).unwrap(),
            None,
        )
        .await
        .unwrap();
        let r = reqwest::Client::new()
            .get(proxy.url())
            .header("Origin", "https://evil.invalid")
            .send()
            .await
            .unwrap();
        assert_eq!(r.status(), 502);
        drop(proxy);
        std::fs::remove_dir_all(root).unwrap();
    }
}

#[cfg(test)]
mod delayed_tests {
    use super::*;
    #[tokio::test]
    async fn client_proxy_starts_before_backend_and_resolves_native_session() {
        let temp = tempfile::tempdir().unwrap();
        let layout = bscp_launcher_core::Layout::new(temp.path());
        layout.init().unwrap();
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let remote = endpoint(&format!(
            "127.0.0.1:{}",
            listener.local_addr().unwrap().port()
        ))
        .unwrap();
        let (backend_ready, wait_ready) = tokio::sync::oneshot::channel::<()>();
        let server = tokio::spawn(async move {
            wait_ready.await.unwrap();
            for _ in 0..4 {
                let (mut stream, _) = listener.accept().await.unwrap();
                let mut header = Vec::new();
                while !header.ends_with(b"\r\n\r\n") {
                    header.push(stream.read_u8().await.unwrap());
                }
                let text = String::from_utf8(header).unwrap();
                assert!(!text.contains("pending-"));
                let length = text
                    .lines()
                    .find_map(|l| {
                        l.to_ascii_lowercase()
                            .strip_prefix("content-length:")
                            .map(|v| v.trim().parse::<usize>().unwrap())
                    })
                    .unwrap_or(0);
                let mut body = vec![0; length];
                stream.read_exact(&mut body).await.unwrap();
                let response = if text.starts_with("GET /health") {
                    r#"{"ok":true}"#
                } else if text.starts_with("POST /session/game") {
                    r#"{"session":"native-session-fixture"}"#
                } else {
                    r#"{"characters":[{"username":"Player"}]}"#
                };
                let reply = format!(
                    "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{}",
                    response.len(),
                    response
                );
                stream.write_all(reply.as_bytes()).await.unwrap();
            }
        });
        let file = layout.at("state/deferred.json");
        let (proxy, alias) = tokio::time::timeout(
            Duration::from_secs(10),
            SignedProxy::start_delayed(
                remote,
                LocalIdentity::load(&layout).unwrap(),
                "Player",
                file.clone(),
                false,
            ),
        )
        .await
        .expect("proxy waited for backend readiness")
        .unwrap();
        assert!(!file.exists());
        backend_ready.send(()).unwrap();
        let response = reqwest::Client::new()
            .get(format!("{}characters/list", proxy.url()))
            .query(&[("session", alias)])
            .send()
            .await
            .unwrap();
        assert!(response.status().is_success());
        server.await.unwrap();
        let encoded: String = serde_json::from_slice(&std::fs::read(file).unwrap()).unwrap();
        use base64::Engine;
        assert_eq!(
            base64::engine::general_purpose::STANDARD
                .decode(encoded)
                .unwrap(),
            b"native-session-fixture"
        );
    }
}
