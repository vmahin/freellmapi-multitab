//! Transfer helpers shared by the upload picker and the download engine.
//!
//! Everything here is pure: no I/O, no Android types, so every rule is unit
//! tested on the host and reached from Kotlin through JNI.

/// Extension → MIME type table.
///
/// Covers the media/docs the app expects plus the dev/AI-studio files Android's
/// `MimeTypeMap` frequently does not know (code, config, logs, transcripts).
const EXTENSION_MIME: &[(&str, &str)] = &[
    // Images
    ("png", "image/png"),
    ("jpg", "image/jpeg"),
    ("jpeg", "image/jpeg"),
    ("webp", "image/webp"),
    ("gif", "image/gif"),
    ("bmp", "image/bmp"),
    ("svg", "image/svg+xml"),
    ("ico", "image/x-icon"),
    ("heic", "image/heic"),
    ("heif", "image/heif"),
    ("avif", "image/avif"),
    // Video
    ("mp4", "video/mp4"),
    ("m4v", "video/x-m4v"),
    ("mkv", "video/x-matroska"),
    ("webm", "video/webm"),
    ("mov", "video/quicktime"),
    ("avi", "video/x-msvideo"),
    ("3gp", "video/3gpp"),
    ("ts", "video/mp2t"),
    // Audio
    ("mp3", "audio/mpeg"),
    ("wav", "audio/wav"),
    ("m4a", "audio/mp4"),
    ("ogg", "audio/ogg"),
    ("opus", "audio/opus"),
    ("flac", "audio/flac"),
    ("aac", "audio/aac"),
    // Documents
    ("pdf", "application/pdf"),
    ("doc", "application/msword"),
    (
        "docx",
        "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
    ),
    (
        "xls",
        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
    ),
    (
        "xlsx",
        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
    ),
    (
        "ppt",
        "application/vnd.openxmlformats-officedocument.presentationml.presentation",
    ),
    (
        "pptx",
        "application/vnd.openxmlformats-officedocument.presentationml.presentation",
    ),
    ("odt", "application/vnd.oasis.opendocument.text"),
    ("ods", "application/vnd.oasis.opendocument.spreadsheet"),
    ("epub", "application/epub+zip"),
    ("rtf", "application/rtf"),
    // Subtitles and plain text
    ("srt", "application/x-subrip"),
    ("vtt", "text/vtt"),
    ("ass", "text/x-ssa"),
    ("ssa", "text/x-ssa"),
    ("txt", "text/plain"),
    ("log", "text/plain"),
    ("md", "text/markdown"),
    ("markdown", "text/markdown"),
    // Data / config
    ("json", "application/json"),
    ("jsonl", "application/x-ndjson"),
    ("ndjson", "application/x-ndjson"),
    ("csv", "text/csv"),
    ("tsv", "text/tab-separated-values"),
    ("yaml", "application/yaml"),
    ("yml", "application/yaml"),
    ("toml", "application/toml"),
    ("ini", "text/plain"),
    ("conf", "text/plain"),
    ("cfg", "text/plain"),
    ("env", "text/plain"),
    ("xml", "application/xml"),
    ("html", "text/html"),
    ("htm", "text/html"),
    ("css", "text/css"),
    ("sql", "application/sql"),
    ("sh", "application/x-sh"),
    ("bash", "application/x-sh"),
    ("zsh", "application/x-sh"),
    ("py", "text/x-python"),
    ("js", "text/javascript"),
    ("mjs", "text/javascript"),
    ("cjs", "text/javascript"),
    ("jsx", "text/javascript"),
    ("tsx", "text/typescript"),
    ("rs", "text/rust"),
    ("kt", "text/x-kotlin"),
    ("kts", "text/x-kotlin"),
    ("java", "text/x-java-source"),
    ("c", "text/x-c"),
    ("h", "text/x-c"),
    ("cpp", "text/x-c++"),
    ("cc", "text/x-c++"),
    ("hpp", "text/x-c++"),
    ("go", "text/x-go"),
    ("rb", "text/x-ruby"),
    ("php", "text/x-php"),
    ("swift", "text/x-swift"),
    ("lua", "text/x-lua"),
    // Archives and packages
    ("zip", "application/zip"),
    ("tar", "application/x-tar"),
    ("gz", "application/gzip"),
    ("tgz", "application/gzip"),
    ("bz2", "application/x-bzip2"),
    ("xz", "application/x-xz"),
    ("7z", "application/x-7z-compressed"),
    ("rar", "application/vnd.rar"),
    ("apk", "application/vnd.android.package-archive"),
    ("jar", "application/java-archive"),
    // Fonts and misc
    ("ttf", "font/ttf"),
    ("otf", "font/otf"),
    ("woff", "font/woff"),
    ("woff2", "font/woff2"),
];

