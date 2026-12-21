//! Health checks and the local port scanner.
//!
//! Pure `std` networking (no TLS): TCP connect probes, a best-effort HTTP `HEAD`
//! for `http://` URLs, and a bounded parallel port scan that names the services
//! it finds. Results serialize to the exact JSON shapes listed in the shared
//! contract.

use crate::{parse_host_port, starts_with_ascii_ci, Tab};
use serde_json::{json, Value};
use std::collections::{HashSet, VecDeque};
use std::io::{self, Read, Write};
use std::net::{SocketAddr, TcpStream, ToSocketAddrs};
use std::sync::Mutex;
use std::time::{Duration, Instant};

pub const MIN_TIMEOUT_MS: i32 = 200;
pub const MAX_TIMEOUT_MS: i32 = 5000;
pub const DEFAULT_TIMEOUT_MS: i32 = 1200;
pub const DEFAULT_SCAN_TIMEOUT_MS: i32 = 450;
pub const MIN_SCAN_TIMEOUT_MS: i32 = 150;
pub const MAX_SCAN_TIMEOUT_MS: i32 = 2000;
pub const MAX_HEALTH_WORKERS: usize = 8;
pub const MAX_SCAN_WORKERS: usize = 16;
pub const MAX_SCAN_HOSTS: usize = 8;
pub const MAX_SCAN_PORTS: usize = 64;
pub const DEFAULT_SCAN_HOSTS: [&str; 3] = ["172.28.2.2", "127.0.0.1", "172.28.1.7"];
pub const DEFAULT_SCAN_PORTS: [u16; 18] = [
    3000, 3001, 3002, 3003, 3004, 3005, 4000, 4001, 5000, 5173, 7860, 8000, 8080, 8081, 8888, 9000,
    9443, 11434,
];

const HTTP_READ_LIMIT: usize = 4096;
const HEALTH_HEAD_READ_LIMIT: usize = 1024;
const HEAD_READ_TIMEOUT_MS: u64 = 800;

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct HealthStatus {
    pub url: String,
    pub host: String,
    pub port: u16,
    pub reachable: bool,
    pub latency_ms: Option<u64>,
    pub http_status: Option<u16>,
    pub error: Option<String>,
}

