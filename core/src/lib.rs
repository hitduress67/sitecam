//! SiteCam core — original, clean-room implementation.
//!
//! Domain logic for job-site photo/video documentation that saves
//! straight to the user's own server: projects, timestamp/GPS-stamped
//! captures, checklists, integrity hashing, shareable HTML reports,
//! upload paths and AWS Signature Version 4 signing for S3-compatible
//! storage. No accounts, no default cloud, no trackers — the only
//! server involved is the one the user configures.

use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};

pub const VERSION: &str = "0.3.0";
pub const CODENAME: &str = "Markup";

pub fn version_string() -> String {
    format!("SiteCam {VERSION} \"{CODENAME}\" (core)")
}

/// A job / site. Captures and checklist items belong to a project.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct Project {
    pub id: String,
    pub name: String,
    #[serde(default)]
    pub client: String,
    #[serde(default)]
    pub address: String,
    /// Unix seconds.
    pub created_at: i64,
    #[serde(default)]
    pub captures: Vec<Capture>,
    #[serde(default)]
    pub checklist: Vec<ChecklistItem>,
    /// Before/after pairs referencing capture ids (0.3.0).
    #[serde(default)]
    pub pairs: Vec<BeforeAfterPair>,
    /// Named walkthrough sequences of capture ids (0.3.0).
    #[serde(default)]
    pub sequences: Vec<Walkthrough>,
}

impl Project {
    pub fn new(id: impl Into<String>, name: impl Into<String>, created_at: i64) -> Self {
        Self {
            id: id.into(),
            name: name.into(),
            client: String::new(),
            address: String::new(),
            created_at,
            captures: Vec::new(),
            checklist: Vec::new(),
            pairs: Vec::new(),
            sequences: Vec::new(),
        }
    }
    pub fn to_json(&self) -> Result<String, serde_json::Error> {
        serde_json::to_string_pretty(self)
    }
    pub fn from_json(s: &str) -> Result<Self, serde_json::Error> {
        serde_json::from_str(s)
    }
    /// Captures newest first (taken_at descending, id as tiebreak) —
    /// the order the photo grid and viewer present them in.
    pub fn captures_newest_first(&self) -> Vec<&Capture> {
        let mut out: Vec<&Capture> = self.captures.iter().collect();
        out.sort_by(|a, b| b.taken_at.cmp(&a.taken_at).then_with(|| a.id.cmp(&b.id)));
        out
    }
    /// Captures carrying `tag` (case-insensitive, surrounding space ignored).
    pub fn captures_with_tag<'a>(&'a self, tag: &str) -> Vec<&'a Capture> {
        let want = tag.trim();
        self.captures
            .iter()
            .filter(|c| c.tags.iter().any(|t| t.trim().eq_ignore_ascii_case(want)))
            .collect()
    }
    pub fn capture(&self, id: &str) -> Option<&Capture> {
        self.captures.iter().find(|c| c.id == id)
    }
    /// Add/replace a before/after pair. Both captures must exist and
    /// differ; any existing pair touching either capture is replaced,
    /// so a capture belongs to at most one pair.
    pub fn add_pair(&mut self, pair: BeforeAfterPair) -> Result<(), String> {
        if pair.before_id == pair.after_id {
            return Err("before and after must be different captures".into());
        }
        for id in [&pair.before_id, &pair.after_id] {
            if self.capture(id).is_none() {
                return Err(format!("unknown capture {id}"));
            }
        }
        self.pairs.retain(|p| {
            p.before_id != pair.before_id && p.after_id != pair.before_id
                && p.before_id != pair.after_id && p.after_id != pair.after_id
        });
        self.pairs.push(pair);
        Ok(())
    }
    pub fn pair_for(&self, capture_id: &str) -> Option<&BeforeAfterPair> {
        self.pairs.iter().find(|p| p.before_id == capture_id || p.after_id == capture_id)
    }
    /// Latest captures tagged `before` / `after` (case-insensitive).
    pub fn tagged_before_after(&self) -> Option<(&Capture, &Capture)> {
        let latest = |tag: &str| {
            self.captures_with_tag(tag).into_iter()
                .max_by(|a, b| a.taken_at.cmp(&b.taken_at).then_with(|| a.id.cmp(&b.id)))
        };
        match (latest("before"), latest("after")) {
            (Some(b), Some(a)) if b.id != a.id => Some((b, a)),
            _ => None,
        }
    }
    /// Captures of a walkthrough in sequence order; ids that no longer
    /// exist are skipped, duplicates after the first are dropped.
    pub fn sequence_captures<'a>(&'a self, seq: &Walkthrough) -> Vec<&'a Capture> {
        let mut seen = std::collections::HashSet::new();
        seq.capture_ids.iter()
            .filter(|id| seen.insert((*id).clone()))
            .filter_map(|id| self.capture(id))
            .collect()
    }
    /// Remove a capture by id, returning it so the caller can delete
    /// its files. `None` (and no change) if the id is unknown.
    pub fn remove_capture(&mut self, id: &str) -> Option<Capture> {
        let pos = self.captures.iter().position(|c| c.id == id)?;
        let removed = self.captures.remove(pos);
        self.pairs.retain(|p| p.before_id != id && p.after_id != id);
        for seq in &mut self.sequences {
            seq.capture_ids.retain(|c| c != id);
        }
        Some(removed)
    }
}