/// MIME type → preferred extension. Built from [`EXTENSION_MIME`], first entry wins.
fn mime_to_extension(mime: &str) -> Option<&'static str> {
    let mime = mime.trim().to_ascii_lowercase();
    // Prefer the canonical extension where several map to one type (jpg before jpeg, etc).
    const PREFERRED: &[(&str, &str)] = &[
        ("image/jpeg", "jpg"),
        ("video/mp4", "mp4"),
        ("audio/mpeg", "mp3"),
        ("text/plain", "txt"),
        ("text/markdown", "md"),
        ("application/json", "json"),
        ("text/csv", "csv"),
        ("application/zip", "zip"),
        ("application/gzip", "gz"),
        ("application/yaml", "yaml"),
        ("text/javascript", "js"),
        ("text/x-c", "c"),
        ("text/x-c++", "cpp"),
        ("application/x-sh", "sh"),
    ];
    if let Some((_, ext)) = PREFERRED.iter().find(|(m, _)| *m == mime) {
        return Some(ext);
    }
    EXTENSION_MIME
        .iter()
        .find(|(_, m)| *m == mime)
        .map(|(ext, _)| *ext)
}

/// True for `type/subtype` and `type/*`.
fn is_valid_mime(value: &str) -> bool {
    let Some((kind, subtype)) = value.split_once('/') else {
        return false;
    };
    if kind.is_empty() || subtype.is_empty() || subtype.contains('/') {
        return false;
    }
    let ok = |s: &str| {
        s.chars()
            .all(|c| c.is_ascii_alphanumeric() || matches!(c, '.' | '+' | '-' | '_' | '*'))
    };
    ok(kind) && ok(subtype)
}

/// The only MIME filter that never locks a user out of a file.
const ANY_FILE: &str = "*/*";

/// Broad media families an `ACTION_OPEN_DOCUMENT` filter may safely keep.
const SAFE_FAMILIES: &[&str] = &["image/*", "video/*", "audio/*"];

/// Turn a WebView `accept` list into MIME types for the file picker.
///
/// Returns `["*/*"]` whenever the input is empty, blank, already `*/*`, or
/// contains anything that is not a confident MIME type — an unknown extension,
/// a bare `.bak`/`.dark`/dotfile, or a malformed string. Picking a file must
/// never be blocked by a filter we cannot fully understand.
pub fn resolve_accept_types(raw_types: &[String]) -> Vec<String> {
    let mut out: Vec<String> = Vec::new();
    let mut wildcard = false;

    for raw in raw_types {
        for part in raw.split(',') {
            let token = part.trim().to_ascii_lowercase();
            if token.is_empty() || token == ANY_FILE {
                wildcard = true;
                continue;
            }
            if token.contains('/') {
                if is_valid_mime(&token) {
                    if !out.iter().any(|v| v == &token) {
                        out.push(token);
                    }
                } else {
                    // Malformed MIME string.
                    wildcard = true;
                }
                continue;
            }
            // Extension (with or without a leading dot).
            let ext = token.trim_start_matches('.');
            match EXTENSION_MIME.iter().find(|(e, _)| *e == ext) {
                Some((_, mime)) => {
                    let mime = (*mime).to_string();
                    if !out.iter().any(|v| v == &mime) {
                        out.push(mime);
                    }
                }
                // Unknown extension: never filter.
                None => wildcard = true,
            }
        }
    }

    if wildcard || out.is_empty() {
        return vec![ANY_FILE.to_string()];
    }
    out
}

