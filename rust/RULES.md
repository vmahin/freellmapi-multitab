# RULES

Behavior the core implements and must keep (v1.2):

1. `Tab.toJson` writes keys in the order `id, name, url, emoji`, and writes `emoji` as `""` when
   there is none. `Tab.fromJson` treats a missing or empty `emoji` as `null`, and fails on a
   missing `id`, `name` or `url`.
2. Default tabs: Chat (`"Chat"`, `http://172.28.2.2:3001/models/chat`, `💬`) and CloudCLI
   (`"CloudCLI"`, `http://172.28.2.2:3002`, `☁️`).
3. `normalize_url` trims the input; empty → `""` (never `https://`).
4. An explicit `http://` or `https://` scheme (any case) is lowercased in the scheme prefix only;
   the rest of the URL is unchanged.
5. Any other scheme token matching `^[A-Za-z][A-Za-z0-9+.-]*:` before the first `/`, `?` or `#`
   is disallowed, except a `host:<digits>` authority (`localhost:4001`, `example.com:8080`).
   `normalize_url` returns disallowed input unchanged; validation in add/edit rejects it with
   `"invalid"`.
6. Local host detection inspects only the authority (up to the first `/`, `?`, `#`):
   - exact `localhost` or `localhost:<digits>` (case-insensitive; never `localhostfoo`);
   - exact dotted-quad IPv4 (four octets each `0..=255`), optional `:<digits>`;
   - bracketed IPv6 `[...]` with optional `:<digits>`;
   - a host ending in `.local` (case-insensitive, longer than `.local`).
   Local authorities get `http://`; everything else gets `https://`.
7. Scheme-only URLs (`http://`, `https://`, any case) are invalid in add/edit.
8. Adding a tab trims name, URL and emoji; rejects empty name, empty URL, scheme-only or
   disallowed-scheme URL, and a duplicate URL; whitespace-only emoji becomes none.
9. Editing a tab validates emptiness and URL scheme before normalizing (no `https://` quirk),
   checks duplicates against all other tabs (`i != index`), keeps the tab `id`, normalizes the
   emoji to none when blank, and reports whether the URL changed.
10. Deleting refuses when one tab remains (`last`); a missing index is `notFound`; when the
    deleted tab was active, the next active tab is the first remaining tab.
11. Moving a tab only happens when `index + direction` stays in range.
12. The initial tab is the last active id if it still exists, otherwise the first tab.
13. Data URL decoding: base64 payload after the first comma with whitespace ignored; non-base64
    `data:` URLs are percent-decoded only (`%XX`; `+` stays literal). A bare payload with no
    `data:` scheme is decoded as base64. `parse_data_url_meta` returns
    `{"mime":str,"isBase64":bool}` (default mime `text/plain`).
14. Download host policy (`is_allowed_download_host`): allow only local/private hosts
    (`localhost`, `::1`, `*.local`, 127/8, 10/8, 172.16/12, 192.168/16, 169.254/16, fc00::/7,
    fe80::/10) or a host matching one of the configured tabs; fail closed on parse errors.
15. Health checks (`check_url_health` / `check_tabs_health`): parse `http://`/`https://` only
    (default ports 80/443); TCP connect timeout clamped 200..=5000 ms (default 1200); `http://`
    sends `HEAD / HTTP/1.0` with an 800 ms read timeout to capture the status; TCP success is
    `reachable: true` even if the HTTP read fails. Error tokens: `connection_refused`, `timeout`,
    `dns_error`, `network_unreachable`, `invalid_url`, or a short snake_case token. Tab checks run
    concurrently (max 8 workers) and keep input order, with `tabId` and `name` added.
16. Port scan (`scan_ports`): default hosts `172.28.2.2, 127.0.0.1, 172.28.1.7`, default ports
    `3000,3001,3002,3003,3004,3005,4000,4001,5000,5173,7860,8000,8080,8081,8888,9000,9443,11434`;
    cap 8 hosts and 64 ports; timeout clamped 150..=2000 ms (default 450); max 16 worker threads.
    Open ports are probed with `GET / HTTP/1.0` (read up to 4 KB) for status, `<title>` (entities
    decoded) and `Server` header. Heuristics: 3001 or title contains `freellm` → FreeLLMAPI
    Chat/💬/`http://host:3001/models/chat`; 3002 or title contains `cloudcli` → CloudCLI/☁️;
    9000/9443 or title contains `portainer` → Portainer/🐳 (https for 9443); 11434 → Ollama/🦙;
    otherwise the title (truncated to 40 chars + `…`) or `Service :<port>`, emoji 🌐. `alreadyAdded`
    compares normalized `host:port` against existing URLs (path ignored). Results sort by the
    given host order, then port ascending.

To add a rule: `rust-anything rules . --add "<rule>"` from the repository root.