/// Metadata for one photo. The image file itself lives beside this
/// record; `sha256` pins its contents at capture time.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct Capture {
    pub id: String,
    /// File name relative to the project folder.
    pub file_name: String,
    /// Stamped copy (stamp burned in), relative to the project folder.
    /// Empty for captures taken before 0.2.0 or if stamping failed.
    /// The original `file_name` is never modified; `sha256` pins it.
    #[serde(default)]
    pub stamped_file: String,
    /// Unix seconds.
    pub taken_at: i64,
    pub latitude: Option<f64>,
    pub longitude: Option<f64>,
    #[serde(default)]
    pub note: String,
    #[serde(default)]
    pub tags: Vec<String>,
    /// Lowercase hex SHA-256 of the image file.
    #[serde(default)]
    pub sha256: String,
    /// "photo" (default), "video" or "document" (0.3.0).
    #[serde(default = "default_kind")]
    pub kind: String,
    /// Annotated copy (`<name>_markup.jpg`), empty if none (0.3.0).
    #[serde(default)]
    pub markup_file: String,
    /// Cropped/enhanced document scan copy, empty if none (0.3.0).
    #[serde(default)]
    pub scan_file: String,
    /// Voice-note audio file (AAC .m4a), empty if none (0.3.0).
    #[serde(default)]
    pub voice_file: String,
    /// Speech-to-text transcript of the voice note (0.3.0).
    #[serde(default)]
    pub transcript: String,
    /// Manual document text (no on-device OCR engine is bundled;
    /// this is typed/pasted by the user — see FEATURES.md).
    #[serde(default)]
    pub document_text: String,
    /// Barcode/QR codes recorded against this capture (0.3.0).
    #[serde(default)]
    pub codes: Vec<CodeScan>,
    /// Manual measurement annotations (0.3.0).
    #[serde(default)]
    pub measurements: Vec<Measurement>,
}

fn default_kind() -> String { "photo".to_string() }

/// A before/after pair of capture ids.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct BeforeAfterPair {
    pub id: String,
    #[serde(default)]
    pub label: String,
    pub before_id: String,
    pub after_id: String,
    #[serde(default)]
    pub created_at: i64,
}

/// A named, ordered walkthrough sequence of captures.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct Walkthrough {
    pub id: String,
    pub name: String,
    #[serde(default)]
    pub capture_ids: Vec<String>,
    #[serde(default)]
    pub created_at: i64,
}

impl Walkthrough {
    /// Move the item at `index` one step earlier; false at the ends.
    pub fn move_up(&mut self, index: usize) -> bool {
        if index == 0 || index >= self.capture_ids.len() { return false; }
        self.capture_ids.swap(index, index - 1);
        true
    }
    pub fn move_down(&mut self, index: usize) -> bool {
        if index + 1 >= self.capture_ids.len() { return false; }
        self.capture_ids.swap(index, index + 1);
        true
    }
}

/// One barcode/QR code. `format` is e.g. "QR_CODE", "EAN_13" or
/// "manual" for typed entries.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct CodeScan {
    pub format: String,
    pub value: String,
    #[serde(default)]
    pub scanned_at: i64,
}

/// A dimension line drawn on a photo with a manually entered value.
/// Coordinates are normalised to 0..=1 across the image.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct Measurement {
    pub id: String,
    #[serde(default)]
    pub label: String,
    pub value: f64,
    pub unit: String,
    pub x1: f64,
    pub y1: f64,
    pub x2: f64,
    pub y2: f64,
}

impl Measurement {
    pub fn is_valid(&self) -> bool {
        self.value.is_finite() && self.value > 0.0
            && matches!(self.unit.as_str(), "mm" | "cm" | "m" | "in" | "ft")
            && [self.x1, self.y1, self.x2, self.y2].iter()
                .all(|v| v.is_finite() && (0.0..=1.0).contains(v))
    }
    /// e.g. `Wall length: 2.4 m` (trailing zeros trimmed).
    pub fn display(&self) -> String {
        let mut v = format!("{:.3}", self.value);
        while v.contains('.') && v.ends_with('0') { v.pop(); }
        if v.ends_with('.') { v.pop(); }
        if self.label.trim().is_empty() {
            format!("{v} {}", self.unit)
        } else {
            format!("{}: {v} {}", self.label.trim(), self.unit)
        }
    }
}

impl Capture {
    /// File to show in the grid, viewer and report, in priority
    /// order: markup copy, document scan, stamped copy, original.
    pub fn display_file(&self) -> &str {
        for f in [&self.markup_file, &self.scan_file, &self.stamped_file] {
            if !f.trim().is_empty() { return f; }
        }
        &self.file_name
    }
    pub fn is_video(&self) -> bool {
        self.kind == "video"
            || self.file_name.to_ascii_lowercase().ends_with(".mp4")
    }
    /// Record a code, ignoring blanks and exact duplicates.
    /// Returns true if it was added.
    pub fn add_code(&mut self, format: &str, value: &str, scanned_at: i64) -> bool {
        let value = value.trim();
        if value.is_empty() { return false; }
        let format = if format.trim().is_empty() { "manual" } else { format.trim() };
        if self.codes.iter().any(|c| c.format == format && c.value == value) {
            return false;
        }
        self.codes.push(CodeScan {
            format: format.to_string(), value: value.to_string(), scanned_at,
        });
        true
    }
    /// Append dictated text to the transcript with single spacing.
    pub fn append_transcript(&mut self, text: &str) {
        let text = text.trim();
        if text.is_empty() { return; }
        if !self.transcript.trim().is_empty() { self.transcript.push(' '); }
        self.transcript.push_str(text);
    }
}

/// Name of the stamped copy for an original: `IMG_1.jpg` ->
/// `IMG_1_stamped.jpg`. Files without an extension gain `.jpg`
/// (the stamped copy is always written as JPEG).
pub fn stamped_file_name(file_name: &str) -> String {
    match file_name.rsplit_once('.') {
        Some((stem, ext)) if !stem.is_empty() && !ext.is_empty() => {
            format!("{stem}_stamped.{ext}")
        }
        _ => format!("{file_name}_stamped.jpg"),
    }
}