/// Whether a resolved list can safely be handed to `ACTION_OPEN_DOCUMENT`.
///
/// Only pure media families qualify. Documents, archives, text, code and even
/// `application/pdf` stay on the unfiltered picker: OEM DocumentsUI builds
/// (TECNO/HiOS included) hide files whose MediaStore entry does not match the
/// requested type, and archives/text are routinely stored as
/// `application/octet-stream`.
pub fn is_safe_picker_filter(resolved: &[String]) -> bool {
    !resolved.is_empty() && resolved.iter().all(|m| SAFE_FAMILIES.contains(&m.as_str()))
}

/// Characters that are illegal in a filename on Android/Windows or that are
/// control characters.
fn is_illegal_filename_char(c: char) -> bool {
    c.is_control() || matches!(c, '/' | '\\' | '<' | '>' | ':' | '"' | '|' | '?' | '*')
}

const MAX_NAME_CHARS: usize = 180;

/// Make a display name safe to write to Downloads.
///
/// Strips directories and `..`, replaces illegal and control characters with
/// `_`, trims surrounding dots/spaces, caps the length at 180 characters while
/// keeping the extension, and appends the extension for `mime` when the name
/// has none — never doubling it.
pub fn sanitize_filename(name: &str, mime: Option<&str>, fallback: &str) -> String {
    let base = name.replace('\\', "/");
    let leaf = base.rsplit('/').next().unwrap_or("");
    // Remove traversal segments before replacing separators.
    let without_traversal = leaf.replace("..", "");
    let mut cleaned: String = without_traversal
        .chars()
        .map(|c| if is_illegal_filename_char(c) { '_' } else { c })
        .collect();
    cleaned = cleaned
        .trim_matches(|c: char| c == '.' || c == ' ')
        .to_string();

    if cleaned.is_empty() {
        cleaned = fallback.to_string();
    }
    if cleaned.is_empty() {
        cleaned = "download".to_string();
    }

    // Extension handling.
    let current_ext = cleaned
        .rsplit_once('.')
        .filter(|(stem, ext)| !stem.is_empty() && !ext.is_empty() && !ext.contains(' '));
    if current_ext.is_none() {
        if let Some(ext) = mime.and_then(mime_to_extension) {
            // Do not append if the name already ends with that extension in another
            // case, or if it already ends with ".ext" as its last segment.
            let lower = cleaned.to_ascii_lowercase();
            let suffix = format!(".{}", ext.to_ascii_lowercase());
            if !lower.ends_with(&suffix) {
                cleaned.push('.');
                cleaned.push_str(ext);
            }
        }
    }

    truncate_preserving_extension(&cleaned, MAX_NAME_CHARS)
}

/// Cap `name` at `max` characters, shortening the stem and keeping the extension.
fn truncate_preserving_extension(name: &str, max: usize) -> String {
    if name.chars().count() <= max {
        return name.to_string();
    }
    let (stem, ext) = match name.rsplit_once('.') {
        Some((stem, ext)) if !stem.is_empty() && !ext.is_empty() => (stem, Some(ext)),
        _ => (name, None),
    };
    let ext_suffix = ext.map(|e| format!(".{e}")).unwrap_or_default();
    let ext_len = ext_suffix.chars().count();
    let keep = max.saturating_sub(ext_len).max(1);
    let mut out: String = stem.chars().take(keep).collect();
    out = out.trim_end_matches(['.', ' ']).to_string();
    if out.is_empty() {
        out.push('_');
    }
    out.push_str(&ext_suffix);
    out
}

/// Percent-decode a byte sequence, leaving malformed escapes untouched.
fn percent_decode(input: &str) -> Vec<u8> {
    let bytes = input.as_bytes();
    let mut out = Vec::with_capacity(bytes.len());
    let mut i = 0;
    while i < bytes.len() {
        if bytes[i] == b'%' && i + 2 < bytes.len() {
            let hex = std::str::from_utf8(&bytes[i + 1..i + 3]).ok();
            if let Some(value) = hex.and_then(|h| u8::from_str_radix(h, 16).ok()) {
                out.push(value);
                i += 3;
                continue;
            }
        }
        out.push(bytes[i]);
        i += 1
    }
    out
}