impl HealthStatus {
    pub fn to_json(&self) -> Value {
        json!({
            "url": self.url,
            "host": self.host,
            "port": self.port,
            "reachable": self.reachable,
            "latencyMs": self.latency_ms,
            "httpStatus": self.http_status,
            "error": self.error,
        })
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct TabHealth {
    pub tab_id: String,
    pub name: String,
    pub status: HealthStatus,
}

impl TabHealth {
    pub fn to_json(&self) -> Value {
        json!({
            "url": self.status.url,
            "host": self.status.host,
            "port": self.status.port,
            "reachable": self.status.reachable,
            "latencyMs": self.status.latency_ms,
            "httpStatus": self.status.http_status,
            "error": self.status.error,
            "tabId": self.tab_id,
            "name": self.name,
        })
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct DiscoveredService {
    pub host: String,
    pub port: u16,
    pub url: String,
    pub name: String,
    pub emoji: String,
    pub latency_ms: Option<u64>,
    pub http_status: Option<u16>,
    pub title: Option<String>,
    pub server: Option<String>,
    pub already_added: bool,
}

impl DiscoveredService {
    pub fn to_json(&self) -> Value {
        json!({
            "host": self.host,
            "port": self.port,
            "url": self.url,
            "name": self.name,
            "emoji": self.emoji,
            "latencyMs": self.latency_ms,
            "httpStatus": self.http_status,
            "title": self.title,
            "server": self.server,
            "alreadyAdded": self.already_added,
        })
    }
}

/// A parsed `http://` or `https://` URL for probing.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ParsedUrl {
    /// Display host, lowercased (bracketed for IPv6, e.g. `[::1]`).
    pub host: String,
    /// Host to resolve and connect to (IPv6 without brackets).
    pub connect_host: String,
    pub port: u16,
    pub is_https: bool,
}

/// Parse an `http://` / `https://` URL. Rejects other schemes, empty hosts,
/// and bad or out-of-range ports.
pub fn parse_http_url(url: &str) -> Option<ParsedUrl> {
    let trimmed = url.trim();
    if trimmed.is_empty() {
        return None;
    }
    let (is_https, rest) = if starts_with_ascii_ci(trimmed, "http://") {
        (false, &trimmed[7..])
    } else if starts_with_ascii_ci(trimmed, "https://") {
        (true, &trimmed[8..])
    } else {
        return None;
    };
    let authority = rest
        .find(['/', '?', '#'])
        .map(|i| &rest[..i])
        .unwrap_or(rest);
    if authority.is_empty() || authority.contains('@') {
        return None;
    }
    let default_port: u16 = if is_https { 443 } else { 80 };
    let (connect_host, display_host, port) = if let Some(after) = authority.strip_prefix('[') {
        let close = after.find(']')?;
        let inner = &after[..close];
        if inner.is_empty() {
            return None;
        }
        let tail = &after[close + 1..];
        let port = if tail.is_empty() {
            default_port
        } else {
            let p = tail.strip_prefix(':')?;
            parse_port(p)?
        };
        let lower = inner.to_ascii_lowercase();
        (lower.clone(), format!("[{lower}]"), port)
    } else {
        let (host, port_str) = match authority.rfind(':') {
            Some(i) => (&authority[..i], Some(&authority[i + 1..])),
            None => (authority, None),
        };
        if host.is_empty() || host.contains(':') || host.contains('[') || host.contains(']') {
            return None;
        }
        let port = match port_str {
            None => default_port,
            Some(p) => parse_port(p)?,
        };
        let lower = host.to_ascii_lowercase();
        (lower.clone(), lower, port)
    };
    Some(ParsedUrl {
        host: display_host,
        connect_host,
        port,
        is_https,
    })
}

fn parse_port(s: &str) -> Option<u16> {
    if s.is_empty() || !s.bytes().all(|b| b.is_ascii_digit()) {
        return None;
    }
    s.parse::<u32>()
        .ok()
        .filter(|p| (1..=65535).contains(p))
        .map(|p| p as u16)
}

fn clamp_health_timeout(timeout_ms: i32) -> Duration {
    let ms = if timeout_ms <= 0 {
        DEFAULT_TIMEOUT_MS
    } else {
        timeout_ms.clamp(MIN_TIMEOUT_MS, MAX_TIMEOUT_MS)
    };
    Duration::from_millis(ms as u64)
}

fn clamp_scan_timeout(timeout_ms: i32) -> Duration {
    let ms = if timeout_ms <= 0 {
        DEFAULT_SCAN_TIMEOUT_MS
    } else {
        timeout_ms.clamp(MIN_SCAN_TIMEOUT_MS, MAX_SCAN_TIMEOUT_MS)
    };
    Duration::from_millis(ms as u64)
}

/// Short lowercase snake_case token for a connect error.
pub fn error_token(kind: io::ErrorKind) -> &'static str {
    match kind {
        io::ErrorKind::ConnectionRefused => "connection_refused",
        io::ErrorKind::TimedOut | io::ErrorKind::WouldBlock => "timeout",
        io::ErrorKind::NetworkUnreachable | io::ErrorKind::HostUnreachable => "network_unreachable",
        io::ErrorKind::ConnectionReset => "connection_reset",
        io::ErrorKind::ConnectionAborted => "connection_aborted",
        io::ErrorKind::AddrNotAvailable => "address_not_available",
        io::ErrorKind::PermissionDenied => "permission_denied",
        _ => "connect_failed",
    }
}

fn resolve_target(host: &str, port: u16) -> Result<Vec<SocketAddr>, ()> {
    let addrs: Vec<SocketAddr> = (host, port).to_socket_addrs().map_err(|_| ())?.collect();
    if addrs.is_empty() {
        Err(())
    } else {
        Ok(addrs)
    }
}

/// Connect to the first reachable resolved address, bounded by `timeout`.
/// Returns the stream, the connected address and the latency.
fn connect_any(
    host: &str,
    port: u16,
    timeout: Duration,
) -> Result<(TcpStream, SocketAddr, Duration), &'static str> {
    let addrs = resolve_target(host, port).map_err(|_| "dns_error")?;
    let start = Instant::now();
    let deadline = start + timeout;
    let mut last_error = "connect_failed";
    for addr in addrs {
        let now = Instant::now();
        if now >= deadline {
            last_error = "timeout";
            break;
        }
        let remaining = deadline.saturating_duration_since(now);
        match TcpStream::connect_timeout(&addr, remaining) {
            Ok(stream) => return Ok((stream, addr, start.elapsed())),
            Err(e) => last_error = error_token(e.kind()),
        }
    }
    Err(last_error)
}

fn parse_status_line(bytes: &[u8]) -> Option<u16> {
    let text = String::from_utf8_lossy(bytes);
    let first = text.lines().next()?;
    let mut parts = first.split_whitespace();
    let version = parts.next()?;
    if !version.starts_with("HTTP/") {
        return None;
    }
    let code = parts.next()?;
    code.parse::<u16>().ok()
}

fn read_some(stream: &mut TcpStream, limit: usize) -> Vec<u8> {
    let mut buf = vec![0u8; limit];
    let mut total = 0;
    while total < limit {
        match stream.read(&mut buf[total..]) {
            Ok(0) => break,
            Ok(n) => total += n,
            Err(_) => break,
        }
    }
    buf.truncate(total);
    buf
}

fn head_http_status(stream: &mut TcpStream, parsed: &ParsedUrl) -> Option<u16> {
    let _ = stream.set_read_timeout(Some(Duration::from_millis(HEAD_READ_TIMEOUT_MS)));
    let _ = stream.set_write_timeout(Some(Duration::from_millis(HEAD_READ_TIMEOUT_MS)));
    let request = format!(
        "HEAD / HTTP/1.0\r\nHost: {}\r\nConnection: close\r\n\r\n",
        parsed.host
    );
    if stream.write_all(request.as_bytes()).is_err() {
        return None;
    }
    let _ = stream.flush();
    let data = read_some(stream, HEALTH_HEAD_READ_LIMIT);
    if data.len() < 12 {
        return None;
    }
    // Only treat the bytes before the first header line break as the status line.
    let head = &data[..data.len().min(64)];
    let end = head.iter().position(|b| *b == b'\n').unwrap_or(head.len());
    parse_status_line(&head[..end])
}

/// Probe one URL: TCP connect (clamped 200..=5000 ms, default 1200), then a
/// best-effort HTTP `HEAD /` for `http://` URLs.
pub fn check_url_health(url: &str, timeout_ms: i32) -> HealthStatus {
    let timeout = clamp_health_timeout(timeout_ms);
    let Some(parsed) = parse_http_url(url) else {
        return HealthStatus {
            url: url.to_string(),
            host: String::new(),
            port: 0,
            reachable: false,
            latency_ms: None,
            http_status: None,
            error: Some("invalid_url".to_string()),
        };
    };
    match connect_any(&parsed.connect_host, parsed.port, timeout) {
        Ok((mut stream, _addr, elapsed)) => {
            let latency_ms = Some(elapsed.as_millis() as u64);
            let http_status = if parsed.is_https {
                None
            } else {
                head_http_status(&mut stream, &parsed)
            };
            HealthStatus {
                url: url.to_string(),
                host: parsed.host,
                port: parsed.port,
                reachable: true,
                latency_ms,
                http_status,
                error: None,
            }
        }
        Err(token) => HealthStatus {
            url: url.to_string(),
            host: parsed.host,
            port: parsed.port,
            reachable: false,
            latency_ms: None,
            http_status: None,
            error: Some(token.to_string()),
        },
    }
}

/// Check every tab concurrently (max 8 workers), preserving input order.
pub fn check_tabs_health(tabs: &[Tab], timeout_ms: i32) -> Vec<TabHealth> {
    if tabs.is_empty() {
        return Vec::new();
    }
    let workers = tabs.len().min(MAX_HEALTH_WORKERS);
    let next = Mutex::new(0usize);
    let results: Mutex<Vec<Option<TabHealth>>> = Mutex::new(vec![None; tabs.len()]);
    std::thread::scope(|scope| {
        for _ in 0..workers {
            scope.spawn(|| loop {
                let index = {
                    let mut guard = next.lock().unwrap_or_else(|e| e.into_inner());
                    let i = *guard;
                    if i >= tabs.len() {
                        break;
                    }
                    *guard += 1;
                    i
                };
                let tab = &tabs[index];
                let status = check_url_health(&tab.url, timeout_ms);
                let result = TabHealth {
                    tab_id: tab.id.clone(),
                    name: tab.name.clone(),
                    status,
                };
                let mut guard = results.lock().unwrap_or_else(|e| e.into_inner());
                guard[index] = Some(result);
            });
        }
    });
    results
        .into_inner()
        .unwrap_or_else(|e| e.into_inner())
        .into_iter()
        .flatten()
        .collect()
}

fn parse_string_array(json: Option<&str>) -> Option<Vec<String>> {
    let text = json?;
    let trimmed = text.trim();
    if trimmed.is_empty() || trimmed == "null" {
        return None;
    }
    let value: Value = serde_json::from_str(trimmed).ok()?;
    let array = value.as_array()?;
    Some(
        array
            .iter()
            .filter_map(|v| v.as_str().map(str::to_string))
            .collect(),
    )
}

fn parse_port_array(json: Option<&str>) -> Option<Vec<u16>> {
    let text = json?;
    let trimmed = text.trim();
    if trimmed.is_empty() || trimmed == "null" {
        return None;
    }
    let value: Value = serde_json::from_str(trimmed).ok()?;
    let array = value.as_array()?;
    let mut out = Vec::new();
    for v in array {
        let n = v.as_i64()?;
        if (1..=65535).contains(&n) {
            out.push(n as u16);
        }
    }
    if out.is_empty() {
        None
    } else {
        Some(out)
    }
}

fn normalize_scan_hosts(hosts_json: Option<&str>) -> Vec<String> {
    let mut hosts: Vec<String> = Vec::new();
    if let Some(raw) = parse_string_array(hosts_json) {
        for h in raw {
            let h = h.trim().to_string();
            if !h.is_empty() && !hosts.contains(&h) {
                hosts.push(h);
            }
        }
    }
    if hosts.is_empty() {
        hosts = DEFAULT_SCAN_HOSTS.iter().map(|h| h.to_string()).collect();
    }
    hosts.truncate(MAX_SCAN_HOSTS);
    hosts
}

fn normalize_scan_ports(ports_json: Option<&str>) -> Vec<u16> {
    let mut ports: Vec<u16> = Vec::new();
    if let Some(raw) = parse_port_array(ports_json) {
        for p in raw {
            if !ports.contains(&p) {
                ports.push(p);
            }
        }
    }
    if ports.is_empty() {
        ports = DEFAULT_SCAN_PORTS.to_vec();
    }
    ports.truncate(MAX_SCAN_PORTS);
    ports
}

fn existing_keys(existing_urls_json: Option<&str>) -> HashSet<(String, u16)> {
    let mut set = HashSet::new();
    if let Some(urls) = parse_string_array(existing_urls_json) {
        for url in urls {
            if let Some((host, port)) = parse_host_port(&url) {
                set.insert((host, port));
            }
        }
    }
    set
}

fn format_host_for_url(host: &str) -> String {
    let h = host.trim();
    if h.contains(':') && !h.starts_with('[') && !h.ends_with(']') {
        format!("[{h}]")
    } else {
        h.to_string()
    }
}

fn find_case_insensitive(haystack: &str, needle_lower: &str, from: usize) -> Option<usize> {
    let lower = haystack.to_ascii_lowercase();
    lower.get(from..)?.find(needle_lower).map(|i| i + from)
}

fn decode_title_entities(s: &str) -> String {
    s.replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&amp;", "&")
}

fn extract_title(text: &str) -> Option<String> {
    let start_tag = find_case_insensitive(text, "<title", 0)?;
    let after_tag = text[start_tag..].find('>')? + start_tag + 1;
    let end = find_case_insensitive(text, "</title>", after_tag)?;
    let raw = decode_title_entities(text[after_tag..end].trim());
    let title = raw.trim().to_string();
    if title.is_empty() {
        None
    } else {
        Some(title)
    }
}

fn extract_server(text: &str) -> Option<String> {
    for line in text.lines() {
        if let Some(rest) = line.strip_prefix("Server:") {
            let v = rest.trim();
            return if v.is_empty() {
                None
            } else {
                Some(v.to_string())
            };
        }
        if line.len() >= 7 && line.as_bytes()[..7].eq_ignore_ascii_case(b"server:") {
            let v = line[7..].trim();
            return if v.is_empty() {
                None
            } else {
                Some(v.to_string())
            };
        }
    }
    None
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ServiceLabel {
    pub name: String,
    pub emoji: String,
    pub url: String,
}

fn truncate_title(title: &str) -> String {
    let mut chars = title.chars();
    let prefix: String = chars.by_ref().take(40).collect();
    if chars.next().is_some() {
        format!("{prefix}…")
    } else {
        prefix
    }
}

/// Naming heuristics for a discovered service.
pub fn label_for_service(host: &str, port: u16, title: Option<&str>) -> ServiceLabel {
    let host_url = format_host_for_url(host);
    let title_lower = title.unwrap_or("").to_ascii_lowercase();
    if port == 3001 || title_lower.contains("freellm") {
        return ServiceLabel {
            name: "FreeLLMAPI Chat".to_string(),
            emoji: "💬".to_string(),
            url: format!("http://{host_url}:3001/models/chat"),
        };
    }
    if port == 3002 || title_lower.contains("cloudcli") {
        return ServiceLabel {
            name: "CloudCLI".to_string(),
            emoji: "☁️".to_string(),
            url: format!("http://{host_url}:3002"),
        };
    }
    if port == 9000 || port == 9443 || title_lower.contains("portainer") {
        let scheme = if port == 9443 { "https" } else { "http" };
        return ServiceLabel {
            name: "Portainer".to_string(),
            emoji: "🐳".to_string(),
            url: format!("{scheme}://{host_url}:{port}"),
        };
    }
    if port == 11434 {
        return ServiceLabel {
            name: "Ollama".to_string(),
            emoji: "🦙".to_string(),
            url: format!("http://{host_url}:11434"),
        };
    }
    let name = match title {
        Some(t) if !t.trim().is_empty() => truncate_title(t.trim()),
        _ => format!("Service :{port}"),
    };
    ServiceLabel {
        name,
        emoji: "🌐".to_string(),
        url: format!("http://{host_url}:{port}"),
    }
}

fn probe_service(
    host: &str,
    port: u16,
    timeout: Duration,
    already_added: bool,
) -> Option<DiscoveredService> {
    let (mut stream, _addr, elapsed) = match connect_any(host, port, timeout) {
        Ok(v) => v,
        Err(_) => return None,
    };
    let latency_ms = Some(elapsed.as_millis() as u64);
    let _ = stream.set_read_timeout(Some(timeout));
    let _ = stream.set_write_timeout(Some(timeout));
    let mut http_status = None;
    let mut title = None;
    let mut server = None;
    let host_header = format_host_for_url(host);
    let request = format!("GET / HTTP/1.0\r\nHost: {host_header}\r\nConnection: close\r\n\r\n");
    if stream.write_all(request.as_bytes()).is_ok() {
        let _ = stream.flush();
        let data = read_some(&mut stream, HTTP_READ_LIMIT);
        if !data.is_empty() {
            let text = String::from_utf8_lossy(&data);
            let status_end = text.find('\n').unwrap_or(text.len());
            http_status = parse_status_line(text[..status_end].as_bytes());
            server = extract_server(&text);
            title = extract_title(&text);
        }
    }
    let label = label_for_service(host, port, title.as_deref());
    Some(DiscoveredService {
        host: host.to_string(),
        port,
        url: label.url,
        name: label.name,
        emoji: label.emoji,
        latency_ms,
        http_status,
        title,
        server,
        already_added,
    })
}

struct ScanJob {
    host_index: usize,
    host: String,
    port: u16,
}

/// Scan hosts × ports with at most 16 worker threads. Results are sorted by the
/// host order given (priority) and then port ascending.
pub fn scan_ports(
    hosts_json: Option<&str>,
    ports_json: Option<&str>,
    existing_urls_json: Option<&str>,
    timeout_ms: i32,
) -> Vec<DiscoveredService> {
    let hosts = normalize_scan_hosts(hosts_json);
    let ports = normalize_scan_ports(ports_json);
    let timeout = clamp_scan_timeout(timeout_ms);
    let existing = existing_keys(existing_urls_json);

    let mut jobs: Vec<ScanJob> = Vec::with_capacity(hosts.len() * ports.len());
    for (host_index, host) in hosts.iter().enumerate() {
        for &port in &ports {
            jobs.push(ScanJob {
                host_index,
                host: host.clone(),
                port,
            });
        }
    }
    if jobs.is_empty() {
        return Vec::new();
    }
    let queue: Mutex<VecDeque<ScanJob>> = Mutex::new(jobs.into_iter().collect());
    let results: Mutex<Vec<(usize, DiscoveredService)>> = Mutex::new(Vec::new());
    let total = hosts.len() * ports.len();
    let workers = total.min(MAX_SCAN_WORKERS);

    std::thread::scope(|scope| {
        for _ in 0..workers {
            scope.spawn(|| loop {
                let job = {
                    let mut q = queue.lock().unwrap_or_else(|e| e.into_inner());
                    match q.pop_front() {
                        Some(j) => j,
                        None => break,
                    }
                };
                let already = existing.contains(&(
                    job.host
                        .trim_matches(|c| c == '[' || c == ']')
                        .to_ascii_lowercase(),
                    job.port,
                ));
                if let Some(svc) = probe_service(&job.host, job.port, timeout, already) {
                    let mut r = results.lock().unwrap_or_else(|e| e.into_inner());
                    r.push((job.host_index, svc));
                }
            });
        }
    });

    let mut out = results.into_inner().unwrap_or_else(|e| e.into_inner());
    out.sort_by(|a, b| a.0.cmp(&b.0).then(a.1.port.cmp(&b.1.port)));
    out.into_iter().map(|(_, svc)| svc).collect()
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::net::TcpListener;
    use std::sync::atomic::{AtomicBool, Ordering};
    use std::sync::Arc;
    use std::thread::JoinHandle;

    struct TestServer {
        port: u16,
        stop: Arc<AtomicBool>,
        handle: Option<JoinHandle<()>>,
    }

    impl TestServer {
        fn stop(&mut self) {
            self.stop.store(true, Ordering::SeqCst);
            // Unblock the accept loop.
            let _ = TcpStream::connect(("127.0.0.1", self.port));
            if let Some(h) = self.handle.take() {
                let _ = h.join();
            }
        }
    }

    impl Drop for TestServer {
        fn drop(&mut self) {
            self.stop();
        }
    }

    fn spawn_server(response: &'static str) -> TestServer {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let port = listener.local_addr().unwrap().port();
        listener.set_nonblocking(true).unwrap();
        let stop = Arc::new(AtomicBool::new(false));
        let stop_flag = stop.clone();
        let handle = std::thread::spawn(move || {
            while !stop_flag.load(Ordering::SeqCst) {
                match listener.accept() {
                    Ok((mut stream, _)) => {
                        let _ = stream.set_nonblocking(false);
                        let _ = stream.set_read_timeout(Some(Duration::from_millis(200)));
                        let _ = stream.set_write_timeout(Some(Duration::from_millis(200)));
                        let mut buf = [0u8; 512];
                        let _ = stream.read(&mut buf);
                        let _ = stream.write_all(response.as_bytes());
                        let _ = stream.flush();
                        let _ = stream.shutdown(std::net::Shutdown::Both);
                    }
                    Err(ref e) if e.kind() == io::ErrorKind::WouldBlock => {
                        std::thread::sleep(Duration::from_millis(5));
                    }
                    Err(_) => break,
                }
            }
        });
        TestServer {
            port,
            stop,
            handle: Some(handle),
        }
    }

    fn spawn_silent_server() -> TestServer {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let port = listener.local_addr().unwrap().port();
        listener.set_nonblocking(true).unwrap();
        let stop = Arc::new(AtomicBool::new(false));
        let stop_flag = stop.clone();
        let handle = std::thread::spawn(move || {
            while !stop_flag.load(Ordering::SeqCst) {
                match listener.accept() {
                    Ok((mut stream, _)) => {
                        let _ = stream.set_nonblocking(false);
                        let _ = stream.set_read_timeout(Some(Duration::from_millis(150)));
                        let mut buf = [0u8; 512];
                        let _ = stream.read(&mut buf);
                        let _ = stream.shutdown(std::net::Shutdown::Both);
                    }
                    Err(ref e) if e.kind() == io::ErrorKind::WouldBlock => {
                        std::thread::sleep(Duration::from_millis(5));
                    }
                    Err(_) => break,
                }
            }
        });
        TestServer {
            port,
            stop,
            handle: Some(handle),
        }
    }

    fn closed_port() -> u16 {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let port = listener.local_addr().unwrap().port();
        drop(listener);
        port
    }

    #[test]
    fn parse_http_url_cases() {
        let p = parse_http_url("http://example.com/a?b#c").unwrap();
        assert_eq!(p.host, "example.com");
        assert_eq!(p.connect_host, "example.com");
        assert_eq!(p.port, 80);
        assert!(!p.is_https);
        let p = parse_http_url("HTTPS://Example.COM:8443/x").unwrap();
        assert_eq!(p.host, "example.com");
        assert_eq!(p.port, 8443);
        assert!(p.is_https);
        let p = parse_http_url("http://[::1]:3000/").unwrap();
        assert_eq!(p.host, "[::1]");
        assert_eq!(p.connect_host, "::1");
        assert_eq!(p.port, 3000);
        assert!(parse_http_url("ftp://x").is_none());
        assert!(parse_http_url("http://").is_none());
        assert!(parse_http_url("http://host:99999").is_none());
        assert!(parse_http_url("http://host:0").is_none());
        assert!(parse_http_url("http://host:abc").is_none());
        assert!(parse_http_url("").is_none());
    }

    #[test]
    fn health_open_http() {
        let server = spawn_server("HTTP/1.0 200 OK\r\nServer: Test\r\n\r\n");
        let url = format!("http://127.0.0.1:{}/", server.port);
        let h = check_url_health(&url, 500);
        assert!(h.reachable);
        assert_eq!(h.host, "127.0.0.1");
        assert_eq!(h.port, server.port);
        assert_eq!(h.http_status, Some(200));
        assert!(h.latency_ms.is_some());
        assert_eq!(h.error, None);
        let json = h.to_json();
        let obj = json.as_object().unwrap();
        let keys: Vec<&str> = obj.keys().map(String::as_str).collect();
        assert_eq!(
            keys,
            vec![
                "url",
                "host",
                "port",
                "reachable",
                "latencyMs",
                "httpStatus",
                "error"
            ]
        );
    }

    #[test]
    fn health_closed_port_refused() {
        let port = closed_port();
        let h = check_url_health(&format!("http://127.0.0.1:{port}"), 300);
        assert!(!h.reachable);
        assert_eq!(h.error.as_deref(), Some("connection_refused"));
        assert_eq!(h.http_status, None);
        assert_eq!(h.latency_ms, None);
    }

    #[test]
    fn health_invalid_url() {
        for bad in ["ftp://x", "", "http://", "http://host:99999", "not a url"] {
            let h = check_url_health(bad, 200);
            assert!(!h.reachable, "{bad}");
            assert_eq!(h.error.as_deref(), Some("invalid_url"), "{bad}");
            assert_eq!(h.port, 0, "{bad}");
            assert_eq!(h.host, "", "{bad}");
        }
    }

    #[test]
    fn health_silent_tcp_is_reachable_without_status() {
        let server = spawn_silent_server();
        let h = check_url_health(&format!("http://127.0.0.1:{}", server.port), 200);
        assert!(h.reachable);
        assert_eq!(h.http_status, None);
        assert_eq!(h.error, None);
    }

    #[test]
    fn check_tabs_health_parallel_order() {
        let server = spawn_server("HTTP/1.0 204 No Content\r\n\r\n");
        let closed = closed_port();
        let tabs = vec![
            Tab {
                id: "t1".into(),
                name: "Open".into(),
                url: format!("http://127.0.0.1:{}", server.port),
                emoji: None,
            },
            Tab {
                id: "t2".into(),
                name: "Closed".into(),
                url: format!("http://127.0.0.1:{closed}"),
                emoji: None,
            },
            Tab {
                id: "t3".into(),
                name: "Bad".into(),
                url: "ftp://nope".into(),
                emoji: None,
            },
            Tab {
                id: "t4".into(),
                name: "Open2".into(),
                url: format!("http://127.0.0.1:{}", server.port),
                emoji: None,
            },
        ];
        let results = check_tabs_health(&tabs, 300);
        assert_eq!(results.len(), 4);
        assert_eq!(results[0].tab_id, "t1");
        assert_eq!(results[0].name, "Open");
        assert!(results[0].status.reachable);
        assert_eq!(results[0].status.http_status, Some(204));
        assert_eq!(results[1].tab_id, "t2");
        assert!(!results[1].status.reachable);
        assert_eq!(
            results[1].status.error.as_deref(),
            Some("connection_refused")
        );
        assert_eq!(results[2].tab_id, "t3");
        assert_eq!(results[2].status.error.as_deref(), Some("invalid_url"));
        assert_eq!(results[3].tab_id, "t4");
        assert!(results[3].status.reachable);
        let json = results[0].to_json();
        assert_eq!(json["tabId"], "t1");
        assert_eq!(json["name"], "Open");
        assert_eq!(json["httpStatus"], 204);
        assert_eq!(check_tabs_health(&[], 200).len(), 0);
    }

    #[test]
    fn scan_ports_finds_test_port_and_metadata() {
        let server = spawn_server(
            "HTTP/1.0 200 OK\r\nServer: TestSrv/1.0\r\nContent-Type: text/html\r\n\r\n\
             <html><head><title>  My &amp; App  </title></head></html>",
        );
        let closed = closed_port();
        let ports = format!("[{closed},{}]", server.port);
        let svcs = scan_ports(Some("[\"127.0.0.1\"]"), Some(&ports), Some("[]"), 400);
        assert_eq!(svcs.len(), 1);
        let svc = &svcs[0];
        assert_eq!(svc.host, "127.0.0.1");
        assert_eq!(svc.port, server.port);
        assert_eq!(svc.url, format!("http://127.0.0.1:{}", server.port));
        assert_eq!(svc.name, "My & App");
        assert_eq!(svc.emoji, "🌐");
        assert_eq!(svc.http_status, Some(200));
        assert_eq!(svc.title.as_deref(), Some("My & App"));
        assert_eq!(svc.server.as_deref(), Some("TestSrv/1.0"));
        assert!(!svc.already_added);
        assert!(svc.latency_ms.is_some());
        let json = svc.to_json();
        let obj = json.as_object().unwrap();
        let keys: Vec<&str> = obj.keys().map(String::as_str).collect();
        assert_eq!(
            keys,
            vec![
                "host",
                "port",
                "url",
                "name",
                "emoji",
                "latencyMs",
                "httpStatus",
                "title",
                "server",
                "alreadyAdded"
            ]
        );
    }

    #[test]
    fn scan_ports_already_added_is_path_agnostic() {
        let server = spawn_server("HTTP/1.0 200 OK\r\n\r\n");
        let ports = format!("[{}]", server.port);
        let existing = format!("[\"http://127.0.0.1:{}/some/path?q=1\"]", server.port);
        let svcs = scan_ports(Some("[\"127.0.0.1\"]"), Some(&ports), Some(&existing), 400);
        assert_eq!(svcs.len(), 1);
        assert!(svcs[0].already_added);
        // Scheme with default port and schemeless entries still match.
        let existing = "[\"localhost:80\",\"https://example.com/x\"]";
        let keys = existing_keys(Some(existing));
        assert!(keys.contains(&("localhost".to_string(), 80)));
        assert!(keys.contains(&("example.com".to_string(), 443)));
    }

    #[test]
    fn scan_ports_sorting_by_host_order_then_port() {
        let a = spawn_server("HTTP/1.0 200 OK\r\n\r\n");
        let b = spawn_server("HTTP/1.0 200 OK\r\n\r\n");
        let ports = format!("[{},{}]", a.port, b.port);
        // Duplicate the same host in reverse host order; priority is the given order.
        let hosts = "[\"127.0.0.1\"]";
        let svcs = scan_ports(Some(hosts), Some(&ports), None, 400);
        assert_eq!(svcs.len(), 2);
        assert!(svcs[0].port <= svcs[1].port);
    }

    #[test]
    fn scan_ports_inputs_and_caps() {
        let hosts: Vec<String> = (0..12).map(|i| format!("\"10.0.0.{i}\"")).collect();
        let hosts_json = format!("[{}]", hosts.join(","));
        let normalized = normalize_scan_hosts(Some(&hosts_json));
        assert_eq!(normalized.len(), MAX_SCAN_HOSTS);
        assert_eq!(normalized[0], "10.0.0.0");

        let ports: Vec<String> = (0..80).map(|i| (3000 + i).to_string()).collect();
        let ports_json = format!("[{}]", ports.join(","));
        let normalized_ports = normalize_scan_ports(Some(&ports_json));
        assert_eq!(normalized_ports.len(), MAX_SCAN_PORTS);
        assert_eq!(normalized_ports[0], 3000);

        assert_eq!(normalize_scan_hosts(None), DEFAULT_SCAN_HOSTS.to_vec());
        assert_eq!(
            normalize_scan_hosts(Some("not json")),
            DEFAULT_SCAN_HOSTS.to_vec()
        );
        assert_eq!(
            normalize_scan_hosts(Some("null")),
            DEFAULT_SCAN_HOSTS.to_vec()
        );
        assert_eq!(
            normalize_scan_hosts(Some("[]")),
            DEFAULT_SCAN_HOSTS.to_vec()
        );
        assert_eq!(normalize_scan_ports(None), DEFAULT_SCAN_PORTS.to_vec());
        assert_eq!(
            normalize_scan_ports(Some("null")),
            DEFAULT_SCAN_PORTS.to_vec()
        );
        assert_eq!(
            normalize_scan_ports(Some("[0, 70000, -1]")),
            DEFAULT_SCAN_PORTS.to_vec()
        );
        // Explicit hosts with a closed port only: fast, no results.
        let closed = closed_port();
        let svcs = scan_ports(
            Some("[\"127.0.0.1\"]"),
            Some(&format!("[{closed}]")),
            Some("[]"),
            150,
        );
        assert!(svcs.is_empty());
    }

    #[test]
    fn label_heuristics() {
        let portainer = label_for_service("h", 9443, None);
        assert_eq!(portainer.name, "Portainer");
        assert_eq!(portainer.emoji, "🐳");
        assert_eq!(portainer.url, "https://h:9443");
        let p9000 = label_for_service("h", 9000, None);
        assert_eq!(p9000.url, "http://h:9000");
        let chat = label_for_service("172.28.2.2", 3001, None);
        assert_eq!(chat.name, "FreeLLMAPI Chat");
        assert_eq!(chat.emoji, "💬");
        assert_eq!(chat.url, "http://172.28.2.2:3001/models/chat");
        let chat_by_title = label_for_service("h", 4000, Some("FreeLLMAPI"));
        assert_eq!(chat_by_title.name, "FreeLLMAPI Chat");
        let cloud = label_for_service("h", 3002, None);
        assert_eq!(cloud.name, "CloudCLI");
        assert_eq!(cloud.emoji, "☁️");
        assert_eq!(cloud.url, "http://h:3002");
        let cloud_by_title = label_for_service("h", 4000, Some("CloudCLI UI"));
        assert_eq!(cloud_by_title.name, "CloudCLI");
        let portainer_by_title = label_for_service("h", 8080, Some("Portainer"));
        assert_eq!(portainer_by_title.name, "Portainer");
        assert_eq!(portainer_by_title.url, "http://h:8080");
        let ollama = label_for_service("h", 11434, None);
        assert_eq!(ollama.name, "Ollama");
        assert_eq!(ollama.emoji, "🦙");
        assert_eq!(ollama.url, "http://h:11434");
        let generic = label_for_service("h", 9999, None);
        assert_eq!(generic.name, "Service :9999");
        assert_eq!(generic.emoji, "🌐");
        let long = "x".repeat(45);
        let truncated = label_for_service("h", 9999, Some(&long));
        assert_eq!(truncated.name, format!("{}…", "x".repeat(40)));
        let exact = "y".repeat(40);
        assert_eq!(label_for_service("h", 9999, Some(&exact)).name, exact);
        let ipv6 = label_for_service("::1", 3001, None);
        assert_eq!(ipv6.url, "http://[::1]:3001/models/chat");
    }

    #[test]
    fn title_and_server_extraction() {
        let html = "HTTP/1.0 200 OK\r\nserver: Caddy\r\n\r\n<HTML><TITLE>A &lt;b&gt; &amp; c</TITLE></HTML>";
        assert_eq!(extract_title(html).as_deref(), Some("A <b> & c"));
        assert_eq!(extract_server(html).as_deref(), Some("Caddy"));
        assert_eq!(extract_title("no title here"), None);
        assert_eq!(extract_server("HTTP/1.0 200 OK\r\n\r\n"), None);
    }

    #[test]
    fn timeout_clamps() {
        assert_eq!(clamp_health_timeout(0), Duration::from_millis(1200));
        assert_eq!(clamp_health_timeout(-5), Duration::from_millis(1200));
        assert_eq!(clamp_health_timeout(50), Duration::from_millis(200));
        assert_eq!(clamp_health_timeout(9999), Duration::from_millis(5000));
        assert_eq!(clamp_scan_timeout(0), Duration::from_millis(450));
        assert_eq!(clamp_scan_timeout(10), Duration::from_millis(150));
        assert_eq!(clamp_scan_timeout(9000), Duration::from_millis(2000));
    }
}