fn derived_name(file_name: &str, suffix: &str, ext: &str) -> String {
    match file_name.rsplit_once('.') {
        Some((stem, _)) if !stem.is_empty() => format!("{stem}{suffix}.{ext}"),
        _ => format!("{file_name}{suffix}.{ext}"),
    }
}
/// `IMG_1.jpg` -> `IMG_1_markup.jpg` (always JPEG).
pub fn markup_file_name(file_name: &str) -> String {
    derived_name(file_name, "_markup", "jpg")
}
/// `IMG_1.jpg` -> `IMG_1_scan.jpg` (always JPEG).
pub fn scan_file_name(file_name: &str) -> String {
    derived_name(file_name, "_scan", "jpg")
}
/// `IMG_1.jpg` -> `IMG_1_voice.m4a` (AAC in MP4 container).
pub fn voice_file_name(file_name: &str) -> String {
    derived_name(file_name, "_voice", "m4a")
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct ChecklistItem {
    pub id: String,
    pub label: String,
    #[serde(default)]
    pub done: bool,
    /// Unix seconds when ticked off, if done.
    #[serde(default)]
    pub done_at: Option<i64>,
}

/// SHA-256 of bytes, lowercase hex. Used to pin a capture's contents.
pub fn sha256_hex(bytes: &[u8]) -> String {
    let mut h = Sha256::new();
    h.update(bytes);
    h.finalize().iter().map(|b| format!("{b:02x}")).collect()
}

/// Verify bytes still match a recorded hash (case-insensitive).
pub fn verify_hash(bytes: &[u8], expected_hex: &str) -> bool {
    !expected_hex.is_empty() && sha256_hex(bytes).eq_ignore_ascii_case(expected_hex.trim())
}

fn hex(bytes: &[u8]) -> String {
    bytes.iter().map(|b| format!("{b:02x}")).collect()
}

/// HMAC-SHA256 (RFC 2104) over the sha2 crate; used for SigV4.
pub fn hmac_sha256(key: &[u8], message: &[u8]) -> [u8; 32] {
    let mut block = [0u8; 64];
    if key.len() > 64 {
        let digest = Sha256::digest(key);
        block[..32].copy_from_slice(&digest);
    } else {
        block[..key.len()].copy_from_slice(key);
    }
    let mut inner = Sha256::new();
    inner.update(block.iter().map(|b| b ^ 0x36).collect::<Vec<_>>());
    inner.update(message);
    let inner_hash = inner.finalize();
    let mut outer = Sha256::new();
    outer.update(block.iter().map(|b| b ^ 0x5c).collect::<Vec<_>>());
    outer.update(inner_hash);
    outer.finalize().into()
}

/// AWS Signature Version 4 `Authorization` header value for an S3
/// request signed over the headers `host`, `x-amz-content-sha256` and
/// `x-amz-date` (the caller sends exactly those, with these values).
/// `canonical_uri` is the already percent-encoded absolute path;
/// `amz_date` is `YYYYMMDDTHHMMSSZ` and `date` is `YYYYMMDD` (UTC).
/// Works against AWS S3, MinIO, Backblaze B2's S3 API and friends.
#[allow(clippy::too_many_arguments)]
pub fn sigv4_authorization(
    method: &str,
    host: &str,
    canonical_uri: &str,
    region: &str,
    access_key: &str,
    secret_key: &str,
    payload_sha256_hex: &str,
    amz_date: &str,
    date: &str,
) -> String {
    let signed_headers = "host;x-amz-content-sha256;x-amz-date";
    let canonical_request = format!(
        "{method}\n{canonical_uri}\n\nhost:{host}\n\
         x-amz-content-sha256:{payload_sha256_hex}\nx-amz-date:{amz_date}\n\n\
         {signed_headers}\n{payload_sha256_hex}"
    );
    let scope = format!("{date}/{region}/s3/aws4_request");
    let string_to_sign = format!(
        "AWS4-HMAC-SHA256\n{amz_date}\n{scope}\n{}",
        sha256_hex(canonical_request.as_bytes())
    );
    let k_date = hmac_sha256(format!("AWS4{secret_key}").as_bytes(), date.as_bytes());
    let k_region = hmac_sha256(&k_date, region.as_bytes());
    let k_service = hmac_sha256(&k_region, b"s3");
    let k_signing = hmac_sha256(&k_service, b"aws4_request");
    let signature = hex(&hmac_sha256(&k_signing, string_to_sign.as_bytes()));
    format!(
        "AWS4-HMAC-SHA256 Credential={access_key}/{scope}, \
         SignedHeaders={signed_headers}, Signature={signature}"
    )
}

/// One path segment made safe for a server key / WebDAV path: letters,
/// digits, `-`, `_` and `.` survive, everything else becomes `-`.
pub fn sanitize_segment(segment: &str) -> String {
    let cleaned: String = segment
        .trim()
        .chars()
        .map(|c| {
            if c.is_ascii_alphanumeric() || matches!(c, '-' | '_' | '.') {
                c
            } else {
                '-'
            }
        })
        .collect();
    let cleaned = cleaned.trim_matches('-').to_string();
    if cleaned.is_empty() || cleaned == "." || cleaned == ".." {
        "project".to_string()
    } else {
        cleaned
    }
}

/// Server-side layout for an uploaded capture file:
/// `<Project>/<YYYY-MM-DD>/<file_name>` (UTC date of capture).
pub fn upload_key(project_name: &str, taken_at: i64, file_name: &str) -> String {
    let date = &format_utc(taken_at)[..10];
    format!(
        "{}/{}/{}",
        sanitize_segment(project_name),
        date,
        sanitize_segment(file_name)
    )
}

/// Format coordinates as e.g. `51.507400, -0.127800`, or a plain
/// "no GPS" marker when either half is missing.
pub fn format_coords(lat: Option<f64>, lon: Option<f64>) -> String {
    match (lat, lon) {
        (Some(a), Some(o)) if a.is_finite() && o.is_finite() => format!("{a:.6}, {o:.6}"),
        _ => "no GPS".to_string(),
    }
}

/// The stamp burned into report entries (and, later, photo overlays):
/// `2026-12-20 08:30:00 UTC · 51.507400, -0.127800`.
/// `taken_at` is Unix seconds; formatting is UTC and dependency-free.
pub fn stamp_text(taken_at: i64, lat: Option<f64>, lon: Option<f64>) -> String {
    format!("{} UTC \u{00b7} {}", format_utc(taken_at), format_coords(lat, lon))
}

/// `YYYY-MM-DD HH:MM:SS` in UTC from Unix seconds (civil-date algorithm).
pub fn format_utc(unix: i64) -> String {
    let days = unix.div_euclid(86_400);
    let secs = unix.rem_euclid(86_400);
    let (hh, mm, ss) = (secs / 3600, (secs % 3600) / 60, secs % 60);
    // Howard Hinnant's civil_from_days.
    let z = days + 719_468;
    let era = z.div_euclid(146_097);
    let doe = z.rem_euclid(146_097);
    let yoe = (doe - doe / 1460 + doe / 36_524 - doe / 146_096) / 365;
    let y = yoe + era * 400;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let d = doy - (153 * mp + 2) / 5 + 1;
    let m = if mp < 10 { mp + 3 } else { mp - 9 };
    let y = if m <= 2 { y + 1 } else { y };
    format!("{y:04}-{m:02}-{d:02} {hh:02}:{mm:02}:{ss:02}")
}

fn escape_html(s: &str) -> String {
    s.replace('&', "&amp;")
        .replace('<', "&lt;")
        .replace('>', "&gt;")
        .replace('"', "&quot;")
}

/// Self-contained HTML report for a project: inline CSS, no external
/// assets, captures referenced by relative file name so the report can
/// sit in the project folder and be shared as-is.
pub fn report_html(project: &Project) -> String {
    let mut out = String::new();
    out.push_str("<!DOCTYPE html>\n<html lang=\"en\"><head><meta charset=\"utf-8\">");
    out.push_str("<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">");
    out.push_str(&format!("<title>{} — SiteCam report</title>", escape_html(&project.name)));
    out.push_str(
        "<style>body{font-family:system-ui,sans-serif;margin:2rem auto;max-width:56rem;\
         padding:0 1rem;background:#111;color:#eee}h1{margin-bottom:.25rem}\
         .meta{color:#aaa}.capture{border:1px solid #333;border-radius:.5rem;\
         padding:1rem;margin:1rem 0}.capture img,.capture video{max-width:100%;border-radius:.25rem}\
         .stamp{font-variant-numeric:tabular-nums;color:#9fd}.hash{word-break:break-all;\
         color:#888;font-size:.8rem}.pair{display:flex;gap:1rem}.pair figure{flex:1;margin:0}.pair img{max-width:100%}         figcaption{color:#aaa}.tag{background:#234;border-radius:1rem;\
         padding:.1rem .6rem;margin-right:.3rem;font-size:.85rem}</style></head><body>",
    );
    out.push_str(&format!("<h1>{}</h1>", escape_html(&project.name)));
    if !project.client.is_empty() || !project.address.is_empty() {
        out.push_str(&format!(
            "<p class=\"meta\">{} {}</p>",
            escape_html(&project.client),
            escape_html(&project.address)
        ));
    }
    out.push_str(&format!(
        "<p class=\"meta\">Created {} UTC · {} capture(s) · Generated by {}</p>",
        format_utc(project.created_at),
        project.captures.len(),
        escape_html(&version_string())
    ));

    if !project.checklist.is_empty() {
        out.push_str("<h2>Checklist</h2><ul>");
        for item in &project.checklist {
            let mark = if item.done { "&#9746;" } else { "&#9744;" };
            out.push_str(&format!("<li>{mark} {}</li>", escape_html(&item.label)));
        }
        out.push_str("</ul>");
    }

    if !project.pairs.is_empty() {
        out.push_str("<h2>Before / after</h2>");
        for pair in &project.pairs {
            if let (Some(b), Some(a)) =
                (project.capture(&pair.before_id), project.capture(&pair.after_id))
            {
                if !pair.label.trim().is_empty() {
                    out.push_str(&format!("<h3>{}</h3>", escape_html(&pair.label)));
                }
                out.push_str("<div class=\"pair\">");
                for (cap, name) in [(b, "Before"), (a, "After")] {
                    out.push_str(&format!(
                        "<figure><img src=\"{}\" alt=\"{}\"><figcaption>{} · {}</figcaption></figure>",
                        escape_html(cap.display_file()), escape_html(cap.display_file()),
                        name, escape_html(&stamp_text(cap.taken_at, cap.latitude, cap.longitude))));
                }
                out.push_str("</div>");
            }
        }
    }

    for seq in &project.sequences {
        let caps = project.sequence_captures(seq);
        if caps.is_empty() { continue; }
        out.push_str(&format!("<h2>Walkthrough: {}</h2><ol>", escape_html(&seq.name)));
        for c in caps {
            out.push_str(&format!(
                "<li>{} — {}{}</li>", escape_html(c.display_file()),
                escape_html(&stamp_text(c.taken_at, c.latitude, c.longitude)),
                if c.note.is_empty() { String::new() }
                else { format!(" · {}", escape_html(&c.note)) }));
        }
        out.push_str("</ol>");
    }

    out.push_str("<h2>Captures</h2>");
    if project.captures.is_empty() {
        out.push_str("<p>No captures yet.</p>");
    }
    for c in &project.captures {
        out.push_str("<div class=\"capture\">");
        let display = c.display_file();
        let lower = display.to_ascii_lowercase();
        if lower.ends_with(".mp4") || lower.ends_with(".mov") || lower.ends_with(".webm") {
            out.push_str(&format!(
                "<video controls preload=\"metadata\" src=\"{}\"></video>",
                escape_html(display)
            ));
        } else {
            out.push_str(&format!(
                "<img src=\"{}\" alt=\"{}\">",
                escape_html(display),
                escape_html(display)
            ));
        }
        if c.display_file() != c.file_name {
            let what = if !c.markup_file.trim().is_empty() { "Markup copy" }
                else if !c.scan_file.trim().is_empty() { "Document scan" }
                else { "Stamped copy" };
            out.push_str(&format!(
                "<p class=\"meta\">{} shown; original {}</p>",
                what, escape_html(&c.file_name)
            ));
        }
        out.push_str(&format!(
            "<p class=\"stamp\">{}</p>",
            escape_html(&stamp_text(c.taken_at, c.latitude, c.longitude))
        ));
        if !c.note.is_empty() {
            out.push_str(&format!("<p>{}</p>", escape_html(&c.note)));
        }
        for t in &c.tags {
            out.push_str(&format!("<span class=\"tag\">{}</span>", escape_html(t)));
        }
        if !c.voice_file.trim().is_empty() {
            out.push_str(&format!(
                "<p><audio controls preload=\"metadata\" src=\"{}\"></audio></p>",
                escape_html(&c.voice_file)));
        }
        if !c.transcript.trim().is_empty() {
            out.push_str(&format!("<p>Transcript: {}</p>", escape_html(&c.transcript)));
        }
        if !c.document_text.trim().is_empty() {
            out.push_str(&format!("<p>Document text: {}</p>",
                escape_html(&c.document_text)));
        }
        for code in &c.codes {
            out.push_str(&format!("<p>Code ({}): {}</p>",
                escape_html(&code.format), escape_html(&code.value)));
        }
        if !c.measurements.is_empty() {
            out.push_str("<ul>");
            for m in &c.measurements {
                out.push_str(&format!("<li>Measurement: {}</li>",
                    escape_html(&m.display())));
            }
            out.push_str("</ul>");
        }
        if !c.sha256.is_empty() {
            out.push_str(&format!("<p class=\"hash\">Original SHA-256 {}</p>", escape_html(&c.sha256)));
        }
        out.push_str("</div>");
    }
    out.push_str("</body></html>\n");
    out
}

/// Report from a project JSON document (the JNI entry point's shape).
pub fn report_html_from_json(project_json: &str) -> Result<String, serde_json::Error> {
    Ok(report_html(&Project::from_json(project_json)?))
}

#[cfg(target_os = "android")]
mod jni_bridge {
    use super::*;
    use jni::objects::{JClass, JString};
    use jni::sys::jstring;
    use jni::JNIEnv;

    fn to_jstring(env: &mut JNIEnv, s: &str) -> jstring {
        env.new_string(s).map(|v| v.into_raw()).unwrap_or(std::ptr::null_mut())
    }
    fn from_jstring(env: &mut JNIEnv, s: &JString) -> String {
        env.get_string(s).map(|v| v.into()).unwrap_or_default()
    }

    #[no_mangle]
    pub extern "system" fn Java_io_github_hitduress67_sitecam_Native_version(
        mut env: JNIEnv,
        _class: JClass,
    ) -> jstring {
        to_jstring(&mut env, &version_string())
    }

    #[no_mangle]
    pub extern "system" fn Java_io_github_hitduress67_sitecam_Native_stamp(
        mut env: JNIEnv,
        _class: JClass,
        taken_at: i64,
        lat: f64,
        lon: f64,
        has_gps: bool,
    ) -> jstring {
        let (la, lo) = if has_gps { (Some(lat), Some(lon)) } else { (None, None) };
        to_jstring(&mut env, &stamp_text(taken_at, la, lo))
    }

    #[no_mangle]
    pub extern "system" fn Java_io_github_hitduress67_sitecam_Native_sha256Hex(
        mut env: JNIEnv,
        _class: JClass,
        data: jni::objects::JByteArray,
    ) -> jstring {
        let bytes = env.convert_byte_array(&data).unwrap_or_default();
        to_jstring(&mut env, &sha256_hex(&bytes))
    }

    #[no_mangle]
    #[allow(clippy::too_many_arguments)]
    pub extern "system" fn Java_io_github_hitduress67_sitecam_Native_sigv4Authorization(
        mut env: JNIEnv,
        _class: JClass,
        method: JString,
        host: JString,
        canonical_uri: JString,
        region: JString,
        access_key: JString,
        secret_key: JString,
        payload_sha256_hex: JString,
        amz_date: JString,
        date: JString,
    ) -> jstring {
        let auth = sigv4_authorization(
            &from_jstring(&mut env, &method),
            &from_jstring(&mut env, &host),
            &from_jstring(&mut env, &canonical_uri),
            &from_jstring(&mut env, &region),
            &from_jstring(&mut env, &access_key),
            &from_jstring(&mut env, &secret_key),
            &from_jstring(&mut env, &payload_sha256_hex),
            &from_jstring(&mut env, &amz_date),
            &from_jstring(&mut env, &date),
        );
        to_jstring(&mut env, &auth)
    }

    #[no_mangle]
    pub extern "system" fn Java_io_github_hitduress67_sitecam_Native_uploadKey(
        mut env: JNIEnv,
        _class: JClass,
        project_name: JString,
        taken_at: i64,
        file_name: JString,
    ) -> jstring {
        let key = upload_key(&from_jstring(&mut env, &project_name), taken_at,
                             &from_jstring(&mut env, &file_name));
        to_jstring(&mut env, &key)
    }

    #[no_mangle]
    pub extern "system" fn Java_io_github_hitduress67_sitecam_Native_reportHtml(
        mut env: JNIEnv,
        _class: JClass,
        project_json: JString,
    ) -> jstring {
        let json = from_jstring(&mut env, &project_json);
        match report_html_from_json(&json) {
            Ok(html) => to_jstring(&mut env, &html),
            Err(e) => to_jstring(&mut env, &format!("<!-- SiteCam: bad project JSON: {e} -->")),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn sample() -> Project {
        let mut p = Project::new("p1", "Kitchen refit <phase 1>", 1_767_225_600);
        p.client = "A. Client".into();
        p.address = "1 Example Street".into();
        p.captures.push(Capture {
            id: "c1".into(),
            file_name: "IMG_1.jpg".into(),
            stamped_file: "IMG_1_stamped.jpg".into(),
            taken_at: 1_767_225_600,
            latitude: Some(51.5074),
            longitude: Some(-0.1278),
            note: "Before & after".into(),
            tags: vec!["before".into()],
            sha256: sha256_hex(b"fake-jpeg"),
            kind: "photo".into(),
            markup_file: String::new(),
            scan_file: String::new(),
            voice_file: String::new(),
            transcript: String::new(),
            document_text: String::new(),
            codes: Vec::new(),
            measurements: Vec::new(),
        });
        p.checklist.push(ChecklistItem {
            id: "k1".into(),
            label: "Isolate water".into(),
            done: true,
            done_at: Some(1_767_225_600),
        });
        p
    }

    #[test]
    fn version_string_names_release() {
        assert_eq!(version_string(), "SiteCam 0.3.0 \"Markup\" (core)");
    }

    #[test]
    fn format_utc_known_instants() {
        assert_eq!(format_utc(0), "1970-01-01 00:00:00");
        assert_eq!(format_utc(1_767_225_600), "2026-01-01 00:00:00");
        assert_eq!(format_utc(-1), "1969-12-31 23:59:59");
    }

    #[test]
    fn stamp_with_and_without_gps() {
        assert_eq!(
            stamp_text(0, Some(51.5074), Some(-0.1278)),
            "1970-01-01 00:00:00 UTC \u{00b7} 51.507400, -0.127800"
        );
        assert!(stamp_text(0, None, Some(1.0)).ends_with("no GPS"));
        assert!(stamp_text(0, Some(f64::NAN), Some(1.0)).ends_with("no GPS"));
    }

    #[test]
    fn hash_and_verify() {
        // Well-known SHA-256 of "abc".
        assert_eq!(
            sha256_hex(b"abc"),
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        );
        assert!(verify_hash(b"abc", &sha256_hex(b"abc").to_uppercase()));
        assert!(!verify_hash(b"abd", &sha256_hex(b"abc")));
        assert!(!verify_hash(b"abc", ""));
    }

    #[test]
    fn json_round_trip() {
        let p = sample();
        let back = Project::from_json(&p.to_json().unwrap()).unwrap();
        assert_eq!(p, back);
    }

    #[test]
    fn json_defaults_for_old_files() {
        let p = Project::from_json(r#"{"id":"x","name":"Old","created_at":0}"#).unwrap();
        assert!(p.captures.is_empty() && p.checklist.is_empty() && p.client.is_empty());
    }

    #[test]
    fn report_contains_stamp_note_and_escapes_html() {
        let html = report_html(&sample());
        assert!(html.contains("Kitchen refit &lt;phase 1&gt;"));
        assert!(html.contains("Before &amp; after"));
        assert!(html.contains("51.507400, -0.127800"));
        assert!(html.contains("IMG_1_stamped.jpg"));
        assert!(html.contains("original IMG_1.jpg"));
        assert!(html.contains("Isolate water"));
        assert!(!html.contains("<phase 1>"));
    }

    #[test]
    fn report_from_json_and_empty_project() {
        let html = report_html_from_json(&sample().to_json().unwrap()).unwrap();
        assert!(html.starts_with("<!DOCTYPE html>"));
        let empty = report_html(&Project::new("e", "Empty", 0));
        assert!(empty.contains("No captures yet."));
        assert!(report_html_from_json("not json").is_err());
    }
    #[test]
    fn stamped_file_naming() {
        assert_eq!(stamped_file_name("IMG_1.jpg"), "IMG_1_stamped.jpg");
        assert_eq!(stamped_file_name("a.b.png"), "a.b_stamped.png");
        assert_eq!(stamped_file_name("noext"), "noext_stamped.jpg");
        assert_eq!(stamped_file_name(".hidden"), ".hidden_stamped.jpg");
    }

    #[test]
    fn old_capture_json_defaults_stamped_empty() {
        let p = Project::from_json(
            r#"{"id":"x","name":"Old","created_at":0,"captures":[
                {"id":"c","file_name":"IMG_9.jpg","taken_at":1,
                 "latitude":null,"longitude":null}]}"#,
        )
        .unwrap();
        assert_eq!(p.captures[0].stamped_file, "");
        assert_eq!(p.captures[0].display_file(), "IMG_9.jpg");
    }

    #[test]
    fn display_file_prefers_stamped() {
        let mut c = sample().captures.remove(0);
        assert_eq!(c.display_file(), "IMG_1_stamped.jpg");
        c.stamped_file = "  ".into();
        assert_eq!(c.display_file(), "IMG_1.jpg");
    }

    #[test]
    fn captures_sorted_filtered_and_removed() {
        let mut p = sample();
        let mut older = p.captures[0].clone();
        older.id = "c0".into();
        older.taken_at -= 60;
        older.tags = vec!["After".into()];
        p.captures.push(older);
        let ids: Vec<&str> = p.captures_newest_first().iter().map(|c| c.id.as_str()).collect();
        assert_eq!(ids, ["c1", "c0"]);
        assert_eq!(p.captures_with_tag(" before ").len(), 1);
        assert_eq!(p.captures_with_tag("AFTER").len(), 1);
        assert!(p.captures_with_tag("missing").is_empty());
        assert_eq!(p.remove_capture("c0").unwrap().id, "c0");
        assert!(p.remove_capture("c0").is_none());
        assert_eq!(p.captures.len(), 1);
    }
    #[test]
    fn hmac_sha256_rfc4231() {
        // RFC 4231 test case 1.
        let mac = hmac_sha256(&[0x0b; 20], b"Hi There");
        assert_eq!(
            hex(&mac),
            "b0344c61d8db38535ca8afceaf0bf12b881dc200c9833da726e9376c2e32cff7"
        );
        // Long key (> block size) path, RFC 4231 test case 6.
        let mac = hmac_sha256(
            &[0xaa; 131],
            b"Test Using Larger Than Block-Size Key - Hash Key First",
        );
        assert_eq!(
            hex(&mac),
            "60e431591ee0b67f0d8a26aacbf5b77f8e0bc6213728c5140546040f0ee37f54"
        );
    }

    #[test]
    fn sigv4_known_answer() {
        // Expected value computed independently (Python hmac/hashlib)
        // for exactly these inputs.
        let payload = sha256_hex(b"hello sitecam");
        assert_eq!(
            payload,
            "f3a5eb0320dacd997432e670a71af921a82db55fac72150b5c18885670cac8a5"
        );
        let auth = sigv4_authorization(
            "PUT",
            "minio.example.com:9000",
            "/bucket/Kitchen-refit/2026-12-20/IMG_1.jpg",
            "us-east-1",
            "AKIDEXAMPLE",
            "testsecret",
            &payload,
            "20261220T084500Z",
            "20261220",
        );
        assert_eq!(
            auth,
            "AWS4-HMAC-SHA256 Credential=AKIDEXAMPLE/20261220/us-east-1/s3/aws4_request, \
             SignedHeaders=host;x-amz-content-sha256;x-amz-date, \
             Signature=efffd52bd56dbac7a3b11c567b63cbd621ddb9dbcbaa2a31b71eb58c204ffa80"
        );
        // A different secret must change the signature.
        let other = sigv4_authorization(
            "PUT", "minio.example.com:9000",
            "/bucket/Kitchen-refit/2026-12-20/IMG_1.jpg", "us-east-1",
            "AKIDEXAMPLE", "wrongsecret", &payload, "20261220T084500Z", "20261220",
        );
        assert_ne!(auth, other);
    }

    #[test]
    fn upload_key_layout_and_sanitising() {
        assert_eq!(
            upload_key("Kitchen refit", 1_767_225_600, "IMG_1.jpg"),
            "Kitchen-refit/2026-01-01/IMG_1.jpg"
        );
        assert_eq!(sanitize_segment("a/b\\c:d"), "a-b-c-d");
        assert_eq!(sanitize_segment("  ..  "), "project");
        assert_eq!(sanitize_segment(""), "project");
        assert_eq!(sanitize_segment("Site #4 (north)"), "Site--4--north");
    }

    #[test]
    fn report_embeds_video_captures() {
        let mut p = sample();
        p.captures[0].file_name = "VID_1.mp4".into();
        p.captures[0].stamped_file = String::new();
        let html = report_html(&p);
        assert!(html.contains("<video controls"));
        assert!(html.contains("VID_1.mp4"));
    }

    #[test]
    fn markup_scan_voice_naming() {
        assert_eq!(markup_file_name("IMG_1.jpg"), "IMG_1_markup.jpg");
        assert_eq!(markup_file_name("a.b.png"), "a.b_markup.jpg");
        assert_eq!(scan_file_name("DOC_1.jpg"), "DOC_1_scan.jpg");
        assert_eq!(voice_file_name("IMG_1.jpg"), "IMG_1_voice.m4a");
        assert_eq!(voice_file_name("noext"), "noext_voice.m4a");
    }

    #[test]
    fn old_json_defaults_new_fields() {
        let p = Project::from_json(
            r#"{"id":"x","name":"Old","created_at":0,"captures":[
                {"id":"c","file_name":"IMG_9.jpg","taken_at":1,
                 "latitude":null,"longitude":null}]}"#).unwrap();
        let c = &p.captures[0];
        assert_eq!(c.kind, "photo");
        assert!(c.markup_file.is_empty() && c.voice_file.is_empty());
        assert!(c.codes.is_empty() && c.measurements.is_empty());
        assert!(p.pairs.is_empty() && p.sequences.is_empty());
    }

    #[test]
    fn display_file_priority_markup_scan_stamped() {
        let mut c = sample().captures.remove(0);
        c.scan_file = "IMG_1_scan.jpg".into();
        assert_eq!(c.display_file(), "IMG_1_scan.jpg");
        c.markup_file = "IMG_1_markup.jpg".into();
        assert_eq!(c.display_file(), "IMG_1_markup.jpg");
        c.markup_file = " ".into();
        c.scan_file = String::new();
        assert_eq!(c.display_file(), "IMG_1_stamped.jpg");
    }

    #[test]
    fn pairing_rules_and_tag_suggestion() {
        let mut p = sample();
        let mut after = p.captures[0].clone();
        after.id = "c2".into();
        after.taken_at += 3600;
        after.tags = vec!["after".into()];
        p.captures.push(after);
        let (b, a) = p.tagged_before_after().unwrap();
        assert_eq!((b.id.as_str(), a.id.as_str()), ("c1", "c2"));
        assert!(p.add_pair(BeforeAfterPair {
            id: "pr1".into(), label: "Boiler".into(),
            before_id: "c1".into(), after_id: "c1".into(), created_at: 0,
        }).is_err());
        assert!(p.add_pair(BeforeAfterPair {
            id: "pr1".into(), label: String::new(),
            before_id: "c1".into(), after_id: "nope".into(), created_at: 0,
        }).is_err());
        p.add_pair(BeforeAfterPair {
            id: "pr1".into(), label: "Boiler".into(),
            before_id: "c1".into(), after_id: "c2".into(), created_at: 0,
        }).unwrap();
        assert_eq!(p.pair_for("c2").unwrap().id, "pr1");
        // Re-pairing replaces, and deleting a capture prunes the pair.
        p.add_pair(BeforeAfterPair {
            id: "pr2".into(), label: String::new(),
            before_id: "c2".into(), after_id: "c1".into(), created_at: 0,
        }).unwrap();
        assert_eq!(p.pairs.len(), 1);
        p.remove_capture("c2");
        assert!(p.pairs.is_empty());
    }

    #[test]
    fn transcript_and_codes() {
        let mut c = sample().captures.remove(0);
        c.append_transcript("  boiler isolated ");
        c.append_transcript("drain down next");
        c.append_transcript("   ");
        assert_eq!(c.transcript, "boiler isolated drain down next");
        assert!(c.add_code("QR_CODE", " https://example.com/x ", 10));
        assert!(!c.add_code("QR_CODE", "https://example.com/x", 11));
        assert!(!c.add_code("", "  ", 12));
        assert!(c.add_code("", "ABC-123", 13));
        assert_eq!(c.codes[1].format, "manual");
    }

    #[test]
    fn measurement_validation_and_display() {
        let m = Measurement { id: "m1".into(), label: "Wall".into(),
            value: 2.400, unit: "m".into(), x1: 0.1, y1: 0.5, x2: 0.9, y2: 0.5 };
        assert!(m.is_valid());
        assert_eq!(m.display(), "Wall: 2.4 m");
        let mut bad = m.clone(); bad.value = -1.0; assert!(!bad.is_valid());
        let mut bad = m.clone(); bad.unit = "yards".into(); assert!(!bad.is_valid());
        let mut bad = m.clone(); bad.x2 = 1.5; assert!(!bad.is_valid());
        let plain = Measurement { label: String::new(), value: 15.0, ..m };
        assert_eq!(plain.display(), "15 m");
    }

    #[test]
    fn sequence_ordering_and_moves() {
        let mut p = sample();
        for id in ["c2", "c3"] {
            let mut c = p.captures[0].clone();
            c.id = id.into();
            p.captures.push(c);
        }
        let mut seq = Walkthrough { id: "s1".into(), name: "Walk".into(),
            capture_ids: vec!["c3".into(), "gone".into(), "c1".into(), "c3".into()],
            created_at: 0 };
        let ids: Vec<&str> = p.sequence_captures(&seq).iter()
            .map(|c| c.id.as_str()).collect();
        assert_eq!(ids, ["c3", "c1"]);
        assert!(!seq.move_up(0));
        assert!(seq.move_up(2));
        assert_eq!(seq.capture_ids[1], "c1");
        assert!(seq.move_down(1));
        assert!(!seq.move_down(3));
        p.sequences.push(seq);
        p.remove_capture("c1");
        assert!(!p.sequences[0].capture_ids.contains(&"c1".to_string()));
    }

    #[test]
    fn report_includes_markup_voice_codes_measurements_pairs() {
        let mut p = sample();
        let mut after = p.captures[0].clone();
        after.id = "c2".into();
        after.file_name = "IMG_2.jpg".into();
        after.stamped_file = String::new();
        p.captures.push(after);
        p.captures[0].markup_file = "IMG_1_markup.jpg".into();
        p.captures[0].voice_file = "IMG_1_voice.m4a".into();
        p.captures[0].transcript = "boiler <isolated>".into();
        p.captures[0].document_text = "Invoice 42".into();
        p.captures[0].add_code("EAN_13", "4006381333931", 0);
        p.captures[0].measurements.push(Measurement {
            id: "m".into(), label: "Wall".into(), value: 2.4, unit: "m".into(),
            x1: 0.0, y1: 0.0, x2: 1.0, y2: 0.0 });
        p.add_pair(BeforeAfterPair { id: "pr".into(), label: "Boiler swap".into(),
            before_id: "c1".into(), after_id: "c2".into(), created_at: 0 }).unwrap();
        p.sequences.push(Walkthrough { id: "s".into(), name: "Arrival".into(),
            capture_ids: vec!["c1".into(), "c2".into()], created_at: 0 });
        let html = report_html(&p);
        for needle in ["IMG_1_markup.jpg", "Markup copy shown",
                       "<audio controls", "IMG_1_voice.m4a",
                       "boiler &lt;isolated&gt;", "Invoice 42",
                       "4006381333931", "Measurement: Wall: 2.4 m",
                       "Before / after", "Boiler swap",
                       "Walkthrough: Arrival"] {
            assert!(html.contains(needle), "missing {needle}");
        }
        // Round-trip keeps the new fields.
        let back = Project::from_json(&p.to_json().unwrap()).unwrap();
        assert_eq!(p, back);
    }
}