/// Read the filename out of a `Content-Disposition` header.
///
/// Prefers RFC 5987 `filename*=UTF-8''…`, then quoted `filename="…"`, then
/// unquoted `filename=…`. `None` when the header carries no usable name.
pub fn parse_content_disposition_filename(header: &str) -> Option<String> {
    let lower = header.to_ascii_lowercase();

    // RFC 5987: filename*=charset'lang'value
    let mut search_from = 0;
    while let Some(pos) = lower[search_from..].find("filename*=") {
        let start = search_from + pos + "filename*=".len();
        let rest = &header[start..];
        let end = rest.find(';').unwrap_or(rest.len());
        let value = rest[..end].trim().trim_matches('"');
        // charset'lang'percent-encoded
        let mut parts = value.splitn(3, '\'');
        let charset = parts.next().unwrap_or("").trim().to_ascii_lowercase();
        let _lang = parts.next();
        let encoded = parts.next()?;
        if charset == "utf-8" || charset.is_empty() {
            let decoded = String::from_utf8_lossy(&percent_decode(encoded)).to_string();
            if let Some(name) = finish_disposition_name(&decoded) {
                return Some(name);
            }
        }
        search_from = start;
        if search_from >= header.len() {
            break;
        }
    }

    // Plain filename= (quoted or not); avoid matching filename*= again.
    let mut search_from = 0;
    while let Some(pos) = lower[search_from..].find("filename=") {
        let start = search_from + pos + "filename=".len();
        let rest = &header[start..];
        let (value, consumed) = if let Some(stripped) = rest.strip_prefix('"') {
            match stripped.find('"') {
                Some(q) => (&stripped[..q], q + 2),
                None => (stripped, stripped.len()),
            }
        } else {
            let end = rest.find(';').unwrap_or(rest.len());
            (rest[..end].trim(), end)
        };
        if let Some(name) = finish_disposition_name(value) {
            return Some(name);
        }
        search_from = start + consumed.min(rest.len());
        if search_from >= header.len() {
            break;
        }
    }
    None
}

fn finish_disposition_name(raw: &str) -> Option<String> {
    let name = raw.trim().trim_matches('"').trim();
    if name.is_empty() {
        return None;
    }
    Some(name.to_string())
}

#[cfg(test)]
mod tests {
    use super::*;

    fn v(items: &[&str]) -> Vec<String> {
        items.iter().map(|s| s.to_string()).collect()
    }

    #[test]
    fn empty_and_blank_accept_lists_allow_everything() {
        assert_eq!(resolve_accept_types(&[]), vec!["*/*".to_string()]);
        assert_eq!(resolve_accept_types(&v(&[""])), vec!["*/*".to_string()]);
        assert_eq!(resolve_accept_types(&v(&["   "])), vec!["*/*".to_string()]);
        assert_eq!(resolve_accept_types(&v(&["*/*"])), vec!["*/*".to_string()]);
    }

    #[test]
    fn known_media_families_are_kept_and_deduplicated() {
        assert_eq!(
            resolve_accept_types(&v(&["image/*", "video/*"])),
            vec!["image/*".to_string(), "video/*".to_string()]
        );
        assert_eq!(
            resolve_accept_types(&v(&["IMAGE/*, video/*", "image/*"])),
            vec!["image/*".to_string(), "video/*".to_string()]
        );
        assert_eq!(
            resolve_accept_types(&v(&["audio/*", "text/*", "application/*"])),
            vec![
                "audio/*".to_string(),
                "text/*".to_string(),
                "application/*".to_string()
            ]
        );
    }

    #[test]
    fn commas_are_flattened_and_lowercased() {
        assert_eq!(
            resolve_accept_types(&v(&["image/*,.PDF, Text/Plain "])),
            vec![
                "image/*".to_string(),
                "application/pdf".to_string(),
                "text/plain".to_string()
            ]
        );
    }

    #[test]
    fn extension_lists_map_to_mime_types() {
        let got = resolve_accept_types(&v(&[".srt,.mp4"]));
        assert_eq!(got, vec!["application/x-subrip", "video/mp4"]);
        let got = resolve_accept_types(&v(&["csv", "zip", "md"]));
        assert_eq!(got, vec!["text/csv", "application/zip", "text/markdown"]);
        let got = resolve_accept_types(&v(&[".jsonl", ".yaml", ".env", ".rs"]));
        assert!(got.contains(&"application/x-ndjson".to_string()));
        assert!(got.contains(&"application/yaml".to_string()));
        assert!(got.contains(&"text/plain".to_string()));
        assert!(got.contains(&"text/rust".to_string()));
    }

    #[test]
    fn unknown_extension_locks_nothing_out() {
        // The critical rule: one unknown entry means every file must stay selectable.
        assert_eq!(
            resolve_accept_types(&v(&[".srt,.mp4,.custom"])),
            vec!["*/*"]
        );
        assert_eq!(resolve_accept_types(&v(&[".bak"])), vec!["*/*"]);
        assert_eq!(resolve_accept_types(&v(&[".dark"])), vec!["*/*"]);
        // Dotfiles are unknown on purpose; only `.env` is mapped (used by AI/dev tooling).
        assert_eq!(resolve_accept_types(&v(&[".gitignore"])), vec!["*/*"]);
        assert_eq!(resolve_accept_types(&v(&[".dotfile"])), vec!["*/*"]);
        // A well-formed but uncommon MIME type is a real type, not an unknown
        // extension, so it is kept (the picker itself still falls back to */*).
        assert_eq!(
            resolve_accept_types(&v(&["application/x-unknown"])),
            vec!["application/x-unknown"]
        );
    }

    #[test]
    fn malformed_mime_strings_lock_nothing_out() {
        assert_eq!(resolve_accept_types(&v(&["not a mime"])), vec!["*/*"]);
        assert_eq!(resolve_accept_types(&v(&["image/"])), vec!["*/*"]);
        assert_eq!(resolve_accept_types(&v(&["/png"])), vec!["*/*"]);
        assert_eq!(resolve_accept_types(&v(&["image/png/extra"])), vec!["*/*"]);
    }

    #[test]
    fn only_media_families_are_safe_picker_filters() {
        assert!(is_safe_picker_filter(&resolve_accept_types(&v(&[
            "image/*"
        ]))));
        assert!(is_safe_picker_filter(&resolve_accept_types(&v(&[
            "image/*,video/*,audio/*"
        ]))));
        // Everything else must fall back to the unfiltered picker.
        assert!(!is_safe_picker_filter(&resolve_accept_types(&v(&[
            "application/pdf"
        ]))));
        assert!(!is_safe_picker_filter(&resolve_accept_types(&v(&[".csv"]))));
        assert!(!is_safe_picker_filter(&resolve_accept_types(&v(&[".zip"]))));
        assert!(!is_safe_picker_filter(&resolve_accept_types(&v(&[]))));
        assert!(!is_safe_picker_filter(&resolve_accept_types(&v(&["*/*"]))));
        assert!(!is_safe_picker_filter(&resolve_accept_types(&v(&[
            "image/*,application/pdf"
        ]))));
    }

    #[test]
    fn sanitize_strips_paths_and_traversal() {
        assert_eq!(
            sanitize_filename("../../etc/passwd", None, "download"),
            "passwd"
        );
        assert_eq!(
            sanitize_filename("C:\\Windows\\evil.mp4", None, "download"),
            "evil.mp4"
        );
        assert_eq!(
            sanitize_filename("..\\..\\x.mp4", None, "download"),
            "x.mp4"
        );
        assert_eq!(
            sanitize_filename("/data/local/tmp/a.mp4", None, "download"),
            "a.mp4"
        );
    }

    #[test]
    fn sanitize_replaces_illegal_and_control_characters() {
        assert_eq!(
            sanitize_filename("a<b>c:d\"e|f?g*h.txt", None, "download"),
            "a_b_c_d_e_f_g_h.txt"
        );
        assert_eq!(
            sanitize_filename("tab\there\nname.txt", None, "download"),
            "tab_here_name.txt"
        );
    }

    #[test]
    fn sanitize_trims_dots_and_spaces_and_uses_fallback() {
        assert_eq!(sanitize_filename("  ..name..  ", None, "download"), "name");
        assert_eq!(sanitize_filename("", None, "fallback.bin"), "fallback.bin");
        assert_eq!(sanitize_filename("   ", None, "fallback"), "fallback");
        assert_eq!(sanitize_filename("...", None, ""), "download");
    }

    #[test]
    fn sanitize_appends_extension_from_mime_without_doubling() {
        assert_eq!(
            sanitize_filename("movie", Some("video/mp4"), "download"),
            "movie.mp4"
        );
        assert_eq!(
            sanitize_filename("movie.mp4", Some("video/mp4"), "download"),
            "movie.mp4"
        );
        assert_eq!(
            sanitize_filename("movie.MP4", Some("video/mp4"), "download"),
            "movie.MP4"
        );
        assert_eq!(
            sanitize_filename("clip", Some("audio/mpeg"), "download"),
            "clip.mp3"
        );
        // Unknown mime: leave the name alone.
        assert_eq!(
            sanitize_filename("clip", Some("application/x-nope"), "download"),
            "clip"
        );
    }

    #[test]
    fn sanitize_caps_length_but_keeps_the_extension() {
        let long = format!("{}.mp4", "x".repeat(300));
        let out = sanitize_filename(&long, None, "download");
        assert_eq!(out.chars().count(), 180);
        assert!(out.ends_with(".mp4"));
        assert!(out.starts_with('x'));

        let no_ext = "y".repeat(250);
        let out = sanitize_filename(&no_ext, None, "download");
        assert_eq!(out.chars().count(), 180);
        assert!(out.chars().all(|c| c == 'y'));
    }

    #[test]
    fn sanitize_never_returns_an_empty_name() {
        for input in ["", " ", "/", "\\", "..", "/..", "\u{0000}"] {
            let out = sanitize_filename(input, None, "");
            assert!(!out.is_empty(), "input {input:?} produced an empty name");
        }
    }

    #[test]
    fn content_disposition_rfc5987_utf8() {
        assert_eq!(
            parse_content_disposition_filename(
                "attachment; filename*=UTF-8''caf%C3%A9%20movie.mp4"
            ),
            Some("café movie.mp4".to_string())
        );
        assert_eq!(
            parse_content_disposition_filename(
                "attachment; filename*=utf-8'en'%E6%97%A5%E6%9C%AC%E8%AA%9E.mp4"
            ),
            Some("日本語.mp4".to_string())
        );
    }

    #[test]
    fn content_disposition_quoted_and_unquoted() {
        assert_eq!(
            parse_content_disposition_filename("attachment; filename=\"my file.mp4\""),
            Some("my file.mp4".to_string())
        );
        assert_eq!(
            parse_content_disposition_filename("attachment; filename=foo.mp4"),
            Some("foo.mp4".to_string())
        );
        assert_eq!(
            parse_content_disposition_filename("attachment; filename=foo.mp4; size=12"),
            Some("foo.mp4".to_string())
        );
    }

    #[test]
    fn content_disposition_prefers_rfc5987() {
        assert_eq!(
            parse_content_disposition_filename(
                "attachment; filename=\"fallback.mp4\"; filename*=UTF-8''preferred%20name.mp4"
            ),
            Some("preferred name.mp4".to_string())
        );
    }

    #[test]
    fn content_disposition_absent_or_empty() {
        assert_eq!(parse_content_disposition_filename("attachment"), None);
        assert_eq!(
            parse_content_disposition_filename("attachment; filename=\"\""),
            None
        );
        assert_eq!(
            parse_content_disposition_filename("attachment; filename="),
            None
        );
        assert_eq!(parse_content_disposition_filename(""), None);
    }

    #[test]
    fn content_disposition_malformed_percent_escapes_survive() {
        assert_eq!(
            parse_content_disposition_filename("attachment; filename*=UTF-8''bad%ZZname.mp4"),
            Some("bad%ZZname.mp4".to_string())
        );
    }
}
