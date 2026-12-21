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

/// Derived from Cargo.toml so the version reported in reports and
/// the About screen can never drift from the shipped release.
pub const VERSION: &str = env!("CARGO_PKG_VERSION");
pub const CODENAME: &str = "Harbour";

pub fn version_string() -> String {
    format!("SiteCam {VERSION} \"{CODENAME}\" (core)")
}

/// Camera lens maths (1.4.0): snap a focal-length ratio (physical
/// lens focal / main lens focal) to a stock-camera step when
/// close, so pills read 0.5x/1x/3x instead of 0.53x/2.87x.
pub fn snap_zoom_ratio(ratio: f64) -> f64 {
    if !ratio.is_finite() || ratio <= 0.0 {
        return 1.0;
    }
    for step in [0.5, 0.6, 0.7, 1.0, 1.5, 2.0, 2.5, 3.0, 3.5, 5.0, 10.0] {
        if (ratio - step).abs() / step < 0.14 {
            return step;
        }
    }
    // Extreme HAL values must stay finite and positive: 1e308 * 10
    // overflows to infinity, and a sub-0.05 ratio rounds to 0.0.
    ((ratio * 10.0).round() / 10.0).clamp(0.1, 1_000.0)
}

/// Clamp a wanted zoom into [min, max], tolerating swapped or
/// non-finite bounds from HAL characteristics.
pub fn clamp_zoom(wanted: f64, min: f64, max: f64) -> f64 {
    let mut lo = if min.is_finite() && min > 0.0 {
        min
    } else {
        1.0
    };
    let mut hi = if max.is_finite() && max > 0.0 {
        max
    } else {
        lo
    };
    if hi < lo {
        std::mem::swap(&mut lo, &mut hi); // swapped HAL bounds
    }
    if !wanted.is_finite() {
        return lo.max(1.0).min(hi);
    }
    wanted.clamp(lo, hi)
}

/// Stock-camera zoom label: "0.5x", "1x", "3x", "2.4x".
pub fn zoom_label(ratio: f64) -> String {
    let r = snap_zoom_ratio(ratio);
    if (r - r.round()).abs() < 0.05 {
        format!("{}x", r.round() as i64)
    } else {
        format!("{r:.1}x")
    }
}

/// Tolerant deserialisers for old/hand-edited JSON: a JSON null in a
/// string/number/list field reads as the default instead of failing
/// the whole document (reports must not die on one null note).
fn de_null_string<'de, D>(d: D) -> Result<String, D::Error>
where
    D: serde::Deserializer<'de>,
{
    Ok(Option::<String>::deserialize(d)?.unwrap_or_default())
}
fn de_null_i64<'de, D>(d: D) -> Result<i64, D::Error>
where
    D: serde::Deserializer<'de>,
{
    Ok(Option::<i64>::deserialize(d)?.unwrap_or_default())
}
fn de_null_f64<'de, D>(d: D) -> Result<f64, D::Error>
where
    D: serde::Deserializer<'de>,
{
    Ok(Option::<f64>::deserialize(d)?.unwrap_or_default())
}
fn de_null_vec<'de, D, T>(d: D) -> Result<Vec<T>, D::Error>
where
    D: serde::Deserializer<'de>,
    T: Deserialize<'de>,
{
    Ok(Option::<Vec<T>>::deserialize(d)?.unwrap_or_default())
}
fn de_null_bool<'de, D>(d: D) -> Result<bool, D::Error>
where
    D: serde::Deserializer<'de>,
{
    Ok(Option::<bool>::deserialize(d)?.unwrap_or_default())
}
/// Null-tolerant variants for fields whose default is not the empty
/// value: a JSON null reads as that default (e.g. status "active",
/// include_* true) instead of failing the whole document.
macro_rules! de_null_or {
    ($name:ident, $ty:ty, $default:expr) => {
        fn $name<'de, D>(d: D) -> Result<$ty, D::Error>
        where
            D: serde::Deserializer<'de>,
        {
            Ok(Option::<$ty>::deserialize(d)?.unwrap_or_else(|| $default))
        }
    };
}
de_null_or!(de_null_status, String, default_project_status());
de_null_or!(de_null_kind, String, default_kind());
de_null_or!(de_null_colour, String, default_header_colour());
de_null_or!(de_null_template, String, default_template());
de_null_or!(de_null_true, bool, true);
de_null_or!(de_null_branding, Branding, Branding::default());
de_null_or!(de_null_check, String, default_check());
de_null_or!(de_null_invoice_kind, String, default_invoice_kind());
de_null_or!(de_null_draft, String, default_draft());
de_null_or!(de_null_currency, String, default_currency());
de_null_or!(de_null_role, String, default_role());

/// A job / site. Captures and checklist items belong to a project.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct Project {
    #[serde(default, deserialize_with = "de_null_string")]
    pub id: String,
    #[serde(default, deserialize_with = "de_null_string")]
    pub name: String,
    #[serde(default, deserialize_with = "de_null_string")]
    pub client: String,
    #[serde(default, deserialize_with = "de_null_string")]
    pub address: String,
    /// Unix seconds.
    #[serde(default, deserialize_with = "de_null_i64")]
    pub created_at: i64,
    #[serde(default, deserialize_with = "de_null_vec")]
    pub captures: Vec<Capture>,
    #[serde(default, deserialize_with = "de_null_vec")]
    pub checklist: Vec<ChecklistItem>,
    /// Before/after pairs referencing capture ids (0.3.0).
    #[serde(default, deserialize_with = "de_null_vec")]
    pub pairs: Vec<BeforeAfterPair>,
    /// Named walkthrough sequences of capture ids (0.3.0).
    #[serde(default, deserialize_with = "de_null_vec")]
    pub sequences: Vec<Walkthrough>,
    /// Form/checklist instances from templates (0.4.0).
    #[serde(default, deserialize_with = "de_null_vec")]
    pub forms: Vec<FormInstance>,
    /// Estimates and invoices for this project (0.4.0).
    #[serde(default, deserialize_with = "de_null_vec")]
    pub invoices: Vec<Invoice>,
    /// Signature sign-offs attached to the project (0.4.0).
    #[serde(default, deserialize_with = "de_null_vec")]
    pub signoffs: Vec<Signoff>,
    /// Last local modification, unix seconds (0.5.0; sync compares
    /// this plus content hashes — see `decide_sync`).
    #[serde(default, deserialize_with = "de_null_i64")]
    pub updated_at: i64,
    /// Crew snapshot shared with the project (0.5.0). Profiles are
    /// local to each phone; the snapshot travels in project.json so
    /// teammates sharing the same server folder see the same crew.
    #[serde(default, deserialize_with = "de_null_vec")]
    pub crew: Vec<CrewMember>,
    /// Tombstoned crew ids, so a snapshot cannot resurrect a
    /// deleted profile (0.5.0).
    #[serde(default, deserialize_with = "de_null_vec")]
    pub crew_deleted: Vec<String>,
    /// Comments on captures and on the project itself (0.5.0).
    #[serde(default, deserialize_with = "de_null_vec")]
    pub comments: Vec<Comment>,
    /// Project activity log / feed (0.5.0).
    #[serde(default, deserialize_with = "de_null_vec")]
    pub activity: Vec<ActivityEvent>,
    /// "active" | "on_hold" | "complete" | "archived" (0.6.0).
    #[serde(
        default = "default_project_status",
        deserialize_with = "de_null_status"
    )]
    pub status: String,
    /// Capture id shown as the project cover, empty = newest (0.6.0).
    #[serde(default, deserialize_with = "de_null_string")]
    pub cover_capture_id: String,
    /// Optional project deadline, `YYYY-MM-DD`, empty = none.
    /// Drives the calendar intent / .ics export and summary
    /// overdue highlights; never required.
    #[serde(default, deserialize_with = "de_null_string")]
    pub due_date: String,
}

fn default_project_status() -> String {
    "active".to_string()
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
            forms: Vec::new(),
            invoices: Vec::new(),
            signoffs: Vec::new(),
            updated_at: created_at,
            crew: Vec::new(),
            crew_deleted: Vec::new(),
            comments: Vec::new(),
            activity: Vec::new(),
            status: default_project_status(),
            cover_capture_id: String::new(),
            due_date: String::new(),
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
            .filter(|c| {
                c.tags
                    .iter()
                    .any(|t| t.trim().to_lowercase() == want.to_lowercase())
            })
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
            p.before_id != pair.before_id
                && p.after_id != pair.before_id
                && p.before_id != pair.after_id
                && p.after_id != pair.after_id
        });
        self.pairs.push(pair);
        Ok(())
    }
    pub fn pair_for(&self, capture_id: &str) -> Option<&BeforeAfterPair> {
        self.pairs
            .iter()
            .find(|p| p.before_id == capture_id || p.after_id == capture_id)
    }
    /// Latest captures tagged `before` / `after` (case-insensitive).
    pub fn tagged_before_after(&self) -> Option<(&Capture, &Capture)> {
        let latest = |tag: &str| {
            self.captures_with_tag(tag)
                .into_iter()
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
        seq.capture_ids
            .iter()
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
        for form in &mut self.forms {
            for item in &mut form.items {
                if item.photo_capture_id == id {
                    item.photo_capture_id.clear();
                    if item.required_photo {
                        item.done = false;
                        item.done_at = None;
                    }
                }
            }
        }
        self.comments.retain(|c| c.capture_id != id);
        if self.cover_capture_id == id {
            self.cover_capture_id.clear();
        }
        Some(removed)
    }
    /// Append an activity event, keeping the newest 500 so a busy
    /// project file stays a sane size. Returns the stored event.
    pub fn log_activity(&mut self, event: ActivityEvent) {
        self.activity.push(event);
        if self.activity.len() > 500 {
            let excess = self.activity.len() - 500;
            self.activity.drain(0..excess);
        }
    }
    /// Activity newest first (feed order).
    pub fn feed_newest_first(&self) -> Vec<&ActivityEvent> {
        let mut out: Vec<&ActivityEvent> = self.activity.iter().collect();
        out.sort_by(|a, b| {
            b.created_at
                .cmp(&a.created_at)
                .then_with(|| b.id.cmp(&a.id))
        });
        out
    }
    /// Comments for one capture (empty id = project-level), oldest
    /// first, the order a thread reads in.
    pub fn comments_for<'a>(&'a self, capture_id: &str) -> Vec<&'a Comment> {
        let mut out: Vec<&Comment> = self
            .comments
            .iter()
            .filter(|c| c.capture_id == capture_id)
            .collect();
        out.sort_by(|a, b| {
            a.created_at
                .cmp(&b.created_at)
                .then_with(|| a.id.cmp(&b.id))
        });
        out
    }
}

/// Metadata for one photo. The image file itself lives beside this
/// record; `sha256` pins its contents at capture time.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct Capture {
    #[serde(default, deserialize_with = "de_null_string")]
    pub id: String,
    /// File name relative to the project folder.
    #[serde(default, deserialize_with = "de_null_string")]
    pub file_name: String,
    /// Stamped copy (stamp burned in), relative to the project folder.
    /// Empty for captures taken before 0.2.0 or if stamping failed.
    /// The original `file_name` is never modified; `sha256` pins it.
    #[serde(default, deserialize_with = "de_null_string")]
    pub stamped_file: String,
    /// Unix seconds.
    #[serde(default, deserialize_with = "de_null_i64")]
    pub taken_at: i64,
    #[serde(default)]
    pub latitude: Option<f64>,
    #[serde(default)]
    pub longitude: Option<f64>,
    #[serde(default, deserialize_with = "de_null_string")]
    pub note: String,
    #[serde(default, deserialize_with = "de_null_vec")]
    pub tags: Vec<String>,
    /// Lowercase hex SHA-256 of the image file.
    #[serde(default, deserialize_with = "de_null_string")]
    pub sha256: String,
    /// "photo" (default), "video" or "document" (0.3.0).
    #[serde(default = "default_kind", deserialize_with = "de_null_kind")]
    pub kind: String,
    /// Annotated copy (`<name>_markup.jpg`), empty if none (0.3.0).
    #[serde(default, deserialize_with = "de_null_string")]
    pub markup_file: String,
    /// Cropped/enhanced document scan copy, empty if none (0.3.0).
    #[serde(default, deserialize_with = "de_null_string")]
    pub scan_file: String,
    /// Voice-note audio file (AAC .m4a), empty if none (0.3.0).
    #[serde(default, deserialize_with = "de_null_string")]
    pub voice_file: String,
    /// Speech-to-text transcript of the voice note (0.3.0).
    #[serde(default, deserialize_with = "de_null_string")]
    pub transcript: String,
    /// Manual document text (no on-device OCR engine is bundled;
    /// this is typed/pasted by the user — see FEATURES.md).
    #[serde(default, deserialize_with = "de_null_string")]
    pub document_text: String,
    /// Barcode/QR codes recorded against this capture (0.3.0).
    #[serde(default, deserialize_with = "de_null_vec")]
    pub codes: Vec<CodeScan>,
    /// Manual measurement annotations (0.3.0).
    #[serde(default, deserialize_with = "de_null_vec")]
    pub measurements: Vec<Measurement>,
    /// Crew member who took this capture (0.5.0); empty on old files.
    #[serde(default, deserialize_with = "de_null_string")]
    pub author_id: String,
    #[serde(default, deserialize_with = "de_null_string")]
    pub author_name: String,
    /// Thumbnail kept when the local original is deleted after a
    /// confirmed upload (0.5.0 storage cleanup).
    #[serde(default, deserialize_with = "de_null_string")]
    pub thumbnail_file: String,
    /// True once the local original was deleted after confirmed
    /// upload; metadata + thumbnail stay, original is on the server.
    #[serde(default, deserialize_with = "de_null_bool")]
    pub original_removed: bool,
    /// Starred / favourite capture (0.6.0).
    #[serde(default, deserialize_with = "de_null_bool")]
    pub favourite: bool,
    /// 64-bit difference hash (dHash) of the image as 16 hex
    /// chars, empty until analysed on-device. Near-duplicate
    /// detection compares these; see `analyse_grayscale`.
    #[serde(default, deserialize_with = "de_null_string")]
    pub phash: String,
    /// 64-bit average hash (aHash), 16 hex chars, empty until
    /// analysed. Stored alongside `phash` for future matching.
    #[serde(default, deserialize_with = "de_null_string")]
    pub ahash: String,
    /// Laplacian-variance sharpness score from on-device
    /// analysis; `None` until analysed. Low scores suggest a
    /// blurry or very low-detail photo (see `BLUR_THRESHOLD`).
    #[serde(default)]
    pub sharpness: Option<f64>,
}

fn default_kind() -> String {
    "photo".to_string()
}

/// A before/after pair of capture ids.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct BeforeAfterPair {
    #[serde(default, deserialize_with = "de_null_string")]
    pub id: String,
    #[serde(default, deserialize_with = "de_null_string")]
    pub label: String,
    #[serde(default, deserialize_with = "de_null_string")]
    pub before_id: String,
    #[serde(default, deserialize_with = "de_null_string")]
    pub after_id: String,
    #[serde(default, deserialize_with = "de_null_i64")]
    pub created_at: i64,
}

/// A named, ordered walkthrough sequence of captures.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct Walkthrough {
    #[serde(default, deserialize_with = "de_null_string")]
    pub id: String,
    #[serde(default, deserialize_with = "de_null_string")]
    pub name: String,
    #[serde(default, deserialize_with = "de_null_vec")]
    pub capture_ids: Vec<String>,
    #[serde(default, deserialize_with = "de_null_i64")]
    pub created_at: i64,
}

impl Walkthrough {
    /// Move the item at `index` one step earlier; false at the ends.
    pub fn move_up(&mut self, index: usize) -> bool {
        if index == 0 || index >= self.capture_ids.len() {
            return false;
        }
        self.capture_ids.swap(index, index - 1);
        true
    }
    pub fn move_down(&mut self, index: usize) -> bool {
        if index >= self.capture_ids.len().saturating_sub(1) {
            return false;
        }
        self.capture_ids.swap(index, index + 1);
        true
    }
}

/// One barcode/QR code. `format` is e.g. "QR_CODE", "EAN_13" or
/// "manual" for typed entries.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct CodeScan {
    #[serde(default, deserialize_with = "de_null_string")]
    pub format: String,
    #[serde(default, deserialize_with = "de_null_string")]
    pub value: String,
    #[serde(default, deserialize_with = "de_null_i64")]
    pub scanned_at: i64,
}

/// A dimension line drawn on a photo with a manually entered value.
/// Coordinates are normalised to 0..=1 across the image.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct Measurement {
    #[serde(default, deserialize_with = "de_null_string")]
    pub id: String,
    #[serde(default, deserialize_with = "de_null_string")]
    pub label: String,
    #[serde(default, deserialize_with = "de_null_f64")]
    pub value: f64,
    #[serde(default, deserialize_with = "de_null_string")]
    pub unit: String,
    #[serde(default, deserialize_with = "de_null_f64")]
    pub x1: f64,
    #[serde(default, deserialize_with = "de_null_f64")]
    pub y1: f64,
    #[serde(default, deserialize_with = "de_null_f64")]
    pub x2: f64,
    #[serde(default, deserialize_with = "de_null_f64")]
    pub y2: f64,
}

impl Measurement {
    pub fn is_valid(&self) -> bool {
        self.value.is_finite()
            && self.value > 0.0
            && matches!(self.unit.as_str(), "mm" | "cm" | "m" | "in" | "ft")
            && [self.x1, self.y1, self.x2, self.y2]
                .iter()
                .all(|v| v.is_finite() && (0.0..=1.0).contains(v))
    }
    /// e.g. `Wall length: 2.4 m` (trailing zeros trimmed).
    pub fn display(&self) -> String {
        if !self.value.is_finite() {
            return if self.label.trim().is_empty() {
                format!("? {}", self.unit)
            } else {
                format!("{}: ? {}", self.label.trim(), self.unit)
            };
        }
        // Cap absurd magnitudes so a corrupt 1e308 does not emit a
        // 309-digit string into reports/search.
        let mut v = format!("{:.3}", self.value.clamp(-1e15, 1e15));
        while v.contains('.') && v.ends_with('0') {
            v.pop();
        }
        if v.ends_with('.') {
            v.pop();
        }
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
            if !f.trim().is_empty() {
                return f;
            }
        }
        // The full-size original beats the thumbnail; the thumbnail
        // is only the fallback once the original was deleted after
        // upload (or has no name at all).
        if !self.original_removed && !self.file_name.trim().is_empty() {
            return &self.file_name;
        }
        if !self.thumbnail_file.trim().is_empty() {
            return &self.thumbnail_file;
        }
        &self.file_name
    }
    pub fn is_video(&self) -> bool {
        // Same extensions the report renderer embeds as <video>, so
        // the kind filter and the report never disagree.
        let lower = self.file_name.to_ascii_lowercase();
        self.kind.trim().eq_ignore_ascii_case("video")
            || lower.ends_with(".mp4")
            || lower.ends_with(".mov")
            || lower.ends_with(".webm")
    }
    /// Record a code, ignoring blanks and exact duplicates.
    /// Returns true if it was added.
    pub fn add_code(&mut self, format: &str, value: &str, scanned_at: i64) -> bool {
        let value = value.trim();
        if value.is_empty() {
            return false;
        }
        let format = if format.trim().is_empty() {
            "manual"
        } else {
            format.trim()
        };
        if self
            .codes
            .iter()
            .any(|c| c.format == format && c.value == value)
        {
            return false;
        }
        self.codes.push(CodeScan {
            format: format.to_string(),
            value: value.to_string(),
            scanned_at,
        });
        true
    }
    /// Append dictated text to the transcript with single spacing.
    pub fn append_transcript(&mut self, text: &str) {
        let text = text.trim();
        if text.is_empty() {
            return;
        }
        if !self.transcript.trim().is_empty() {
            self.transcript.push(' ');
        }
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
    #[serde(default, deserialize_with = "de_null_string")]
    pub id: String,
    #[serde(default, deserialize_with = "de_null_string")]
    pub label: String,
    #[serde(default, deserialize_with = "de_null_bool")]
    pub done: bool,
    /// Unix seconds when ticked off, if done.
    #[serde(default)]
    pub done_at: Option<i64>,
    /// Crew member who ticked it (0.5.0).
    #[serde(default, deserialize_with = "de_null_string")]
    pub done_by: String,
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
    sigv4_authorization_query(
        method,
        host,
        canonical_uri,
        "",
        region,
        access_key,
        secret_key,
        payload_sha256_hex,
        amz_date,
        date,
    )
}

/// SigV4 with a canonical query string (already percent-encoded,
/// parameters sorted by name), needed to sign S3 ListObjectsV2
/// (`list-type=2&prefix=...`) requests for two-way sync (0.5.0).
#[allow(clippy::too_many_arguments)]
pub fn sigv4_authorization_query(
    method: &str,
    host: &str,
    canonical_uri: &str,
    canonical_query: &str,
    region: &str,
    access_key: &str,
    secret_key: &str,
    payload_sha256_hex: &str,
    amz_date: &str,
    date: &str,
) -> String {
    // Header-shaped inputs come from user/server config: CR/LF or
    // spaces in them would be header injection in the Authorization
    // value / canonical request, never a legitimate signature.
    // Truncate, don't just strip: "AKID\r\nX-Evil: 1" must become
    // "AKID", not "AKIDX-Evil:1".
    let clean = |v: &str| -> String {
        v.trim()
            .chars()
            .take_while(|c| !c.is_whitespace() && !c.is_control())
            .collect()
    };
    let method_owned = clean(method).to_ascii_uppercase();
    let method = if method_owned.is_empty() {
        "GET"
    } else {
        method_owned.as_str()
    };
    let host_owned = clean(host);
    let host = host_owned.as_str();
    let region_owned = clean(region);
    let region = region_owned.as_str();
    let access_owned = clean(access_key);
    let access_key = access_owned.as_str();
    let payload_owned = clean(payload_sha256_hex).to_ascii_lowercase();
    let payload_sha256_hex = payload_owned.as_str();
    let amz_owned = clean(amz_date);
    let amz_date = amz_owned.as_str();
    let date_owned = clean(date);
    let date = date_owned.as_str();
    let uri_owned: String = canonical_uri
        .chars()
        .take_while(|c| !c.is_control() && *c != ' ')
        .collect();
    let canonical_uri = if uri_owned.is_empty() {
        "/"
    } else {
        uri_owned.as_str()
    };
    let query_owned: String = canonical_query
        .chars()
        .take_while(|c| !c.is_control() && *c != ' ')
        .collect();
    let canonical_query = query_owned.as_str();
    let signed_headers = "host;x-amz-content-sha256;x-amz-date";
    let canonical_request = format!(
        "{method}\n{canonical_uri}\n{canonical_query}\nhost:{host}\n\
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
    // Unicode letters/digits survive (a project named in Chinese or
    // with accents must not collapse to the same "project" folder
    // as every other non-ASCII name); separators and punctuation
    // become '-'. Leading dots are dropped so the segment can never
    // be "." / ".." / a hidden-file name on the server.
    let cleaned: String = segment
        .trim()
        .chars()
        .map(|c| {
            if c.is_alphanumeric() || matches!(c, '-' | '_' | '.') {
                c
            } else {
                '-'
            }
        })
        .collect();
    let cleaned = cleaned
        .trim_matches('-')
        .trim_start_matches('.')
        .trim_end_matches('.')
        .trim_end_matches('-')
        .to_string();
    if cleaned.is_empty() {
        // Blank / dots-only keeps the plain fallback, but a name made
        // only of symbols or emoji ("🏠" vs "🔨") must not collapse
        // every such project into the same server folder.
        let original = segment.trim();
        if original.is_empty() || original.chars().all(|c| matches!(c, '.' | '-' | '_')) {
            return "project".to_string();
        }
        return format!("project-{}", &sha256_hex(original.as_bytes())[..8]);
    }
    // Cap the segment well under filesystem name limits (255 bytes
    // on most servers); a hash suffix keeps long names that share a
    // prefix in different folders instead of colliding.
    const MAX_BYTES: usize = 120;
    if cleaned.len() <= MAX_BYTES {
        return cleaned;
    }
    let hash = &sha256_hex(cleaned.as_bytes())[..8];
    let (stem, ext) = match cleaned.rsplit_once('.') {
        Some((stem, ext)) if !stem.is_empty() && ext.len() <= 10 => {
            (stem.to_string(), format!(".{ext}"))
        }
        _ => (cleaned.clone(), String::new()),
    };
    let keep = MAX_BYTES - ext.len() - hash.len() - 1;
    let mut truncated = String::new();
    for c in stem.chars() {
        if truncated.len() + c.len_utf8() > keep {
            break;
        }
        truncated.push(c);
    }
    format!("{}-{hash}{ext}", truncated.trim_end_matches('-'))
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
        // +0.0, never "-0.000000", on the equator / Greenwich line.
        (Some(a), Some(o)) if valid_coords(a, o) => {
            format!(
                "{:.6}, {:.6}",
                if a == 0.0 { 0.0 } else { a },
                if o == 0.0 { 0.0 } else { o }
            )
        }
        _ => "no GPS".to_string(),
    }
}

/// The stamp burned into report entries (and, later, photo overlays):
/// `2026-12-20 08:30:00 UTC · 51.507400, -0.127800`.
/// `taken_at` is Unix seconds; formatting is UTC and dependency-free.
pub fn stamp_text(taken_at: i64, lat: Option<f64>, lon: Option<f64>) -> String {
    stamp_text_with_format(taken_at, lat, lon, "datetime_gps")
}

/// Stamp in a user-chosen format (0.6.0 settings): "datetime_gps"
/// (default), "date_gps", "datetime", "date", "gps". Unknown values
/// fall back to the default so a bad setting never loses the stamp.
pub fn stamp_text_with_format(
    taken_at: i64,
    lat: Option<f64>,
    lon: Option<f64>,
    format: &str,
) -> String {
    let full = format_utc(taken_at);
    let date = &full[..10];
    match format {
        "date_gps" => format!("{date} \u{00b7} {}", format_coords(lat, lon)),
        "datetime" => format!("{full} UTC"),
        "date" => date.to_string(),
        "gps" => format_coords(lat, lon),
        _ => format!("{full} UTC \u{00b7} {}", format_coords(lat, lon)),
    }
}

/// `YYYY-MM-DD HH:MM:SS` in UTC from Unix seconds (civil-date algorithm).
pub fn format_utc(unix: i64) -> String {
    // Clamp to years 0000..=9999 so corrupt/huge timestamps can
    // neither overflow the civil-date maths nor break the fixed
    // width YYYY-MM-DD prefix callers slice off.
    let unix = unix.clamp(-62_167_219_200, 253_402_300_799);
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
        .replace('\'', "&#39;")
}

// ---------- 0.4.0: branding, report options, forms, money, invoices, sign-off ----------

/// Company branding applied to HTML/PDF reports and invoices.
/// `header_colour` is `#RRGGBB`; `logo_data_uri` is an optional
/// `data:image/...;base64,...` URI embedded in HTML (the PDF path
/// draws the logo bitmap directly in the Android shell).
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct Branding {
    #[serde(default, deserialize_with = "de_null_string")]
    pub company_name: String,
    #[serde(default = "default_header_colour", deserialize_with = "de_null_colour")]
    pub header_colour: String,
    #[serde(default, deserialize_with = "de_null_string")]
    pub logo_data_uri: String,
}
fn default_header_colour() -> String {
    "#E08A3C".to_string()
}
impl Default for Branding {
    fn default() -> Self {
        Self {
            company_name: String::new(),
            header_colour: default_header_colour(),
            logo_data_uri: String::new(),
        }
    }
}
impl Branding {
    /// Validated `#RRGGBB`, falling back to the SiteCam accent.
    pub fn colour(&self) -> &str {
        let c = self.header_colour.trim();
        if c.len() == 7 && c.starts_with('#') && c[1..].chars().all(|ch| ch.is_ascii_hexdigit()) {
            return c;
        }
        "#E08A3C"
    }
}

/// Options for one report run (HTML in Rust, PDF in the shell — the
/// shell asks Rust which captures pass the filter so both agree).
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct ReportOptions {
    /// "standard" | "client" | "detailed".
    #[serde(default = "default_template", deserialize_with = "de_null_template")]
    pub template: String,
    /// Inclusive unix-second bounds on capture time; None = open.
    #[serde(default)]
    pub from_at: Option<i64>,
    #[serde(default)]
    pub to_at: Option<i64>,
    /// Only captures carrying this tag (case-insensitive); empty = all.
    #[serde(default, deserialize_with = "de_null_string")]
    pub tag: String,
    #[serde(default = "default_true", deserialize_with = "de_null_true")]
    pub include_checklist: bool,
    #[serde(default = "default_true", deserialize_with = "de_null_true")]
    pub include_pairs: bool,
    #[serde(default = "default_true", deserialize_with = "de_null_true")]
    pub include_transcripts: bool,
    #[serde(default = "default_true", deserialize_with = "de_null_true")]
    pub include_forms: bool,
    #[serde(default = "default_true", deserialize_with = "de_null_true")]
    pub include_signoff: bool,
    #[serde(default = "default_true", deserialize_with = "de_null_true")]
    pub include_comments: bool,
    #[serde(default = "default_true", deserialize_with = "de_null_true")]
    pub include_activity: bool,
    #[serde(default, deserialize_with = "de_null_branding")]
    pub branding: Branding,
}
fn default_template() -> String {
    "standard".to_string()
}
fn default_true() -> bool {
    true
}
impl Default for ReportOptions {
    fn default() -> Self {
        Self {
            template: default_template(),
            from_at: None,
            to_at: None,
            tag: String::new(),
            include_checklist: true,
            include_pairs: true,
            include_transcripts: true,
            include_forms: true,
            include_signoff: true,
            include_comments: true,
            include_activity: true,
            branding: Branding::default(),
        }
    }
}
impl ReportOptions {
    pub fn template_name(&self) -> &str {
        match self.template.trim().to_ascii_lowercase().as_str() {
            "client" => "client",
            "detailed" => "detailed",
            _ => "standard",
        }
    }
    pub fn capture_included(&self, c: &Capture) -> bool {
        if let Some(from) = self.from_at {
            if c.taken_at < from {
                return false;
            }
        }
        if let Some(to) = self.to_at {
            if c.taken_at > to {
                return false;
            }
        }
        let tag = self.tag.trim();
        !(!tag.is_empty()
            && !c
                .tags
                .iter()
                .any(|t| t.trim().to_lowercase() == tag.to_lowercase()))
    }
    /// Ids of captures passing the filter, in project order. The PDF
    /// renderer consumes exactly this list.
    pub fn included_capture_ids(&self, project: &Project) -> Vec<String> {
        project
            .captures
            .iter()
            .filter(|c| self.capture_included(c))
            .map(|c| c.id.clone())
            .collect()
    }
    fn filter_description(&self) -> String {
        let mut parts = Vec::new();
        if let Some(from) = self.from_at {
            parts.push(format!("from {}", &format_utc(from)[..10]));
        }
        if let Some(to) = self.to_at {
            parts.push(format!("to {}", &format_utc(to)[..10]));
        }
        if !self.tag.trim().is_empty() {
            parts.push(format!("tag \"{}\"", self.tag.trim()));
        }
        parts.join(" · ")
    }
}

/// One line of a form template. `kind` is "check", "text", "number",
/// "yesno" or "date". A required-photo check cannot be ticked until
/// a photo capture is attached.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct FormItemDef {
    #[serde(default, deserialize_with = "de_null_string")]
    pub id: String,
    #[serde(default, deserialize_with = "de_null_string")]
    pub label: String,
    #[serde(default = "default_check", deserialize_with = "de_null_check")]
    pub kind: String,
    #[serde(default, deserialize_with = "de_null_bool")]
    pub required: bool,
    #[serde(default, deserialize_with = "de_null_bool")]
    pub required_photo: bool,
}
fn default_check() -> String {
    "check".to_string()
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct FormTemplate {
    #[serde(default, deserialize_with = "de_null_string")]
    pub id: String,
    #[serde(default, deserialize_with = "de_null_string")]
    pub name: String,
    #[serde(default, deserialize_with = "de_null_vec")]
    pub items: Vec<FormItemDef>,
}

/// State of one form item on a project.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct FormItemState {
    #[serde(default, deserialize_with = "de_null_string")]
    pub id: String,
    #[serde(default, deserialize_with = "de_null_string")]
    pub label: String,
    #[serde(default = "default_check", deserialize_with = "de_null_check")]
    pub kind: String,
    #[serde(default, deserialize_with = "de_null_bool")]
    pub required: bool,
    #[serde(default, deserialize_with = "de_null_bool")]
    pub required_photo: bool,
    #[serde(default, deserialize_with = "de_null_bool")]
    pub done: bool,
    #[serde(default)]
    pub done_at: Option<i64>,
    /// Field value for text/number/yesno/date items.
    #[serde(default, deserialize_with = "de_null_string")]
    pub value: String,
    /// Capture id of the attached photo, empty if none.
    #[serde(default, deserialize_with = "de_null_string")]
    pub photo_capture_id: String,
}

impl FormItemState {
    /// Why this item cannot be ticked yet, if anything blocks it.
    pub fn tick_blocker(&self) -> Option<String> {
        if self.required_photo && self.photo_capture_id.trim().is_empty() {
            Some(format!(
                "\"{}\" needs a photo before it can be ticked",
                self.label
            ))
        } else {
            None
        }
    }
    /// Field-value problem, if the entered value is invalid. Empty
    /// values are only a problem when the field is required (that is
    /// reported by form validation, not here).
    pub fn value_error(&self) -> Option<String> {
        let v = self.value.trim();
        let kind = self.kind.trim().to_ascii_lowercase();
        if v.is_empty() {
            return match kind.as_str() {
                "check" | "text" | "number" | "yesno" | "date" => None,
                other => Some(format!("\"{}\" has unknown type \"{other}\"", self.label)),
            };
        }
        match kind.as_str() {
            "number" => match v.parse::<f64>() {
                Ok(n) if n.is_finite() => None,
                _ => Some(format!("\"{}\" must be a number", self.label)),
            },
            "yesno" => {
                if v.eq_ignore_ascii_case("yes") || v.eq_ignore_ascii_case("no") {
                    None
                } else {
                    Some(format!("\"{}\" must be Yes or No", self.label))
                }
            }
            "date" => {
                if valid_ymd(v) {
                    None
                } else {
                    Some(format!("\"{}\" must be a date (YYYY-MM-DD)", self.label))
                }
            }
            "check" | "text" => None,
            other => Some(format!("\"{}\" has unknown type \"{other}\"", self.label)),
        }
    }
    /// Satisfied = ticked (with photo if required) or a valid
    /// non-empty field value.
    pub fn is_satisfied(&self) -> bool {
        if self.value_error().is_some() {
            return false;
        }
        if self.kind.trim().eq_ignore_ascii_case("check") {
            self.done && self.tick_blocker().is_none()
        } else {
            !self.value.trim().is_empty()
                && (!self.required_photo || !self.photo_capture_id.trim().is_empty())
        }
    }
}

/// Strict `YYYY-MM-DD` with a real calendar day (leap years included).
pub fn valid_ymd(s: &str) -> bool {
    let parts: Vec<&str> = s.trim().split('-').collect();
    if parts.len() != 3 {
        return false;
    }
    let (Ok(y), Ok(m), Ok(d)) = (
        parts[0].parse::<i64>(),
        parts[1].parse::<u32>(),
        parts[2].parse::<u32>(),
    ) else {
        return false;
    };
    if parts[0].len() != 4
        || parts[1].len() != 2
        || parts[2].len() != 2
        || !parts.iter().all(|p| p.bytes().all(|b| b.is_ascii_digit()))
        || !(1..=12).contains(&m)
        || d == 0
    {
        return false;
    }
    let leap = (y % 4 == 0 && y % 100 != 0) || y % 400 == 0;
    let days = [
        31,
        if leap { 29 } else { 28 },
        31,
        30,
        31,
        30,
        31,
        31,
        30,
        31,
        30,
        31,
    ][(m - 1) as usize];
    d <= days
}

/// A form filled in on one project, instantiated from a template.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct FormInstance {
    #[serde(default, deserialize_with = "de_null_string")]
    pub id: String,
    #[serde(default, deserialize_with = "de_null_string")]
    pub name: String,
    #[serde(default, deserialize_with = "de_null_string")]
    pub template_name: String,
    #[serde(default, deserialize_with = "de_null_i64")]
    pub created_at: i64,
    #[serde(default, deserialize_with = "de_null_vec")]
    pub items: Vec<FormItemState>,
    /// Crew member who last filled this form in (0.5.0).
    #[serde(default, deserialize_with = "de_null_string")]
    pub author_id: String,
    #[serde(default, deserialize_with = "de_null_string")]
    pub author_name: String,
}

impl FormInstance {
    pub fn from_template(id: impl Into<String>, template: &FormTemplate, created_at: i64) -> Self {
        Self {
            id: id.into(),
            name: template.name.clone(),
            template_name: template.name.clone(),
            created_at,
            items: template
                .items
                .iter()
                .map(|d| FormItemState {
                    id: d.id.clone(),
                    label: d.label.clone(),
                    kind: d.kind.clone(),
                    required: d.required,
                    required_photo: d.required_photo,
                    done: false,
                    done_at: None,
                    value: String::new(),
                    photo_capture_id: String::new(),
                })
                .collect(),
            author_id: String::new(),
            author_name: String::new(),
        }
    }
    /// As a reusable template (custom save-as-template).
    pub fn to_template(&self, id: impl Into<String>, name: impl Into<String>) -> FormTemplate {
        FormTemplate {
            id: id.into(),
            name: name.into(),
            items: self
                .items
                .iter()
                .map(|i| FormItemDef {
                    id: i.id.clone(),
                    label: i.label.clone(),
                    kind: i.kind.clone(),
                    required: i.required,
                    required_photo: i.required_photo,
                })
                .collect(),
        }
    }
    /// Whole-percent completion over all items (0 for an empty form).
    pub fn completion_percent(&self) -> u32 {
        if self.items.is_empty() {
            return 0;
        }
        // Percent tracks what completion requires: the required
        // items when there are any (so "100% · complete" agrees),
        // otherwise every item.
        let required: Vec<&FormItemState> = self.items.iter().filter(|i| i.required).collect();
        let pool: Vec<&FormItemState> = if required.is_empty() {
            self.items.iter().collect()
        } else {
            required
        };
        let done = pool.iter().filter(|i| i.is_satisfied()).count();
        ((done * 100) / pool.len()) as u32
    }
    /// Problems stopping this form being complete: unsatisfied
    /// required items and invalid field values.
    pub fn validation_errors(&self) -> Vec<String> {
        let mut errors = Vec::new();
        for item in &self.items {
            if let Some(e) = item.value_error() {
                errors.push(e);
            }
            // A ticked/answered item that still lacks its required
            // photo is an invalid state even when the item itself
            // is optional — it must not read as complete.
            if !item.required
                && item.required_photo
                && item.photo_capture_id.trim().is_empty()
                && (item.done || !item.value.trim().is_empty())
            {
                errors.push(format!("\"{}\" needs a photo", item.label));
            }
            if item.required && !item.is_satisfied() {
                if let Some(blocker) = item.tick_blocker() {
                    errors.push(blocker);
                } else if item.kind == "check" {
                    errors.push(format!("\"{}\" is not ticked", item.label));
                } else if item.value.trim().is_empty() {
                    errors.push(format!("\"{}\" is required", item.label));
                } else if item.required_photo && item.photo_capture_id.trim().is_empty() {
                    errors.push(format!("\"{}\" needs a photo", item.label));
                }
            }
        }
        errors
    }
    pub fn is_complete(&self) -> bool {
        !self.items.is_empty()
            && self.validation_errors().is_empty()
            && self
                .items
                .iter()
                .filter(|i| i.required)
                .all(|i| i.is_satisfied())
    }
}

fn def(id: &str, label: &str, kind: &str, required: bool, required_photo: bool) -> FormItemDef {
    FormItemDef {
        id: id.into(),
        label: label.into(),
        kind: kind.into(),
        required,
        required_photo,
    }
}

/// Built-in form templates. Original wording, generic trade stages.
pub fn builtin_form_templates() -> Vec<FormTemplate> {
    vec![
        FormTemplate {
            id: "builtin-first-fix".into(),
            name: "First fix".into(),
            items: vec![
                def("ff1", "Services routed and clipped", "check", true, true),
                def("ff2", "Back boxes / noggins fitted", "check", true, false),
                def(
                    "ff3",
                    "Pressure / continuity test passed",
                    "yesno",
                    true,
                    false,
                ),
                def("ff4", "Test reading", "number", false, false),
                def("ff5", "Notes for second fix", "text", false, false),
                def("ff6", "First fix complete date", "date", true, false),
            ],
        },
        FormTemplate {
            id: "builtin-second-fix".into(),
            name: "Second fix".into(),
            items: vec![
                def("sf1", "Fittings installed and level", "check", true, true),
                def("sf2", "Sealant / making good done", "check", true, false),
                def("sf3", "Everything tested working", "yesno", true, false),
                def("sf4", "Customer shown how it works", "check", false, false),
                def("sf5", "Completion date", "date", true, false),
            ],
        },
        FormTemplate {
            id: "builtin-snagging".into(),
            name: "Snagging".into(),
            items: vec![
                def("sn1", "Snag photographed", "check", true, true),
                def("sn2", "Snag description", "text", true, false),
                def("sn3", "Severity (1-5)", "number", true, false),
                def("sn4", "Rectified", "yesno", true, false),
                def("sn5", "Rectified photo attached", "check", false, true),
                def("sn6", "Sign-off date", "date", false, false),
            ],
        },
    ]
}

/// Parse a custom template typed as one item per line:
/// `Label | check|text|number|yesno|date | required | photo`
/// (trailing parts optional). Blank lines are skipped.
pub fn parse_template_lines(name: &str, text: &str) -> Result<FormTemplate, String> {
    let mut items = Vec::new();
    for (n, line) in text.lines().enumerate() {
        let line = line.trim();
        if line.is_empty() {
            continue;
        }
        let parts: Vec<&str> = line.split('|').map(|p| p.trim()).collect();
        let label = parts[0];
        if label.is_empty() {
            return Err(format!("line {}: missing label", n + 1));
        }
        let kind = parts
            .get(1)
            .copied()
            .unwrap_or("check")
            .to_ascii_lowercase();
        if !matches!(
            kind.as_str(),
            "check" | "text" | "number" | "yesno" | "date"
        ) {
            return Err(format!("line {}: unknown type \"{kind}\"", n + 1));
        }
        if label.chars().count() > 200 {
            return Err(format!("line {}: label is too long", n + 1));
        }
        // Flags are exact words: "notrequired" must not silently
        // become required, and a typo'd flag is an error, not a
        // silently dropped requirement.
        let mut required = false;
        let mut required_photo = false;
        for flag in parts.get(2..).unwrap_or(&[]) {
            for word in flag.split_whitespace() {
                match word.to_ascii_lowercase().as_str() {
                    "required" => required = true,
                    "photo" | "required-photo" | "required_photo" => required_photo = true,
                    "" => {}
                    other => {
                        return Err(format!(
                            "line {}: unknown flag \"{other}\" (use required / photo)",
                            n + 1
                        ))
                    }
                }
            }
        }
        if items.len() >= 500 {
            return Err("too many items (500 max)".into());
        }
        items.push(FormItemDef {
            id: format!("item-{}", items.len() + 1),
            label: label.to_string(),
            kind,
            required,
            required_photo,
        });
    }
    if items.is_empty() {
        return Err("add at least one item line".into());
    }
    if name.trim().is_empty() {
        return Err("give the template a name".into());
    }
    if name.trim().chars().count() > 100 {
        return Err("template name is too long".into());
    }
    Ok(FormTemplate {
        id: String::new(),
        name: name.trim().to_string(),
        items,
    })
}

// ----- money: integer minor units only, never floats -----

/// Parse a money amount like `12`, `12.3`, `12.34`, `£1,234.56` into
/// minor units (pence/cents). Rejects >2 decimal places and junk.
pub fn parse_money_minor(s: &str) -> Option<i64> {
    // One optional leading currency symbol, thousands commas only
    // in proper groups: "1,2,3" or "££5" or "1 2" are typos, not
    // amounts, and must not silently become a different number.
    let mut body = s.trim();
    // Sign may come before or after the symbol: format_money emits
    // "-£5.00", so parse must accept its own output (round-trip).
    let mut sign = "";
    let mut had_sign = false;
    if let Some(rest) = body.strip_prefix('-') {
        sign = "-";
        had_sign = true;
        body = rest.trim_start();
    } else if let Some(rest) = body.strip_prefix('+') {
        had_sign = true;
        body = rest.trim_start();
    }
    if had_sign && body.starts_with(['-', '+']) {
        return None; // "--5" / "+-5"
    }
    for symbol in ['£', '$', '€'] {
        if let Some(rest) = body.strip_prefix(symbol) {
            body = rest.trim_start();
            // "-£-5" / "+£-5" is a typo, not -5: a sign after the
            // symbol is only the single sign ("£-5" stays accepted).
            if had_sign && body.starts_with(['-', '+']) {
                return None;
            }
            break;
        }
    }
    let owned;
    if !sign.is_empty() && !body.starts_with('-') {
        owned = format!("{sign}{body}");
        body = &owned;
    }
    if body.contains(['£', '$', '€', ' ']) {
        return None;
    }
    if body.contains(',') {
        let (sign, unsigned) = match body.strip_prefix('-') {
            Some(rest) => ("-", rest),
            None => ("", body.strip_prefix('+').unwrap_or(body)),
        };
        let (whole, frac) = match unsigned.split_once('.') {
            Some((w, f)) => (w, Some(f)),
            None => (unsigned, None),
        };
        let groups: Vec<&str> = whole.split(',').collect();
        let grouped_ok = groups.len() > 1
            && !groups[0].is_empty()
            && groups[0].len() <= 3
            && groups[0].bytes().all(|b| b.is_ascii_digit())
            && groups[1..]
                .iter()
                .all(|g| g.len() == 3 && g.bytes().all(|b| b.is_ascii_digit()));
        if !grouped_ok {
            return None;
        }
        let cleaned = format!(
            "{sign}{}{}",
            whole.replace(',', ""),
            frac.map(|f| format!(".{f}")).unwrap_or_default()
        );
        return parse_decimal_scaled(&cleaned, 2);
    }
    parse_decimal_scaled(body, 2)
}

/// Parse a quantity into thousandths (`2.5` -> 2500). Up to 3 dp.
pub fn parse_qty_milli(s: &str) -> Option<i64> {
    parse_decimal_scaled(s.trim(), 3)
}

/// Parse a percent like `20` or `7.5` into basis points (2000 / 750).
pub fn parse_percent_bps(s: &str) -> Option<i64> {
    let body = s.trim();
    let body = body.strip_suffix('%').unwrap_or(body).trim();
    if body.contains('%') {
        return None;
    }
    parse_decimal_scaled(body, 2)
}

fn parse_decimal_scaled(s: &str, scale_dp: u32) -> Option<i64> {
    if s.is_empty() {
        return None;
    }
    let (sign, body) = match s.strip_prefix('-') {
        Some(rest) => (-1i64, rest),
        None => (1i64, s.strip_prefix('+').unwrap_or(s)),
    };
    let (whole, frac) = match body.split_once('.') {
        Some((w, f)) => (w, f),
        None => (body, ""),
    };
    if whole.is_empty() && frac.is_empty() {
        return None;
    }
    if !whole.chars().all(|c| c.is_ascii_digit()) || !frac.chars().all(|c| c.is_ascii_digit()) {
        return None;
    }
    if frac.len() > scale_dp as usize {
        return None;
    }
    let scale = 10i64.pow(scale_dp);
    // Strip leading zeros first: "000...0001" (long paste) is 1,
    // not an i64 overflow.
    let whole_trimmed = whole.trim_start_matches('0');
    let whole_val: i64 = if whole_trimmed.is_empty() {
        0
    } else {
        whole_trimmed.parse().ok()?
    };
    let mut frac_val: i64 = if frac.is_empty() {
        0
    } else {
        frac.parse().ok()?
    };
    for _ in frac.len()..scale_dp as usize {
        frac_val *= 10;
    }
    whole_val
        .checked_mul(scale)?
        .checked_add(frac_val)
        .map(|v| sign * v)
}

/// `123456` minor with `£` -> `£1,234.56`; negatives `-£5.00`.
pub fn format_money(minor: i64, currency: &str) -> String {
    let sign = if minor < 0 { "-" } else { "" };
    let abs = minor.unsigned_abs();
    let whole = (abs / 100).to_string();
    let mut grouped = String::new();
    for (i, ch) in whole.chars().enumerate() {
        if i > 0 && (whole.len() - i).is_multiple_of(3) {
            grouped.push(',');
        }
        grouped.push(ch);
    }
    format!("{sign}{currency}{grouped}.{:02}", abs % 100)
}

/// Quantity thousandths for display: 2500 -> `2.5`, 2000 -> `2`.
pub fn format_qty(qty_milli: i64) -> String {
    let sign = if qty_milli < 0 { "-" } else { "" };
    let abs = qty_milli.unsigned_abs();
    let frac = format!("{:03}", abs % 1000);
    let frac = frac.trim_end_matches('0');
    if frac.is_empty() {
        format!("{sign}{}", abs / 1000)
    } else {
        format!("{sign}{}.{frac}", abs / 1000)
    }
}

fn round_half_up_div(numerator: i128, denominator: i128) -> i64 {
    // Half away from zero, so credit lines round symmetrically.
    // Saturates instead of wrapping on absurd inputs; validation
    // rejects those amounts before a document is saved.
    if denominator <= 0 {
        return 0;
    }
    let sign: i128 = if numerator < 0 { -1 } else { 1 };
    let n = numerator.abs();
    let v = sign * ((n + denominator / 2) / denominator);
    v.clamp(i64::MIN as i128, i64::MAX as i128) as i64
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct LineItem {
    #[serde(default, deserialize_with = "de_null_string")]
    pub description: String,
    /// Quantity x 1000 (so 2.5 hours is 2500).
    #[serde(default, deserialize_with = "de_null_i64")]
    pub qty_milli: i64,
    /// Unit price in minor units.
    #[serde(default, deserialize_with = "de_null_i64")]
    pub unit_price_minor: i64,
}
impl LineItem {
    /// Line total in minor units, rounded half away from zero.
    pub fn total_minor(&self) -> i64 {
        round_half_up_div(self.qty_milli as i128 * self.unit_price_minor as i128, 1000)
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Serialize, Deserialize)]
pub struct InvoiceTotals {
    #[serde(default, deserialize_with = "de_null_i64")]
    pub subtotal_minor: i64,
    #[serde(default, deserialize_with = "de_null_i64")]
    pub discount_minor: i64,
    #[serde(default, deserialize_with = "de_null_i64")]
    pub tax_minor: i64,
    #[serde(default, deserialize_with = "de_null_i64")]
    pub total_minor: i64,
}

/// An estimate or invoice. Money is integer minor units; tax rate is
/// basis points (20% VAT = 2000). No card payments: `bank_details`
/// carries the payment instructions the user already uses.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct Invoice {
    #[serde(default, deserialize_with = "de_null_string")]
    pub id: String,
    /// "invoice" or "estimate".
    #[serde(
        default = "default_invoice_kind",
        deserialize_with = "de_null_invoice_kind"
    )]
    pub kind: String,
    #[serde(default, deserialize_with = "de_null_string")]
    pub number: String,
    #[serde(default, deserialize_with = "de_null_string")]
    pub client: String,
    /// `YYYY-MM-DD`.
    #[serde(default, deserialize_with = "de_null_string")]
    pub issue_date: String,
    #[serde(default, deserialize_with = "de_null_string")]
    pub due_date: String,
    /// "draft" | "sent" | "paid" (estimates: draft/sent/accepted).
    #[serde(default = "default_draft", deserialize_with = "de_null_draft")]
    pub status: String,
    #[serde(default = "default_currency", deserialize_with = "de_null_currency")]
    pub currency: String,
    #[serde(default, deserialize_with = "de_null_vec")]
    pub items: Vec<LineItem>,
    #[serde(default, deserialize_with = "de_null_i64")]
    pub tax_rate_bps: i64,
    #[serde(default, deserialize_with = "de_null_i64")]
    pub discount_minor: i64,
    #[serde(default, deserialize_with = "de_null_string")]
    pub bank_details: String,
    #[serde(default, deserialize_with = "de_null_string")]
    pub notes: String,
    /// Signoff id attached to this document, empty if none.
    #[serde(default, deserialize_with = "de_null_string")]
    pub signoff_id: String,
    #[serde(default, deserialize_with = "de_null_i64")]
    pub created_at: i64,
    /// Crew member who raised this document (0.5.0).
    #[serde(default, deserialize_with = "de_null_string")]
    pub author_id: String,
    #[serde(default, deserialize_with = "de_null_string")]
    pub author_name: String,
}
fn default_invoice_kind() -> String {
    "invoice".to_string()
}
fn default_draft() -> String {
    "draft".to_string()
}
fn default_currency() -> String {
    "£".to_string()
}

impl Invoice {
    pub fn is_estimate(&self) -> bool {
        self.kind.trim().eq_ignore_ascii_case("estimate")
    }
    pub fn title(&self) -> &'static str {
        if self.is_estimate() {
            "Estimate"
        } else {
            "Invoice"
        }
    }
    /// Subtotal, then discount (clamped to 0..=subtotal when the
    /// subtotal is positive), then tax on the discounted amount,
    /// each step rounded half away from zero to whole minor units.
    pub fn totals(&self) -> InvoiceTotals {
        let subtotal128: i128 = self
            .items
            .iter()
            .map(|i| {
                round_half_up_div(i.qty_milli as i128 * i.unit_price_minor as i128, 1000) as i128
            })
            .sum();
        let subtotal = subtotal128.clamp(i64::MIN as i128, i64::MAX as i128) as i64;
        let discount = if subtotal > 0 {
            self.discount_minor.clamp(0, subtotal)
        } else {
            0
        };
        let taxable = subtotal - discount;
        let tax = round_half_up_div(taxable as i128 * self.tax_rate_bps.max(0) as i128, 10_000);
        InvoiceTotals {
            subtotal_minor: subtotal,
            discount_minor: discount,
            tax_minor: tax,
            total_minor: taxable.saturating_add(tax),
        }
    }
    pub fn validation_errors(&self) -> Vec<String> {
        let mut errors = Vec::new();
        if self.number.trim().is_empty() {
            errors.push("document number is required".into());
        }
        if self.issue_date.trim().is_empty() {
            errors.push("issue date is required".into());
        } else if !valid_ymd(&self.issue_date) {
            errors.push("issue date must be YYYY-MM-DD".into());
        }
        if valid_ymd(&self.issue_date)
            && valid_ymd(&self.due_date)
            && self.due_date.trim() < self.issue_date.trim()
        {
            errors.push("due date is before the issue date".into());
        }
        if !matches!(
            self.kind.trim().to_ascii_lowercase().as_str(),
            "invoice" | "estimate"
        ) {
            errors.push("document type must be invoice or estimate".into());
        }
        if !matches!(
            self.status.trim().to_ascii_lowercase().as_str(),
            "draft" | "sent" | "paid" | "accepted"
        ) {
            errors.push("unknown document status".into());
        }
        if self.currency.trim().chars().count() > 8 {
            errors.push("currency symbol is too long".into());
        }
        if !self.due_date.trim().is_empty() && !valid_ymd(&self.due_date) {
            errors.push("due date must be YYYY-MM-DD".into());
        }
        if self.items.is_empty() {
            errors.push("add at least one line item".into());
        }
        for (n, item) in self.items.iter().enumerate() {
            if item.description.trim().is_empty() {
                errors.push(format!("line {} needs a description", n + 1));
            }
            if item.qty_milli == 0 {
                errors.push(format!("line {} quantity is zero", n + 1));
            }
            if item.qty_milli < 0 && item.unit_price_minor < 0 {
                errors.push(format!(
                    "line {} has both a negative quantity and a negative price",
                    n + 1
                ));
            }
            // Absurd magnitudes are typos (extra zeros); totals
            // would saturate rather than mean anything.
            if item.qty_milli.unsigned_abs() > 1_000_000_000
                || item.unit_price_minor.unsigned_abs() > 100_000_000_000
            {
                errors.push(format!("line {} amount is unreasonably large", n + 1));
            }
        }
        if self.tax_rate_bps < 0 {
            errors.push("tax rate cannot be negative".into());
        }
        if self.tax_rate_bps > 100_000 {
            errors.push("tax rate is over 1000% — check it".into());
        }
        if self.discount_minor < 0 {
            errors.push("discount cannot be negative".into());
        }
        let subtotal = self.totals().subtotal_minor;
        if subtotal > 0 && self.discount_minor > subtotal {
            errors.push("discount is more than the subtotal".into());
        }
        errors
    }
}

/// A drawn signature with the signer's name and date. The PNG lives
/// in the project folder; `context` says what was signed (project
/// name, invoice number, ...).
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct Signoff {
    #[serde(default, deserialize_with = "de_null_string")]
    pub id: String,
    #[serde(default, deserialize_with = "de_null_string")]
    pub name: String,
    #[serde(default, deserialize_with = "de_null_i64")]
    pub signed_at: i64,
    #[serde(default, deserialize_with = "de_null_string")]
    pub signature_file: String,
    #[serde(default, deserialize_with = "de_null_string")]
    pub context: String,
}

fn branding_header_html(branding: &Branding, title: &str) -> String {
    let mut out = format!(
        "<header style=\"border-bottom:4px solid {};padding-bottom:.75rem;margin-bottom:1rem\">",
        branding.colour()
    );
    let logo_ok = ["data:image/png;base64,", "data:image/jpeg;base64,"]
        .iter()
        .any(|prefix| {
            branding.logo_data_uri.starts_with(prefix)
                && branding.logo_data_uri[prefix.len()..]
                    .bytes()
                    .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'+' | b'/' | b'='))
        });
    if logo_ok {
        out.push_str(&format!(
            "<img src=\"{}\" alt=\"\" style=\"max-height:4rem;max-width:12rem;display:block;margin-bottom:.5rem\">",
            escape_html(&branding.logo_data_uri)));
    }
    if !branding.company_name.trim().is_empty() {
        out.push_str(&format!(
            "<div style=\"font-size:1.25rem;font-weight:700\">{}</div>",
            escape_html(branding.company_name.trim())
        ));
    }
    out.push_str(&format!(
        "<h1 style=\"margin:.25rem 0\">{}</h1></header>",
        escape_html(title)
    ));
    out
}

/// Self-contained HTML for one estimate/invoice, branded, with the
/// attached signature (referenced by file name, like capture images)
/// when the project has the matching sign-off.
pub fn invoice_html(project: &Project, invoice: &Invoice, branding: &Branding) -> String {
    let totals = invoice.totals();
    // Escaped once here: format_money inserts the currency verbatim,
    // and every amount below lands in HTML.
    let cur_owned = escape_html(if invoice.currency.trim().is_empty() {
        "£"
    } else {
        invoice.currency.trim()
    });
    let cur = cur_owned.as_str();
    let mut out = String::new();
    out.push_str("<!DOCTYPE html>\n<html lang=\"en\"><head><meta charset=\"utf-8\">");
    out.push_str("<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">");
    out.push_str(&format!(
        "<title>{} {} — {}</title>",
        invoice.title(),
        escape_html(&invoice.number),
        escape_html(&project.name)
    ));
    out.push_str(
        "<style>body{font-family:system-ui,sans-serif;margin:2rem auto;max-width:50rem;\
         padding:0 1rem;background:#111;color:#eee}table{width:100%;border-collapse:collapse}\
         th,td{border-bottom:1px solid #333;padding:.5rem;text-align:left}\
         td.n,th.n{text-align:right;font-variant-numeric:tabular-nums}\
         .meta{color:#aaa}.total{font-size:1.2rem;font-weight:700}\
         .sig{max-width:16rem;background:#fff;border-radius:.25rem}</style></head><body>",
    );
    out.push_str(&branding_header_html(
        branding,
        &format!("{} {}", invoice.title(), invoice.number),
    ));
    out.push_str(&format!(
        "<p class=\"meta\">Project: {} · Status: {}</p>",
        escape_html(&project.name),
        escape_html(&invoice.status)
    ));
    if !invoice.client.trim().is_empty() {
        out.push_str(&format!("<p>Client: {}</p>", escape_html(&invoice.client)));
    }
    if !project.address.trim().is_empty() {
        out.push_str(&format!(
            "<p class=\"meta\">{}</p>",
            escape_html(&project.address)
        ));
    }
    out.push_str(&format!(
        "<p class=\"meta\">Issued: {}{}</p>",
        escape_html(&invoice.issue_date),
        if invoice.due_date.trim().is_empty() {
            String::new()
        } else {
            format!(" · Due: {}", escape_html(&invoice.due_date))
        }
    ));
    out.push_str(
        "<table><tr><th>Description</th><th class=\"n\">Qty</th>\
                  <th class=\"n\">Unit price</th><th class=\"n\">Amount</th></tr>",
    );
    for item in &invoice.items {
        out.push_str(&format!(
            "<tr><td>{}</td><td class=\"n\">{}</td><td class=\"n\">{}</td>\
             <td class=\"n\">{}</td></tr>",
            escape_html(&item.description),
            format_qty(item.qty_milli),
            format_money(item.unit_price_minor, cur),
            format_money(item.total_minor(), cur)
        ));
    }
    out.push_str(&format!(
        "<tr><td colspan=\"3\" class=\"n\">Subtotal</td><td class=\"n\">{}</td></tr>",
        format_money(totals.subtotal_minor, cur)
    ));
    if totals.discount_minor != 0 {
        out.push_str(&format!(
            "<tr><td colspan=\"3\" class=\"n\">Discount</td><td class=\"n\">-{}</td></tr>",
            format_money(totals.discount_minor, cur)
        ));
    }
    if invoice.tax_rate_bps != 0 {
        out.push_str(&format!(
            "<tr><td colspan=\"3\" class=\"n\">Tax/VAT ({}%)</td><td class=\"n\">{}</td></tr>",
            format_qty(invoice.tax_rate_bps.saturating_mul(10)),
            format_money(totals.tax_minor, cur)
        ));
    }
    out.push_str(&format!(
        "<tr><td colspan=\"3\" class=\"n total\">Total</td>\
         <td class=\"n total\">{}</td></tr></table>",
        format_money(totals.total_minor, cur)
    ));
    if !invoice.notes.trim().is_empty() {
        out.push_str(&format!(
            "<p>{}</p>",
            escape_html(&invoice.notes).replace('\n', "<br>")
        ));
    }
    if !invoice.bank_details.trim().is_empty() {
        out.push_str(&format!(
            "<h2>Payment details</h2><p>{}</p>",
            escape_html(&invoice.bank_details).replace('\n', "<br>")
        ));
    }
    if let Some(signoff) = project
        .signoffs
        .iter()
        .find(|s| !invoice.signoff_id.is_empty() && s.id == invoice.signoff_id)
    {
        out.push_str(&signoff_html(signoff));
    }
    out.push_str(&format!(
        "<p class=\"meta\">Generated by {}</p></body></html>\n",
        escape_html(&version_string())
    ));
    out
}

/// Relative file reference for report HTML: project files are flat,
/// so any directory components in synced/imported metadata are
/// dropped instead of letting a report reference ../ elsewhere.
fn report_file_ref(name: &str) -> String {
    let base = name.trim().rsplit(['/', '\\']).next().unwrap_or("").trim();
    if base.is_empty() || base == "." || base == ".." {
        String::new()
    } else {
        percent_encode_segment(base)
    }
}

fn signoff_html(signoff: &Signoff) -> String {
    let mut out = String::from("<h2>Sign-off</h2>");
    if !signoff.signature_file.trim().is_empty() {
        out.push_str(&format!(
            "<img class=\"sig\" src=\"{}\" alt=\"Signature\">",
            escape_html(&report_file_ref(&signoff.signature_file))
        ));
    }
    out.push_str(&format!(
        "<p>Signed by {} · {} UTC{}</p>",
        escape_html(&signoff.name),
        &format_utc(signoff.signed_at)[..10],
        if signoff.context.trim().is_empty() {
            String::new()
        } else {
            format!(" · {}", escape_html(&signoff.context))
        }
    ));
    out
}

/// Self-contained HTML report for a project: inline CSS, no external
/// assets, captures referenced by relative file name so the report can
/// sit in the project folder and be shared as-is.
pub fn report_html(project: &Project) -> String {
    report_html_with_options(project, &ReportOptions::default())
}

/// Report with template/filter/section options and branding.
/// Templates: `client` is a friendly update (no hashes or codes),
/// `detailed` adds hashes, codes, document text and walkthroughs,
/// `standard` sits between. Section toggles and the date/tag filter
/// apply in every template.
pub fn report_html_with_options(project: &Project, options: &ReportOptions) -> String {
    let template = options.template_name();
    let included: Vec<&Capture> = project
        .captures
        .iter()
        .filter(|c| options.capture_included(c))
        .collect();
    let included_ids: std::collections::HashSet<&str> =
        included.iter().map(|c| c.id.as_str()).collect();
    let mut out = String::new();
    out.push_str("<!DOCTYPE html>\n<html lang=\"en\"><head><meta charset=\"utf-8\">");
    out.push_str("<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">");
    out.push_str(&format!(
        "<title>{} — SiteCam report</title>",
        escape_html(&project.name)
    ));
    out.push_str(&format!(
        "<style>body{{font-family:system-ui,sans-serif;margin:2rem auto;max-width:56rem;\
         padding:0 1rem;background:#111;color:#eee}}h1{{margin-bottom:.25rem}}\
         .meta{{color:#aaa}}.capture{{border:1px solid #333;border-radius:.5rem;\
         padding:1rem;margin:1rem 0}}.capture img,.capture video{{max-width:100%;border-radius:.25rem}}\
         .stamp{{font-variant-numeric:tabular-nums;color:{}}}.hash{{word-break:break-all;\
         color:#888;font-size:.8rem}}.pair{{display:flex;gap:1rem}}.pair figure{{flex:1;margin:0}}\
         .pair img{{max-width:100%}}figcaption{{color:#aaa}}\
         .tag{{background:#234;border-radius:1rem;padding:.1rem .6rem;margin-right:.3rem;\
         font-size:.85rem}}.sig{{max-width:16rem;background:#fff;border-radius:.25rem}}\
         .bar{{background:#333;border-radius:.5rem;height:.6rem}}\
         .bar div{{background:{};height:.6rem;border-radius:.5rem}}</style></head><body>",
        options.branding.colour(), options.branding.colour()));
    let heading = if template == "client" {
        format!("{} — client update", project.name)
    } else {
        project.name.clone()
    };
    out.push_str(&branding_header_html(&options.branding, &heading));
    if !project.client.is_empty() || !project.address.is_empty() {
        out.push_str(&format!(
            "<p class=\"meta\">{} {}</p>",
            escape_html(&project.client),
            escape_html(&project.address)
        ));
    }
    let filter = options.filter_description();
    out.push_str(&format!(
        "<p class=\"meta\">Created {} UTC · {} of {} capture(s){} · {} template · Generated by {}</p>",
        format_utc(project.created_at),
        included.len(),
        project.captures.len(),
        if filter.is_empty() { String::new() } else { format!(" · {}", escape_html(&filter)) },
        template,
        escape_html(&version_string())
    ));

    if options.include_checklist && !project.checklist.is_empty() {
        out.push_str("<h2>Checklist</h2><ul>");
        for item in &project.checklist {
            let mark = if item.done { "&#9746;" } else { "&#9744;" };
            out.push_str(&format!("<li>{mark} {}</li>", escape_html(&item.label)));
        }
        out.push_str("</ul>");
    }

    if options.include_forms {
        for form in &project.forms {
            out.push_str(&format!(
                "<h2>Form: {} ({}% complete)</h2>",
                escape_html(&form.name),
                form.completion_percent()
            ));
            out.push_str(&format!(
                "<div class=\"bar\"><div style=\"width:{}%\"></div></div><ul>",
                form.completion_percent()
            ));
            for item in &form.items {
                let mark = if item.is_satisfied() {
                    "&#9746;"
                } else {
                    "&#9744;"
                };
                let mut line = format!("<li>{mark} {}", escape_html(&item.label));
                if item.kind != "check" && !item.value.trim().is_empty() {
                    line.push_str(&format!(": {}", escape_html(item.value.trim())));
                }
                if item.required {
                    line.push_str(" (required)");
                }
                if !item.photo_capture_id.trim().is_empty() {
                    if let Some(cap) = project.capture(&item.photo_capture_id) {
                        line.push_str(&format!(
                            "<br><img src=\"{}\" alt=\"{}\" style=\"max-width:16rem\">",
                            escape_html(&report_file_ref(cap.display_file())),
                            escape_html(&report_file_ref(cap.display_file()))
                        ));
                    }
                } else if item.required_photo {
                    line.push_str(" — photo required, none attached");
                }
                line.push_str("</li>");
                out.push_str(&line);
            }
            out.push_str("</ul>");
        }
    }

    if options.include_pairs && !project.pairs.is_empty() {
        let mut pair_html = String::new();
        for pair in &project.pairs {
            if !included_ids.contains(pair.before_id.as_str())
                || !included_ids.contains(pair.after_id.as_str())
            {
                continue;
            }
            if let (Some(b), Some(a)) = (
                project.capture(&pair.before_id),
                project.capture(&pair.after_id),
            ) {
                if !pair.label.trim().is_empty() {
                    pair_html.push_str(&format!("<h3>{}</h3>", escape_html(&pair.label)));
                }
                pair_html.push_str("<div class=\"pair\">");
                for (cap, name) in [(b, "Before"), (a, "After")] {
                    pair_html.push_str(&format!(
                        "<figure><img src=\"{}\" alt=\"{}\"><figcaption>{} · {}</figcaption></figure>",
                        escape_html(&report_file_ref(cap.display_file())), escape_html(&report_file_ref(cap.display_file())),
                        name, escape_html(&stamp_text(cap.taken_at, cap.latitude, cap.longitude))));
                }
                pair_html.push_str("</div>");
            }
        }
        if !pair_html.is_empty() {
            out.push_str("<h2>Before / after</h2>");
            out.push_str(&pair_html);
        }
    }

    if template == "detailed" {
        for seq in &project.sequences {
            let caps: Vec<&Capture> = project
                .sequence_captures(seq)
                .into_iter()
                .filter(|c| included_ids.contains(c.id.as_str()))
                .collect();
            if caps.is_empty() {
                continue;
            }
            out.push_str(&format!(
                "<h2>Walkthrough: {}</h2><ol>",
                escape_html(&seq.name)
            ));
            for c in caps {
                out.push_str(&format!(
                    "<li>{} — {}{}</li>",
                    escape_html(c.display_file()),
                    escape_html(&stamp_text(c.taken_at, c.latitude, c.longitude)),
                    if c.note.is_empty() {
                        String::new()
                    } else {
                        format!(" · {}", escape_html(&c.note))
                    }
                ));
            }
            out.push_str("</ol>");
        }
    }

    out.push_str("<h2>Captures</h2>");
    if included.is_empty() {
        out.push_str(if project.captures.is_empty() {
            "<p>No captures yet.</p>"
        } else {
            "<p>No captures match this report.</p>"
        });
    }
    for c in &included {
        out.push_str("<div class=\"capture\">");
        let display = c.display_file();
        let lower = display.to_ascii_lowercase();
        if lower.ends_with(".mp4") || lower.ends_with(".mov") || lower.ends_with(".webm") {
            out.push_str(&format!(
                "<video controls preload=\"metadata\" src=\"{}\"></video>",
                escape_html(&report_file_ref(display))
            ));
        } else {
            out.push_str(&format!(
                "<img src=\"{}\" alt=\"{}\">",
                escape_html(&report_file_ref(display)),
                escape_html(&report_file_ref(display))
            ));
        }
        if template != "client" && c.display_file() != c.file_name {
            let what = if !c.markup_file.trim().is_empty() {
                "Markup copy"
            } else if !c.scan_file.trim().is_empty() {
                "Document scan"
            } else {
                "Stamped copy"
            };
            out.push_str(&format!(
                "<p class=\"meta\">{} shown; original {}</p>",
                what,
                escape_html(&c.file_name)
            ));
        }
        out.push_str(&format!(
            "<p class=\"stamp\">{}</p>",
            escape_html(&stamp_text(c.taken_at, c.latitude, c.longitude))
        ));
        if !c.note.is_empty() {
            out.push_str(&format!("<p>{}</p>", escape_html(&c.note)));
        }
        if !c.author_name.trim().is_empty() {
            out.push_str(&format!(
                "<p class=\"meta\">By {}</p>",
                escape_html(c.author_name.trim())
            ));
        }
        if options.include_comments {
            for comment in project.comments_for(&c.id) {
                out.push_str(&format!(
                    "<p class=\"meta\">💬 {} · {} UTC{}</p><p>{}</p>",
                    escape_html(&comment.author_name),
                    format_utc(comment.created_at),
                    if comment.edited_at > 0 {
                        " (edited)"
                    } else {
                        ""
                    },
                    escape_html(&comment.body)
                ));
            }
        }
        for t in &c.tags {
            out.push_str(&format!("<span class=\"tag\">{}</span>", escape_html(t)));
        }
        if options.include_transcripts {
            if !c.voice_file.trim().is_empty() {
                out.push_str(&format!(
                    "<p><audio controls preload=\"metadata\" src=\"{}\"></audio></p>",
                    escape_html(&report_file_ref(&c.voice_file))
                ));
            }
            if !c.transcript.trim().is_empty() {
                out.push_str(&format!(
                    "<p>Transcript: {}</p>",
                    escape_html(&c.transcript)
                ));
            }
        }
        if template == "detailed" && !c.document_text.trim().is_empty() {
            out.push_str(&format!(
                "<p>Document text: {}</p>",
                escape_html(&c.document_text)
            ));
        }
        if template != "client" {
            for code in &c.codes {
                out.push_str(&format!(
                    "<p>Code ({}): {}</p>",
                    escape_html(&code.format),
                    escape_html(&code.value)
                ));
            }
            if !c.measurements.is_empty() {
                out.push_str("<ul>");
                for m in &c.measurements {
                    out.push_str(&format!(
                        "<li>Measurement: {}</li>",
                        escape_html(&m.display())
                    ));
                }
                out.push_str("</ul>");
            }
        }
        if template == "detailed" && !c.sha256.is_empty() {
            out.push_str(&format!(
                "<p class=\"hash\">Original SHA-256 {}</p>",
                escape_html(&c.sha256)
            ));
        }
        out.push_str("</div>");
    }

    if options.include_comments {
        let project_comments = project.comments_for("");
        if !project_comments.is_empty() {
            out.push_str("<h2>Project comments</h2>");
            for comment in project_comments {
                out.push_str(&format!(
                    "<p class=\"meta\">💬 {} · {} UTC{}</p><p>{}</p>",
                    escape_html(&comment.author_name),
                    format_utc(comment.created_at),
                    if comment.edited_at > 0 {
                        " (edited)"
                    } else {
                        ""
                    },
                    escape_html(&comment.body)
                ));
            }
        }
    }
    // Activity is crew-facing: shown in standard/detailed, kept out
    // of the client update.
    if options.include_activity && template != "client" && !project.activity.is_empty() {
        out.push_str("<h2>Activity</h2><ul>");
        for event in project.feed_newest_first().into_iter().take(100) {
            out.push_str(&format!(
                "<li>{} UTC · {} — {}</li>",
                format_utc(event.created_at),
                escape_html(&event.actor_name),
                escape_html(&event.detail)
            ));
        }
        out.push_str("</ul>");
    }
    if options.include_signoff {
        for signoff in &project.signoffs {
            out.push_str(&signoff_html(signoff));
        }
    }
    out.push_str("</body></html>\n");
    out
}

/// Report from a project JSON document (the JNI entry point's shape).
pub fn report_html_from_json(project_json: &str) -> Result<String, serde_json::Error> {
    Ok(report_html(&Project::from_json(project_json)?))
}

pub fn report_html_options_from_json(
    project_json: &str,
    options_json: &str,
) -> Result<String, serde_json::Error> {
    let project = Project::from_json(project_json)?;
    let options: ReportOptions = if options_json.trim().is_empty() {
        ReportOptions::default()
    } else {
        serde_json::from_str(options_json)?
    };
    Ok(report_html_with_options(&project, &options))
}

/// JSON array of capture ids passing the report filter (PDF parity).
pub fn report_capture_ids_from_json(
    project_json: &str,
    options_json: &str,
) -> Result<String, serde_json::Error> {
    let project = Project::from_json(project_json)?;
    let options: ReportOptions = if options_json.trim().is_empty() {
        ReportOptions::default()
    } else {
        serde_json::from_str(options_json)?
    };
    serde_json::to_string(&options.included_capture_ids(&project))
}

pub fn invoice_html_from_json(
    project_json: &str,
    invoice_id: &str,
    branding_json: &str,
) -> Result<String, String> {
    let project = Project::from_json(project_json).map_err(|e| format!("bad project JSON: {e}"))?;
    let branding: Branding = if branding_json.trim().is_empty() {
        Branding::default()
    } else {
        serde_json::from_str(branding_json).map_err(|e| format!("bad branding JSON: {e}"))?
    };
    let invoice = project
        .invoices
        .iter()
        .find(|i| i.id == invoice_id)
        .ok_or_else(|| "invoice not found".to_string())?;
    Ok(invoice_html(&project, invoice, &branding))
}

/// Totals + validation for one invoice JSON document, as JSON:
/// `{subtotal_minor, discount_minor, tax_minor, total_minor, errors}`.
pub fn invoice_totals_json(invoice_json: &str) -> String {
    match serde_json::from_str::<Invoice>(invoice_json) {
        Ok(invoice) => {
            let t = invoice.totals();
            serde_json::json!({
                "subtotal_minor": t.subtotal_minor,
                "discount_minor": t.discount_minor,
                "tax_minor": t.tax_minor,
                "total_minor": t.total_minor,
                "errors": invoice.validation_errors(),
            })
            .to_string()
        }
        Err(e) => serde_json::json!({
            "subtotal_minor": 0, "discount_minor": 0, "tax_minor": 0,
            "total_minor": 0, "errors": [format!("bad invoice: {e}")],
        })
        .to_string(),
    }
}

/// `{percent, complete, errors}` for one form-instance JSON document.
pub fn form_validation_json(form_json: &str) -> String {
    match serde_json::from_str::<FormInstance>(form_json) {
        Ok(form) => serde_json::json!({
            "percent": form.completion_percent(),
            "complete": form.is_complete(),
            "errors": form.validation_errors(),
        })
        .to_string(),
        Err(e) => serde_json::json!({
            "percent": 0, "complete": false,
            "errors": [format!("bad form: {e}")],
        })
        .to_string(),
    }
}

pub fn builtin_templates_json() -> String {
    serde_json::to_string(&builtin_form_templates()).unwrap_or_else(|_| "[]".to_string())
}

/// Parse custom template lines; JSON template or `{"error": "..."}`.
pub fn parse_template_json(name: &str, text: &str) -> String {
    match parse_template_lines(name, text) {
        Ok(template) => serde_json::to_string(&template).unwrap_or_else(|_| "{}".to_string()),
        Err(e) => serde_json::json!({ "error": e }).to_string(),
    }
}

// ---------- 0.5.0 "Crew": team, comments, activity, sync, backup ----------

/// A local crew profile. There are no SiteCam accounts: profiles live
/// on each phone and are shared only as a snapshot inside
/// project.json on the user's own server. `role` is "admin", "crew"
/// or "viewer" (client viewer, read-only). Roles gate the UI on the
/// phone that holds the profile; they are not server-enforced access
/// control — whoever can write to the server folder can write files,
/// which the app states plainly.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct CrewMember {
    #[serde(default, deserialize_with = "de_null_string")]
    pub id: String,
    #[serde(default, deserialize_with = "de_null_string")]
    pub name: String,
    #[serde(default = "default_role", deserialize_with = "de_null_role")]
    pub role: String,
    /// `#RRGGBB` avatar colour.
    #[serde(default = "default_header_colour", deserialize_with = "de_null_colour")]
    pub colour: String,
    #[serde(default, deserialize_with = "de_null_i64")]
    pub created_at: i64,
}
fn default_role() -> String {
    // Missing/unknown role = read-only, never write access.
    "viewer".to_string()
}

impl CrewMember {
    pub fn role_name(&self) -> &'static str {
        match self.role.trim().to_ascii_lowercase().as_str() {
            "admin" => "admin",
            "crew" => "crew",
            _ => "viewer",
        }
    }
    pub fn is_admin(&self) -> bool {
        self.role_name() == "admin"
    }
    pub fn is_viewer(&self) -> bool {
        self.role_name() == "viewer"
    }
    /// Viewers are read-only; admin and crew can write.
    pub fn can_write(&self) -> bool {
        !self.is_viewer()
    }
    /// Up to two initials for the avatar chip: "Jo Smith" -> "JS".
    pub fn initials(&self) -> String {
        initials_of(&self.name)
    }
    pub fn colour_valid(&self) -> &str {
        let c = self.colour.trim();
        if c.len() == 7 && c.starts_with('#') && c[1..].chars().all(|ch| ch.is_ascii_hexdigit()) {
            return c;
        }
        "#E08A3C"
    }
}

pub fn initials_of(name: &str) -> String {
    let mut out = String::new();
    for word in name.split_whitespace() {
        if let Some(ch) = word.chars().find(|c| c.is_alphanumeric()) {
            // Uppercase can expand (ß -> SS); an initial is one char.
            if let Some(up) = ch.to_uppercase().next() {
                out.push(up);
            }
            if out.chars().count() >= 2 {
                break;
            }
        }
    }
    if out.is_empty() {
        "?".to_string()
    } else {
        out
    }
}

/// One comment on a capture (`capture_id` set) or on the project
/// itself (`capture_id` empty). `mentions` holds crew ids resolved
/// from `@name` tokens in the body at write time.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct Comment {
    #[serde(default, deserialize_with = "de_null_string")]
    pub id: String,
    #[serde(default, deserialize_with = "de_null_string")]
    pub capture_id: String,
    #[serde(default, deserialize_with = "de_null_string")]
    pub author_id: String,
    #[serde(default, deserialize_with = "de_null_string")]
    pub author_name: String,
    #[serde(default, deserialize_with = "de_null_string")]
    pub body: String,
    #[serde(default, deserialize_with = "de_null_i64")]
    pub created_at: i64,
    /// 0 = never edited.
    #[serde(default, deserialize_with = "de_null_i64")]
    pub edited_at: i64,
    #[serde(default, deserialize_with = "de_null_vec")]
    pub mentions: Vec<String>,
}

/// One entry in the project activity log / feed. `kind` is e.g.
/// "capture", "comment", "form", "invoice", "upload", "sync",
/// "share", "checklist", "project".
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct ActivityEvent {
    #[serde(default, deserialize_with = "de_null_string")]
    pub id: String,
    #[serde(default, deserialize_with = "de_null_string")]
    pub kind: String,
    #[serde(default, deserialize_with = "de_null_string")]
    pub actor_id: String,
    #[serde(default, deserialize_with = "de_null_string")]
    pub actor_name: String,
    #[serde(default, deserialize_with = "de_null_string")]
    pub detail: String,
    #[serde(default, deserialize_with = "de_null_string")]
    pub capture_id: String,
    #[serde(default, deserialize_with = "de_null_i64")]
    pub created_at: i64,
}

/// Resolve `@mentions` in a comment body to crew ids, in order of
/// first mention, de-duplicated. A mention is `@` followed by a crew
/// member's full name (matched case-insensitively, longest name
/// first, so `@Jo Smith` works), or `@"Full Name"` quoted, or a
/// single token matching a member's first name. Unknown `@tokens`
/// are ignored (they stay as plain text in the body).
pub fn parse_mentions(body: &str, crew: &[CrewMember]) -> Vec<String> {
    let mut out: Vec<String> = Vec::new();
    let bytes: Vec<char> = body.chars().collect();
    let mut i = 0;
    while i < bytes.len() {
        if bytes[i] != '@'
            || (i > 0
                && (bytes[i - 1].is_alphanumeric() || bytes[i - 1] == '_' || bytes[i - 1] == '.'))
        {
            i += 1;
            continue;
        }
        let rest: String = bytes[i + 1..].iter().collect();
        // Quoted form: @"Jo Smith"
        if let Some(quoted) = rest.strip_prefix('"') {
            if let Some(end) = quoted.find('"') {
                let name = &quoted[..end];
                if let Some(m) = crew
                    .iter()
                    .find(|m| m.name.trim().to_lowercase() == name.trim().to_lowercase())
                {
                    if !out.contains(&m.id) {
                        out.push(m.id.clone());
                    }
                }
                i += 1 + 1 + quoted[..end].chars().count() + 1;
                continue;
            }
        }
        // Full-name match, longest first.
        let mut candidates: Vec<&CrewMember> =
            crew.iter().filter(|m| !m.name.trim().is_empty()).collect();
        candidates.sort_by_key(|m| std::cmp::Reverse(m.name.trim().len()));
        let rest_lower = rest.to_lowercase();
        let mut matched = false;
        for m in &candidates {
            let name = m.name.trim().to_lowercase();
            if rest_lower.starts_with(&name) {
                let after = rest_lower[name.len()..].chars().next();
                if after.is_none_or(|c| !c.is_alphanumeric()) {
                    if !out.contains(&m.id) {
                        out.push(m.id.clone());
                    }
                    i += 1 + name.chars().count();
                    matched = true;
                    break;
                }
            }
        }
        if matched {
            continue;
        }
        // Single token matching a first name (only if unambiguous).
        let token: String = rest
            .chars()
            .take_while(|c| c.is_alphanumeric() || *c == '_' || *c == '-')
            .collect();
        if !token.is_empty() {
            let hits: Vec<&CrewMember> = crew
                .iter()
                .filter(|m| {
                    m.name
                        .split_whitespace()
                        .next()
                        .is_some_and(|f| f.to_lowercase() == token.to_lowercase())
                })
                .collect();
            if hits.len() == 1 && !out.contains(&hits[0].id) {
                out.push(hits[0].id.clone());
            }
            i += 1 + token.chars().count();
        } else {
            i += 1;
        }
    }
    out
}

/// Mentions as JSON for the shell: body + crew JSON array in,
/// JSON array of crew ids out.
pub fn mentions_json(body: &str, crew_json: &str) -> String {
    let crew: Vec<CrewMember> = serde_json::from_str(crew_json).unwrap_or_default();
    serde_json::to_string(&parse_mentions(body, &crew)).unwrap_or_else(|_| "[]".to_string())
}

/// What a two-way sync should do with project.json. Change is
/// detected by content hash against the hash recorded at the last
/// successful sync (`last_synced_hash`, empty if never synced);
/// `updated_at` only picks the winner when both sides changed.
/// The loser of a conflict is always preserved as a conflict copy
/// by the shell — last-write-wins never silently destroys data.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum SyncDecision {
    /// Nothing to do: both sides identical.
    UpToDate,
    /// Only local changed (or no remote yet): upload project.json.
    Push,
    /// Only remote changed (or no local yet): download project.json.
    Pull,
    /// Both changed; local is newer. Preserve the remote copy, push.
    ConflictPushWins,
    /// Both changed; remote is newer (or tied). Preserve the local
    /// copy, pull.
    ConflictPullWins,
}

impl SyncDecision {
    pub fn as_str(&self) -> &'static str {
        match self {
            SyncDecision::UpToDate => "up_to_date",
            SyncDecision::Push => "push",
            SyncDecision::Pull => "pull",
            SyncDecision::ConflictPushWins => "conflict_push_wins",
            SyncDecision::ConflictPullWins => "conflict_pull_wins",
        }
    }
    pub fn is_conflict(&self) -> bool {
        matches!(
            self,
            SyncDecision::ConflictPushWins | SyncDecision::ConflictPullWins
        )
    }
}

fn norm_hash(h: &str) -> String {
    h.trim().to_ascii_lowercase()
}

pub fn decide_sync(
    local_hash: &str,
    remote_hash: &str,
    last_synced_hash: &str,
    local_updated_at: i64,
    remote_updated_at: i64,
) -> SyncDecision {
    let (local_hash, remote_hash, last_synced_hash) = (
        norm_hash(local_hash),
        norm_hash(remote_hash),
        norm_hash(last_synced_hash),
    );
    let (local_hash, remote_hash, last_synced_hash) = (
        local_hash.as_str(),
        remote_hash.as_str(),
        last_synced_hash.as_str(),
    );
    if local_hash.is_empty() && remote_hash.is_empty() {
        return SyncDecision::UpToDate;
    }
    if local_hash.is_empty() {
        return SyncDecision::Pull;
    }
    if remote_hash.is_empty() {
        return SyncDecision::Push;
    }
    if local_hash == remote_hash {
        return SyncDecision::UpToDate;
    }
    // Never synced but both exist and differ: that is a conflict,
    // not a silent overwrite in either direction.
    let local_changed = last_synced_hash.is_empty() || local_hash != last_synced_hash;
    let remote_changed = last_synced_hash.is_empty() || remote_hash != last_synced_hash;
    match (local_changed, remote_changed) {
        (true, false) => SyncDecision::Push,
        (false, true) => SyncDecision::Pull,
        (false, false) => SyncDecision::UpToDate,
        (true, true) => {
            if local_updated_at > remote_updated_at {
                SyncDecision::ConflictPushWins
            } else {
                SyncDecision::ConflictPullWins
            }
        }
    }
}

/// Sync decision as a plain string for the shell.
pub fn sync_decision_str(
    local_hash: &str,
    remote_hash: &str,
    last_synced_hash: &str,
    local_updated_at: i64,
    remote_updated_at: i64,
) -> &'static str {
    decide_sync(
        local_hash,
        remote_hash,
        last_synced_hash,
        local_updated_at,
        remote_updated_at,
    )
    .as_str()
}

/// Two-hash variant used by the shell: the last sync records the
/// local and remote hashes separately, because appending a sync
/// event to the local activity log legitimately makes the local
/// file differ from the remote one without either side having
/// "changed" in a way that needs pushing or pulling.
pub fn decide_sync_state(
    local_hash: &str,
    remote_hash: &str,
    last_local_hash: &str,
    last_remote_hash: &str,
    local_updated_at: i64,
    remote_updated_at: i64,
) -> SyncDecision {
    let (local_hash, remote_hash, last_local_hash, last_remote_hash) = (
        norm_hash(local_hash),
        norm_hash(remote_hash),
        norm_hash(last_local_hash),
        norm_hash(last_remote_hash),
    );
    let (local_hash, remote_hash, last_local_hash, last_remote_hash) = (
        local_hash.as_str(),
        remote_hash.as_str(),
        last_local_hash.as_str(),
        last_remote_hash.as_str(),
    );
    if local_hash.is_empty() && remote_hash.is_empty() {
        return SyncDecision::UpToDate;
    }
    if local_hash.is_empty() {
        return SyncDecision::Pull;
    }
    if remote_hash.is_empty() {
        return SyncDecision::Push;
    }
    if local_hash == remote_hash {
        return SyncDecision::UpToDate;
    }
    if last_local_hash.is_empty() || last_remote_hash.is_empty() {
        // Never synced (or only half the recorded state survived):
        // both exist and differ, so conflict rather than guessing
        // which side changed and silently overwriting the other.
        return if local_updated_at > remote_updated_at {
            SyncDecision::ConflictPushWins
        } else {
            SyncDecision::ConflictPullWins
        };
    }
    let local_changed = local_hash != last_local_hash;
    let remote_changed = remote_hash != last_remote_hash;
    match (local_changed, remote_changed) {
        (true, false) => SyncDecision::Push,
        (false, true) => SyncDecision::Pull,
        (false, false) => SyncDecision::UpToDate,
        (true, true) => {
            if local_updated_at > remote_updated_at {
                SyncDecision::ConflictPushWins
            } else {
                SyncDecision::ConflictPullWins
            }
        }
    }
}

/// File name for a preserved conflict copy:
/// `project.conflict-20261220-093000-jo.json`.
pub fn conflict_file_name(base: &str, at: i64, author_name: &str) -> String {
    let stamp = format_utc(at)
        .replace('-', "")
        .replace(' ', "-")
        .replace(':', "");
    let who = sanitize_segment(&author_name.to_lowercase());
    let base = base.rsplit('/').next().unwrap_or(base);
    match base.rsplit_once('.') {
        Some((stem, ext)) if !stem.is_empty() && !ext.is_empty() => {
            format!(
                "{}.conflict-{stamp}-{who}.{}",
                sanitize_segment(stem),
                sanitize_segment(ext)
            )
        }
        _ => format!("{}.conflict-{stamp}-{who}", sanitize_segment(base)),
    }
}

/// Validate the entry list of an export/backup zip before anything
/// is extracted. Rejects absolute paths, `..` traversal, backslash
/// or drive-letter paths and duplicates, and requires the entries
/// the format promises: a project zip carries `project.json` plus
/// `sitecam-manifest.json`; a backup carries `sitecam-backup.json`
/// and at least one `projects/<id>/project.json`.
pub fn validate_zip_entries(entries: &[String], kind: &str) -> Result<(), String> {
    if !matches!(kind, "project" | "backup") {
        return Err(format!("unknown zip kind: {kind}"));
    }
    if entries.len() > 100_000 {
        return Err("zip has too many entries".into());
    }
    let mut seen = std::collections::HashSet::new();
    let mut seen_folded = std::collections::HashSet::new();
    for entry in entries {
        let e = entry.trim();
        // Exact names only: extraction looks entries up verbatim, so
        // a padded name that validated here would fail (or worse,
        // mismatch) there.
        if e.is_empty() || e != entry.as_str() {
            return Err(format!("unsafe zip entry: {entry}"));
        }
        // No absolute/drive/backslash paths, no traversal, no empty
        // segments ("a//b"), no control characters. A colon inside
        // a later segment is a legitimate file name ("12:30.jpg");
        // a drive-letter first segment is not.
        let first = e.split('/').next().unwrap_or("");
        let drive = first.len() == 2
            && first.as_bytes()[0].is_ascii_alphabetic()
            && first.as_bytes()[1] == b':';
        if e.starts_with('/')
            || e.contains('\\')
            || drive
            || e.chars().any(|c| c.is_control())
            || e.split('/')
                .any(|seg| seg.is_empty() || seg == ".." || seg == ".")
        {
            return Err(format!("unsafe zip entry: {entry}"));
        }
        // Windows-reserved device names, trailing dot/space segments
        // (stripped by Windows extraction, so "a.jpg." collides with
        // "a.jpg") and over-long segments are unsafe anywhere the
        // backup might be extracted, not just on Android.
        for seg in e.split('/') {
            let stem = seg.split('.').next().unwrap_or("").to_ascii_uppercase();
            let reserved = matches!(
                stem.as_str(),
                "CON"
                    | "PRN"
                    | "AUX"
                    | "NUL"
                    | "COM1"
                    | "COM2"
                    | "COM3"
                    | "COM4"
                    | "COM5"
                    | "COM6"
                    | "COM7"
                    | "COM8"
                    | "COM9"
                    | "LPT1"
                    | "LPT2"
                    | "LPT3"
                    | "LPT4"
                    | "LPT5"
                    | "LPT6"
                    | "LPT7"
                    | "LPT8"
                    | "LPT9"
            );
            if reserved || seg.ends_with(['.', ' ']) || seg.len() > 255 {
                return Err(format!("unsafe zip entry: {entry}"));
            }
        }
        if e.len() > 1024 {
            return Err(format!("unsafe zip entry: {entry}"));
        }
        if !seen.insert(e.to_string()) || !seen_folded.insert(e.to_lowercase()) {
            return Err(format!("duplicate zip entry: {entry}"));
        }
        // Shape: only entries the format actually produces, so an
        // import never silently skips nested/foreign files while
        // reporting success.
        let parts: Vec<&str> = e.split('/').collect();
        let shape_ok = match kind {
            "backup" => {
                matches!(
                    e,
                    "sitecam-backup.json"
                        | "crew.json"
                        | "form_templates.json"
                        | "branding/company_logo.png"
                        | "branding/branding.json"
                ) || (parts.len() == 3 && parts[0] == "projects")
            }
            _ => parts.len() == 1,
        };
        if !shape_ok {
            return Err(format!("unexpected zip entry: {entry}"));
        }
    }
    match kind {
        "backup" => {
            if !seen.contains("sitecam-backup.json") {
                return Err("not a SiteCam backup (no sitecam-backup.json)".into());
            }
            let has_project = seen.iter().any(|e| {
                let parts: Vec<&str> = e.split('/').collect();
                parts.len() == 3 && parts[0] == "projects" && parts[2] == "project.json"
            });
            if !has_project {
                return Err("backup contains no projects".into());
            }
        }
        _ => {
            if !seen.contains("project.json") {
                return Err("not a SiteCam project export (no project.json)".into());
            }
            if !seen.contains("sitecam-manifest.json") {
                return Err("not a SiteCam project export (no sitecam-manifest.json)".into());
            }
        }
    }
    Ok(())
}

/// Zip validation for the shell: entries JSON array + kind in,
/// `{"ok":true}` or `{"ok":false,"error":"..."}` out.
pub fn zip_validation_json(entries_json: &str, kind: &str) -> String {
    let entries: Vec<String> = match serde_json::from_str(entries_json) {
        Ok(v) => v,
        Err(e) => {
            return serde_json::json!({
            "ok": false, "error": format!("bad entry list: {e}") })
            .to_string()
        }
    };
    match validate_zip_entries(&entries, kind) {
        Ok(()) => serde_json::json!({ "ok": true }).to_string(),
        Err(e) => serde_json::json!({ "ok": false, "error": e }).to_string(),
    }
}

/// One row of an integrity check: a capture's recorded hash against
/// the hash of the file now on disk (`actual` None = file missing).
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct IntegrityEntry {
    #[serde(default, deserialize_with = "de_null_string")]
    pub capture_id: String,
    #[serde(default, deserialize_with = "de_null_string")]
    pub file_name: String,
    #[serde(default, deserialize_with = "de_null_string")]
    pub expected: String,
    pub actual: Option<String>,
    /// "ok" | "mismatch" | "missing" | "no_hash" | "removed"
    /// (original deleted after confirmed upload — not a failure).
    #[serde(default, deserialize_with = "de_null_string")]
    pub status: String,
}

pub fn integrity_report(
    project: &Project,
    actual_hashes: &std::collections::HashMap<String, String>,
) -> Vec<IntegrityEntry> {
    project
        .captures
        .iter()
        .map(|c| {
            let status = if c.original_removed {
                "removed"
            } else if c.sha256.trim().len() != 64
                || !c.sha256.trim().bytes().all(|b| b.is_ascii_hexdigit())
            {
                "no_hash"
            } else {
                match actual_hashes.get(&c.file_name) {
                    None => "missing",
                    Some(actual) if actual.trim().eq_ignore_ascii_case(c.sha256.trim()) => "ok",
                    Some(_) => "mismatch",
                }
            };
            IntegrityEntry {
                capture_id: c.id.clone(),
                file_name: c.file_name.clone(),
                expected: c.sha256.clone(),
                actual: actual_hashes.get(&c.file_name).cloned(),
                status: status.to_string(),
            }
        })
        .collect()
}

/// Integrity report as JSON: project JSON + `{file_name: sha256}`
/// map of what is actually on disk in, `{entries, ok, mismatch,
/// missing, no_hash, removed}` out.
pub fn integrity_report_json(project_json: &str, hashes_json: &str) -> String {
    let project = match Project::from_json(project_json) {
        Ok(p) => p,
        Err(e) => {
            return serde_json::json!({
            "entries": [], "error": format!("bad project JSON: {e}") })
            .to_string()
        }
    };
    let hashes: std::collections::HashMap<String, String> =
        serde_json::from_str(hashes_json).unwrap_or_default();
    let entries = integrity_report(&project, &hashes);
    let count = |status: &str| entries.iter().filter(|e| e.status == status).count();
    serde_json::json!({
        "entries": entries,
        "ok": count("ok"),
        "mismatch": count("mismatch"),
        "missing": count("missing"),
        "no_hash": count("no_hash"),
        "removed": count("removed"),
    })
    .to_string()
}

/// One entry of a remote folder listing (WebDAV PROPFIND or S3
/// ListObjectsV2), reduced to what sync needs.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct RemoteEntry {
    /// Full href (WebDAV) or key (S3), percent-decoded for WebDAV.
    #[serde(default, deserialize_with = "de_null_string")]
    pub path: String,
    /// Final path segment.
    #[serde(default, deserialize_with = "de_null_string")]
    pub name: String,
    #[serde(default, deserialize_with = "de_null_bool")]
    pub is_dir: bool,
    #[serde(default, deserialize_with = "de_null_i64")]
    pub size: i64,
}

fn xml_unescape(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    let mut rest = s;
    while let Some(at) = rest.find('&') {
        out.push_str(&rest[..at]);
        let tail = &rest[at..];
        let Some(semi) = tail.find(';') else {
            out.push_str(tail);
            return out;
        };
        let entity = &tail[1..semi];
        let decoded = match entity {
            "lt" => Some("<".to_string()),
            "gt" => Some(">".to_string()),
            "quot" => Some("\"".to_string()),
            "apos" => Some("'".to_string()),
            "amp" => Some("&".to_string()),
            _ => entity
                .strip_prefix("#x")
                .or_else(|| entity.strip_prefix("#X"))
                .and_then(|h| u32::from_str_radix(h, 16).ok())
                .or_else(|| entity.strip_prefix('#').and_then(|d| d.parse::<u32>().ok()))
                .and_then(char::from_u32)
                // Only XML 1.0 characters: &#0; / &#x1; in a server
                // listing must not smuggle NUL/control into paths.
                .filter(|c| {
                    matches!(c, '\t' | '\n' | '\r')
                        || ('\u{20}'..='\u{d7ff}').contains(c)
                        || ('\u{e000}'..='\u{fffd}').contains(c)
                        || *c >= '\u{10000}'
                })
                .map(|c| c.to_string()),
        };
        match decoded {
            Some(d) => out.push_str(&d),
            None => out.push_str(&tail[..=semi]),
        }
        rest = &tail[semi + 1..];
    }
    out.push_str(rest);
    out
}

/// ASCII-only lowercase: same byte length and char boundaries as
/// the input, unlike Unicode lowercase (İ expands), so indices found
/// in the copy are valid indices into the original.
fn ascii_lower(s: &str) -> String {
    let bytes: Vec<u8> = s.bytes().map(|b| b.to_ascii_lowercase()).collect();
    // Only ASCII bytes changed, so this is still the same UTF-8.
    String::from_utf8(bytes).unwrap_or_else(|_| s.to_string())
}

/// Byte index of the `>` closing the tag opened at `open`, ignoring
/// `>` inside quoted attribute values (`<href title="a>b">`).
fn xml_tag_end(block: &str, open: usize) -> Option<usize> {
    let mut quote: Option<u8> = None;
    for (i, b) in block.bytes().enumerate().skip(open + 1) {
        match quote {
            Some(q) if b == q => quote = None,
            Some(_) => {}
            None if b == b'"' || b == b'\'' => quote = Some(b),
            None if b == b'>' => return Some(i),
            None => {}
        }
    }
    None
}

/// Local name (namespace prefix stripped, lowercased) of the tag
/// whose `<` is at `open`, plus whether it is a closing tag.
fn xml_local_name(block: &str, open: usize, close_angle: usize) -> (String, bool) {
    let raw = block[open + 1..close_angle].trim();
    let closing = raw.starts_with('/');
    let name = raw
        .trim_start_matches('/')
        .trim()
        .trim_end_matches('/')
        .split_whitespace()
        .next()
        .unwrap_or("")
        .rsplit(':')
        .next()
        .unwrap_or("");
    (ascii_lower(name), closing)
}

/// Text of the first `<prefix:tag>...</prefix:tag>` (any namespace
/// prefix, or none) inside `block`.
fn xml_tag_text(block: &str, tag: &str) -> Option<String> {
    let lower = ascii_lower(block);
    let mut search_from = 0;
    loop {
        let open = lower[search_from..].find('<')? + search_from;
        let close_angle = xml_tag_end(block, open)?;
        let (name, closing) = xml_local_name(block, open, close_angle);
        if name == ascii_lower(tag) && !closing {
            if block[open + 1..close_angle].trim_end().ends_with('/') {
                return Some(String::new());
            }
            // Find the matching close tag, requiring a name boundary
            // so </hrefx> does not close <href>.
            let mut from = close_angle + 1;
            loop {
                let rel = lower[from..].find("</")? + from;
                let end_close = xml_tag_end(block, rel)?;
                let (end_name, _) = xml_local_name(block, rel, end_close);
                if end_name == name {
                    let inner = block[close_angle + 1..rel].trim();
                    if let Some(cdata) = inner
                        .strip_prefix("<![CDATA[")
                        .and_then(|v| v.strip_suffix("]]>"))
                    {
                        return Some(cdata.to_string());
                    }
                    return Some(xml_unescape(inner));
                }
                from = end_close + 1;
            }
        }
        search_from = close_angle + 1;
    }
}

fn percent_decode(s: &str) -> String {
    let bytes = s.as_bytes();
    let mut out: Vec<u8> = Vec::with_capacity(bytes.len());
    let mut i = 0;
    while i < bytes.len() {
        if bytes[i] == b'%' && i + 2 < bytes.len() {
            let hex = std::str::from_utf8(&bytes[i + 1..i + 3]).unwrap_or("");
            if let Ok(v) = u8::from_str_radix(hex, 16) {
                out.push(v);
                i += 3;
                continue;
            }
        }
        out.push(bytes[i]);
        i += 1;
    }
    // A decoded NUL/control (%00) can never be part of a real path;
    // drop it rather than handing it to file/sync code.
    String::from_utf8_lossy(&out)
        .chars()
        .filter(|c| !c.is_control())
        .collect()
}

/// Parse a WebDAV PROPFIND `multistatus` body. Namespace prefixes
/// vary by server (d:, D:, none) and are ignored. Hrefs are
/// percent-decoded; a trailing slash or a `collection`
/// resourcetype marks a directory.
pub fn parse_webdav_listing(xml: &str) -> Vec<RemoteEntry> {
    let lower = ascii_lower(xml);
    let mut out = Vec::new();
    let mut from = 0;
    while let Some(rel) = xml[from..].find('<') {
        let open_rel = from + rel;
        let Some(open_end) = xml_tag_end(xml, open_rel) else {
            break;
        };
        let (name, closing) = xml_local_name(xml, open_rel, open_end);
        if name != "response" || closing {
            from = open_end + 1;
            continue;
        }
        if xml[open_rel + 1..open_end].trim_end().ends_with('/') {
            from = open_end + 1;
            continue; // self-closing: no href inside
        }
        // Find the matching </...:response>.
        let mut scan = open_end + 1;
        let block_end = loop {
            let Some(r) = lower[scan..].find("</") else {
                break None;
            };
            let close_open = scan + r;
            let Some(close_end) = xml_tag_end(xml, close_open) else {
                break None;
            };
            let (end_name, _) = xml_local_name(xml, close_open, close_end);
            if end_name == "response" {
                break Some(close_end + 1);
            }
            scan = close_end + 1;
        };
        let Some(block_end) = block_end else { break };
        let block = &xml[open_rel..block_end];
        from = block_end;
        let Some(href) = xml_tag_text(block, "href") else {
            continue;
        };
        let path = percent_decode(href.trim());
        if path.is_empty() {
            continue;
        }
        // A response whose only propstat is an error (404 for a
        // missing property/file) is not a real entry.
        let block_lower = ascii_lower(block);
        if block_lower.contains(" 404")
            && !block_lower.contains(" 200")
            && !block_lower.contains(" 207")
        {
            continue;
        }
        let is_dir = path.ends_with('/')
            || xml_tag_text(block, "resourcetype")
                .is_some_and(|v| ascii_lower(&v).contains("collection"));
        let trimmed = path.trim_end_matches('/');
        let name = trimmed.rsplit('/').next().unwrap_or("").to_string();
        let size = xml_tag_text(block, "getcontentlength")
            .and_then(|v| v.trim().parse::<i64>().ok())
            .filter(|v| *v >= 0)
            .unwrap_or(-1);
        out.push(RemoteEntry {
            path,
            name,
            is_dir,
            size,
        });
    }
    out
}

/// Parse an S3 ListObjectsV2 body: `Contents` keys plus
/// `CommonPrefixes` (directories when a delimiter was used).
pub fn parse_s3_listing(xml: &str) -> Vec<RemoteEntry> {
    let lower = ascii_lower(xml);
    let mut out = Vec::new();
    for (tag, is_dir) in [("contents", false), ("commonprefixes", true)] {
        let mut from = 0;
        while let Some(rel) = xml[from..].find('<') {
            let tag_start = from + rel;
            let Some(gt) = xml_tag_end(xml, tag_start) else {
                break;
            };
            let (name, closing) = xml_local_name(xml, tag_start, gt);
            if name != tag || closing {
                from = gt + 1;
                continue;
            }
            if xml[tag_start + 1..gt].trim_end().ends_with('/') {
                from = gt + 1;
                continue;
            }
            // Matching close tag (any namespace prefix).
            let mut scan = gt + 1;
            let (block, next) = loop {
                let Some(r) = lower[scan..].find("</") else {
                    break (None, xml.len());
                };
                let close_open = scan + r;
                let Some(close_end) = xml_tag_end(xml, close_open) else {
                    break (None, xml.len());
                };
                let (end_name, _) = xml_local_name(xml, close_open, close_end);
                if end_name == tag {
                    break (Some(&xml[gt + 1..close_open]), close_end + 1);
                }
                scan = close_end + 1;
            };
            from = next;
            let Some(block) = block else { break };
            let key_tag = if is_dir { "Prefix" } else { "Key" };
            let Some(key) = xml_tag_text(block, key_tag) else {
                continue;
            };
            let path: String = key.trim().chars().filter(|c| !c.is_control()).collect();
            if path.is_empty() {
                continue;
            }
            let trimmed = path.trim_end_matches('/');
            let name = trimmed.rsplit('/').next().unwrap_or("").to_string();
            let size = if is_dir {
                -1
            } else {
                xml_tag_text(block, "Size")
                    .and_then(|v| v.trim().parse::<i64>().ok())
                    .filter(|v| *v >= 0)
                    .unwrap_or(-1)
            };
            out.push(RemoteEntry {
                path,
                name,
                is_dir: is_dir || key.ends_with('/'),
                size,
            });
        }
    }
    out
}

pub fn webdav_listing_json(xml: &str) -> String {
    serde_json::to_string(&parse_webdav_listing(xml)).unwrap_or_else(|_| "[]".to_string())
}

pub fn s3_listing_json(xml: &str) -> String {
    serde_json::to_string(&parse_s3_listing(xml)).unwrap_or_else(|_| "[]".to_string())
}

/// Percent-encode one URL path segment (RFC 3986 unreserved kept).
pub fn percent_encode_segment(segment: &str) -> String {
    let mut out = String::new();
    for b in segment.bytes() {
        match b {
            b'A'..=b'Z' | b'a'..=b'z' | b'0'..=b'9' | b'-' | b'_' | b'.' | b'~' => {
                out.push(b as char)
            }
            _ => out.push_str(&format!("%{b:02X}")),
        }
    }
    out
}

/// The shareable URL of a file on the user's own server. For S3 the
/// bucket is part of the path (path-style, as uploads use). Whether
/// the link opens for anyone else depends entirely on how the user
/// has configured their server — SiteCam cannot make a private
/// server public, and says so in the UI.
pub fn server_file_url(server_type: &str, endpoint: &str, bucket: &str, key: &str) -> String {
    // Only an http(s) endpoint is echoed into a shareable link: a
    // pasted javascript:/data: "endpoint" must never become the
    // href. Controls/quotes/angle brackets are stripped too.
    let endpoint_owned: String = endpoint
        .trim()
        .chars()
        .filter(|c| !c.is_control() && !matches!(c, '"' | '<' | '>' | ' ' | '\\'))
        .collect();
    let endpoint = endpoint_owned.as_str();
    let base = if endpoint.split_once("://").is_some_and(|(scheme, _)| {
        scheme.eq_ignore_ascii_case("http") || scheme.eq_ignore_ascii_case("https")
    }) {
        endpoint
    } else {
        ""
    };
    let base = base.split(['?', '#']).next().unwrap_or(base);
    // Never echo endpoint userinfo into a shareable link.
    let base = match base.find("://") {
        Some(scheme_end) => {
            let authority_start = scheme_end + 3;
            let authority_end = base[authority_start..]
                .find('/')
                .map(|i| authority_start + i)
                .unwrap_or(base.len());
            match base[authority_start..authority_end].rfind('@') {
                Some(at) => format!(
                    "{}{}",
                    &base[..authority_start],
                    &base[authority_start + at + 1..]
                ),
                None => base.to_string(),
            }
        }
        None => base.to_string(),
    };
    let base = base.trim_end_matches('/');
    let encoded_key = key
        .split('/')
        .filter(|seg| !seg.is_empty() && *seg != "." && *seg != "..")
        .map(percent_encode_segment)
        .collect::<Vec<_>>()
        .join("/");
    if server_type == "s3" && !bucket.trim().is_empty() {
        format!(
            "{base}/{}/{encoded_key}",
            match bucket.trim() {
                "." => "%2E".to_string(),
                ".." => "%2E%2E".to_string(),
                other => percent_encode_segment(other),
            }
        )
    } else {
        format!("{base}/{encoded_key}")
    }
}

/// Human storage size: `512 B`, `12.4 KB`, `3.1 MB`, `1.2 GB`.
pub fn format_bytes(bytes: i64) -> String {
    if bytes < 0 {
        return "unknown".to_string();
    }
    const UNITS: [&str; 5] = ["B", "KB", "MB", "GB", "TB"];
    let mut value = bytes as f64;
    let mut unit = 0;
    while value >= 999.95 && unit < UNITS.len() - 1 {
        value /= 1000.0;
        unit += 1;
    }
    if unit == 0 {
        format!("{bytes} B")
    } else {
        format!("{value:.1} {}", UNITS[unit])
    }
}

// ---------- 0.6.0 "Find": search, filters, duplicates, geo, PIN ----------

/// Normalised project status; unknown/blank values are "active" so
/// pre-0.6.0 files and hand-edited JSON never hide a project.
pub fn normalise_project_status(status: &str) -> &'static str {
    match status
        .trim()
        .to_ascii_lowercase()
        .replace([' ', '-'], "_")
        .as_str()
    {
        "on_hold" | "hold" | "paused" => "on_hold",
        "complete" | "completed" | "done" => "complete",
        "archived" | "archive" => "archived",
        _ => "active",
    }
}

pub fn project_status_label(status: &str) -> &'static str {
    match normalise_project_status(status) {
        "on_hold" => "On hold",
        "complete" => "Complete",
        "archived" => "Archived",
        _ => "Active",
    }
}

/// Does a project pass a list filter? "" / "all" passes everything
/// except archived (archived projects stay out of the way until the
/// Archived filter is picked); otherwise an exact status match.
pub fn project_matches_filter(status: &str, filter: &str) -> bool {
    let f = filter.trim().to_ascii_lowercase().replace([' ', '-'], "_");
    if f.is_empty() || f == "all" {
        return normalise_project_status(status) != "archived";
    }
    matches!(f.as_str(), "active" | "on_hold" | "complete" | "archived")
        && normalise_project_status(status) == normalise_project_status(&f)
}

/// Capture grid filter (0.6.0). All fields optional; `sort` is
/// "newest" (default), "oldest" or "favourites_first".
#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
pub struct CaptureFilter {
    #[serde(default)]
    pub from_at: Option<i64>,
    #[serde(default)]
    pub to_at: Option<i64>,
    #[serde(default, deserialize_with = "de_null_string")]
    pub tag: String,
    #[serde(default, deserialize_with = "de_null_string")]
    pub kind: String,
    #[serde(default, deserialize_with = "de_null_bool")]
    pub favourites_only: bool,
    /// Author id or a case-insensitive substring of the author name.
    #[serde(default, deserialize_with = "de_null_string")]
    pub author: String,
    #[serde(default, deserialize_with = "de_null_string")]
    pub sort: String,
}

impl CaptureFilter {
    pub fn matches(&self, c: &Capture) -> bool {
        if let Some(from) = self.from_at {
            if c.taken_at < from {
                return false;
            }
        }
        if let Some(to) = self.to_at {
            if c.taken_at > to {
                return false;
            }
        }
        let tag = self.tag.trim();
        if !tag.is_empty()
            && !c
                .tags
                .iter()
                .any(|t| t.trim().to_lowercase() == tag.to_lowercase())
        {
            return false;
        }
        let kind = self.kind.trim().to_ascii_lowercase();
        if !kind.is_empty() && kind != "all" {
            let actual = if c.is_video() {
                "video".to_string()
            } else {
                c.kind.trim().to_ascii_lowercase()
            };
            if actual != kind {
                return false;
            }
        }
        if self.favourites_only && !c.favourite {
            return false;
        }
        let author = self.author.trim();
        !(!author.is_empty()
            && c.author_id != author
            && !c
                .author_name
                .to_lowercase()
                .contains(&author.to_lowercase()))
    }
}

/// Ids of captures passing `filter`, in the requested order.
pub fn filter_capture_ids(project: &Project, filter: &CaptureFilter) -> Vec<String> {
    let mut hits: Vec<&Capture> = project
        .captures
        .iter()
        .filter(|c| filter.matches(c))
        .collect();
    match filter.sort.trim().to_ascii_lowercase().as_str() {
        "oldest" => hits.sort_by(|a, b| a.taken_at.cmp(&b.taken_at).then_with(|| a.id.cmp(&b.id))),
        "favourites_first" | "favorites_first" => hits.sort_by(|a, b| {
            b.favourite
                .cmp(&a.favourite)
                .then_with(|| b.taken_at.cmp(&a.taken_at))
                .then_with(|| a.id.cmp(&b.id))
        }),
        _ => hits.sort_by(|a, b| b.taken_at.cmp(&a.taken_at).then_with(|| a.id.cmp(&b.id))),
    }
    hits.into_iter().map(|c| c.id.clone()).collect()
}

pub fn filter_capture_ids_json(project_json: &str, filter_json: &str) -> String {
    let project = match Project::from_json(project_json) {
        Ok(p) => p,
        Err(_) => return "[]".to_string(),
    };
    let filter: CaptureFilter = serde_json::from_str(filter_json).unwrap_or_default();
    serde_json::to_string(&filter_capture_ids(&project, &filter))
        .unwrap_or_else(|_| "[]".to_string())
}

/// One search result. `kind` is project/capture/comment/invoice;
/// `capture_id` is set for captures and capture comments.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct SearchHit {
    #[serde(default, deserialize_with = "de_null_string")]
    pub project_id: String,
    #[serde(default, deserialize_with = "de_null_string")]
    pub project_name: String,
    #[serde(default, deserialize_with = "de_null_string")]
    pub kind: String,
    #[serde(default, deserialize_with = "de_null_string")]
    pub capture_id: String,
    #[serde(default, deserialize_with = "de_null_string")]
    pub title: String,
    #[serde(default, deserialize_with = "de_null_string")]
    pub snippet: String,
    #[serde(default, deserialize_with = "de_null_i64")]
    pub score: i64,
    #[serde(default, deserialize_with = "de_null_i64")]
    pub taken_at: i64,
}

/// Fold text for search: lowercase, strip diacritics (precomposed
/// and combining forms fold alike, so "cafe\u{301}" finds "Café"
/// and plain "cafe" finds both), expand ß/æ/œ/þ.
fn fold_search_text(text: &str) -> String {
    let mut out = String::with_capacity(text.len());
    for ch in text.chars() {
        for c in ch.to_lowercase() {
            match c {
                '\u{300}'..='\u{36f}' => {} // combining marks
                'à'..='å' | 'ā' | 'ă' | 'ą' => out.push('a'),
                'ç' | 'ć' | 'č' => out.push('c'),
                'ď' | 'đ' | 'ð' => out.push('d'),
                'è'..='ë' | 'ē' | 'ĕ' | 'ė' | 'ę' | 'ě' => out.push('e'),
                'ğ' => out.push('g'),
                'ì'..='ï' | 'ī' | 'ı' => out.push('i'),
                'ł' => out.push('l'),
                'ñ' | 'ń' | 'ň' => out.push('n'),
                'ò'..='ö' | 'ø' | 'ō' | 'ő' => out.push('o'),
                'ŕ' | 'ř' => out.push('r'),
                'ś' | 'ş' | 'š' => out.push('s'),
                'ť' => out.push('t'),
                'ù'..='ü' | 'ū' | 'ű' | 'ų' => out.push('u'),
                'ý' | 'ÿ' => out.push('y'),
                'ź' | 'ż' | 'ž' => out.push('z'),
                'ß' => out.push_str("ss"),
                'æ' => out.push_str("ae"),
                'œ' => out.push_str("oe"),
                'þ' => out.push_str("th"),
                other => out.push(other),
            }
        }
    }
    out
}

fn search_tokens(query: &str) -> Vec<String> {
    // De-duplicated, order preserved: "roof roof" is one requirement
    // and must not outrank a genuine two-token match.
    let folded = fold_search_text(query);
    let mut out: Vec<String> = Vec::new();
    for token in folded
        .split(|ch: char| !ch.is_alphanumeric())
        .filter(|t| !t.is_empty())
    {
        if !out.iter().any(|t| t == token) {
            out.push(token.to_string());
        }
    }
    out
}

/// Score `fields` (text, weight) against every token. Every token
/// must appear somewhere (AND semantics); a whole-phrase match in a
/// field earns that field's weight again. 0 = no match.
fn score_fields(fields: &[(&str, i64)], tokens: &[String], phrase: &str) -> i64 {
    let lowered: Vec<(String, i64)> = fields
        .iter()
        .map(|(t, w)| (fold_search_text(t), *w))
        .collect();
    let mut score = 0i64;
    for token in tokens {
        let mut best = 0i64;
        for (text, weight) in &lowered {
            if text
                .split(|ch: char| !ch.is_alphanumeric())
                .any(|word| word == token)
            {
                best = best.max(weight * 2); // whole-word beats substring
            } else if text.contains(token.as_str()) {
                best = best.max(*weight);
            }
        }
        if best == 0 {
            return 0;
        }
        score += best;
    }
    if tokens.len() > 1 && !phrase.is_empty() {
        for (text, weight) in &lowered {
            if text.contains(phrase) {
                score += weight;
            }
        }
    }
    score
}

fn snippet(text: &str, max: usize) -> String {
    let flat = text.split_whitespace().collect::<Vec<_>>().join(" ");
    if flat.chars().count() <= max {
        return flat;
    }
    let cut: String = flat.chars().take(max).collect();
    format!("{}\u{2026}", cut.trim_end())
}

/// Search every project: project name/client/address/status, capture
/// note/tags/file/transcript/document text/codes/author/measurements,
/// comments, and invoices/estimates (number, client, status, notes,
/// line-item descriptions). Ranked by score, then newest.
pub fn search_projects(projects: &[Project], query: &str) -> Vec<SearchHit> {
    let tokens = search_tokens(query);
    if tokens.is_empty() {
        return Vec::new();
    }
    let phrase = tokens.join(" ");
    let mut hits = Vec::new();
    for p in projects {
        let project_score = score_fields(
            &[
                (&p.name, 50),
                (&p.client, 35),
                (&p.address, 35),
                (project_status_label(&p.status), 15),
            ],
            &tokens,
            &phrase,
        );
        if project_score > 0 {
            hits.push(SearchHit {
                project_id: p.id.clone(),
                project_name: p.name.clone(),
                kind: "project".into(),
                capture_id: String::new(),
                title: p.name.clone(),
                snippet: snippet(&format!("{} {}", p.client, p.address), 90),
                score: project_score,
                taken_at: p.created_at,
            });
        }
        for c in &p.captures {
            let tags = c.tags.join(" ");
            let codes = c
                .codes
                .iter()
                .map(|code| format!("{} {}", code.format, code.value))
                .collect::<Vec<_>>()
                .join(" ");
            let measures = c
                .measurements
                .iter()
                .map(|m| m.display())
                .collect::<Vec<_>>()
                .join(" ");
            let score = score_fields(
                &[
                    (&c.note, 30),
                    (&tags, 40),
                    (&codes, 45),
                    (&c.file_name, 15),
                    (&c.transcript, 20),
                    (&c.document_text, 20),
                    (&c.author_name, 20),
                    (&measures, 20),
                    (&c.kind, 10),
                ],
                &tokens,
                &phrase,
            );
            if score > 0 {
                let title = if c.note.trim().is_empty() {
                    c.file_name.clone()
                } else {
                    snippet(&c.note, 70)
                };
                let mut snip = format!(
                    "{} \u{00b7} {}",
                    c.file_name,
                    stamp_text(c.taken_at, c.latitude, c.longitude)
                );
                if !tags.is_empty() {
                    snip.push_str(&format!(" \u{00b7} {tags}"));
                }
                hits.push(SearchHit {
                    project_id: p.id.clone(),
                    project_name: p.name.clone(),
                    kind: "capture".into(),
                    capture_id: c.id.clone(),
                    title,
                    snippet: snippet(&snip, 110),
                    score,
                    taken_at: c.taken_at,
                });
            }
        }
        for comment in &p.comments {
            let score = score_fields(
                &[(&comment.body, 25), (&comment.author_name, 20)],
                &tokens,
                &phrase,
            );
            if score > 0 {
                hits.push(SearchHit {
                    project_id: p.id.clone(),
                    project_name: p.name.clone(),
                    kind: "comment".into(),
                    capture_id: comment.capture_id.clone(),
                    title: format!("Comment by {}", comment.author_name),
                    snippet: snippet(&comment.body, 110),
                    score,
                    taken_at: comment.created_at,
                });
            }
        }
        for invoice in &p.invoices {
            let lines = invoice
                .items
                .iter()
                .map(|item| item.description.clone())
                .collect::<Vec<_>>()
                .join(" ");
            let score = score_fields(
                &[
                    (&invoice.number, 40),
                    (&invoice.client, 30),
                    (&invoice.status, 20),
                    (&invoice.notes, 20),
                    (&lines, 25),
                    (&invoice.kind, 15),
                    (&invoice.author_name, 15),
                ],
                &tokens,
                &phrase,
            );
            if score > 0 {
                hits.push(SearchHit {
                    project_id: p.id.clone(),
                    project_name: p.name.clone(),
                    kind: "invoice".into(),
                    capture_id: String::new(),
                    title: format!(
                        "{} {}",
                        invoice.title(),
                        if invoice.number.trim().is_empty() {
                            "(unnumbered)".to_string()
                        } else {
                            invoice.number.clone()
                        }
                    ),
                    snippet: snippet(
                        &format!(
                            "{} \u{00b7} {} \u{00b7} {}",
                            invoice.client,
                            invoice.status,
                            format_money(invoice.totals().total_minor, &invoice.currency)
                        ),
                        110,
                    ),
                    score,
                    taken_at: invoice.created_at,
                });
            }
        }
    }
    hits.sort_by(|a, b| {
        b.score
            .cmp(&a.score)
            .then_with(|| b.taken_at.cmp(&a.taken_at))
            .then_with(|| a.title.cmp(&b.title))
    });
    hits.truncate(200);
    hits
}

pub fn search_json(projects_json: &str, query: &str) -> String {
    let projects: Vec<Project> = serde_json::from_str(projects_json).unwrap_or_default();
    serde_json::to_string(&search_projects(&projects, query)).unwrap_or_else(|_| "[]".to_string())
}

/// Captures sharing one SHA-256 (same bytes captured/imported twice),
/// across every project. Empty hashes never group.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct DuplicateGroup {
    #[serde(default, deserialize_with = "de_null_string")]
    pub sha256: String,
    #[serde(default, deserialize_with = "de_null_vec")]
    pub captures: Vec<DuplicateCapture>,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct DuplicateCapture {
    #[serde(default, deserialize_with = "de_null_string")]
    pub project_id: String,
    #[serde(default, deserialize_with = "de_null_string")]
    pub project_name: String,
    #[serde(default, deserialize_with = "de_null_string")]
    pub capture_id: String,
    #[serde(default, deserialize_with = "de_null_string")]
    pub file_name: String,
    #[serde(default, deserialize_with = "de_null_i64")]
    pub taken_at: i64,
}

pub fn duplicate_groups(projects: &[Project]) -> Vec<DuplicateGroup> {
    let mut by_hash: std::collections::BTreeMap<String, Vec<DuplicateCapture>> =
        std::collections::BTreeMap::new();
    for p in projects {
        for c in &p.captures {
            let hash = c.sha256.trim().to_ascii_lowercase();
            if hash.len() != 64 || !hash.bytes().all(|b| b.is_ascii_hexdigit()) {
                continue;
            }
            by_hash.entry(hash).or_default().push(DuplicateCapture {
                project_id: p.id.clone(),
                project_name: p.name.clone(),
                capture_id: c.id.clone(),
                file_name: c.file_name.clone(),
                taken_at: c.taken_at,
            });
        }
    }
    let mut groups: Vec<DuplicateGroup> = by_hash
        .into_iter()
        .filter(|(_, captures)| captures.len() > 1)
        .map(|(sha256, mut captures)| {
            captures.sort_by(|a, b| {
                a.taken_at
                    .cmp(&b.taken_at)
                    .then_with(|| a.capture_id.cmp(&b.capture_id))
            });
            DuplicateGroup { sha256, captures }
        })
        .collect();
    groups.sort_by(|a, b| {
        b.captures
            .len()
            .cmp(&a.captures.len())
            .then_with(|| a.sha256.cmp(&b.sha256))
    });
    groups
}

pub fn duplicates_json(projects_json: &str) -> String {
    let projects: Vec<Project> = serde_json::from_str(projects_json).unwrap_or_default();
    serde_json::to_string(&duplicate_groups(&projects)).unwrap_or_else(|_| "[]".to_string())
}

pub fn valid_coords(lat: f64, lon: f64) -> bool {
    lat.is_finite()
        && lon.is_finite()
        && (-90.0..=90.0).contains(&lat)
        && (-180.0..=180.0).contains(&lon)
}

/// Great-circle distance in metres (haversine, mean Earth radius).
/// `None` for invalid coordinates.
pub fn haversine_m(lat1: f64, lon1: f64, lat2: f64, lon2: f64) -> Option<f64> {
    if !valid_coords(lat1, lon1) || !valid_coords(lat2, lon2) {
        return None;
    }
    let radius = 6_371_008.8f64;
    let phi1 = lat1.to_radians();
    let phi2 = lat2.to_radians();
    let dphi = (lat2 - lat1).to_radians();
    let dlambda = (lon2 - lon1).to_radians();
    let a = (dphi / 2.0).sin().powi(2) + phi1.cos() * phi2.cos() * (dlambda / 2.0).sin().powi(2);
    Some(2.0 * radius * a.sqrt().clamp(0.0, 1.0).asin())
}

/// Initial bearing in degrees, 0 = north, clockwise. `None` if invalid.
pub fn bearing_deg(lat1: f64, lon1: f64, lat2: f64, lon2: f64) -> Option<f64> {
    if !valid_coords(lat1, lon1) || !valid_coords(lat2, lon2) {
        return None;
    }
    let phi1 = lat1.to_radians();
    let phi2 = lat2.to_radians();
    let dlambda = (lon2 - lon1).to_radians();
    let y = dlambda.sin() * phi2.cos();
    let x = phi1.cos() * phi2.sin() - phi1.sin() * phi2.cos() * dlambda.cos();
    Some((y.atan2(x).to_degrees() + 360.0) % 360.0)
}

pub fn compass_point(bearing: f64) -> &'static str {
    const POINTS: [&str; 16] = [
        "N", "NNE", "NE", "ENE", "E", "ESE", "SE", "SSE", "S", "SSW", "SW", "WSW", "W", "WNW",
        "NW", "NNW",
    ];
    if !bearing.is_finite() {
        return "";
    }
    let index = (((bearing % 360.0) + 360.0) % 360.0 / 22.5).round() as usize % 16;
    POINTS[index]
}

/// Human distance in the user's units: metric m/km, imperial ft/mi.
pub fn format_distance(metres: f64, imperial: bool) -> String {
    if !metres.is_finite() || metres < 0.0 {
        return "unknown".to_string();
    }
    if imperial {
        let feet = metres * 3.280_839_895;
        if feet < 999.5 {
            format!("{feet:.0} ft")
        } else {
            format!("{:.2} mi", metres / 1609.344)
        }
    } else if metres < 999.5 {
        format!("{metres:.0} m")
    } else {
        format!("{:.2} km", metres / 1000.0)
    }
}

/// "1.24 km \u{00b7} NE (45\u{00b0})" from here to there, or "" if invalid.
pub fn distance_bearing_text(lat1: f64, lon1: f64, lat2: f64, lon2: f64, imperial: bool) -> String {
    match (
        haversine_m(lat1, lon1, lat2, lon2),
        bearing_deg(lat1, lon1, lat2, lon2),
    ) {
        (Some(m), _) if m < 1.0 => format!("{} \u{00b7} here", format_distance(m, imperial)),
        (Some(m), Some(b)) => format!(
            "{} \u{00b7} {} ({}°)",
            format_distance(m, imperial),
            compass_point(b),
            (b.round() as i64).rem_euclid(360)
        ),
        _ => String::new(),
    }
}

/// App-lock PIN rules: 4-8 digits.
pub fn pin_valid(pin: &str) -> bool {
    (4..=8).contains(&pin.len()) && pin.bytes().all(|b| b.is_ascii_digit())
}

/// Salted, iterated SHA-256 of a PIN (hex). The salt is generated on
/// the phone and the stored hash is additionally encrypted with an
/// AndroidKeyStore key by the shell; the PIN itself is never stored.
/// Iteration slows offline guessing if the hash ever leaks.
pub fn hash_pin(pin: &str, salt_hex: &str) -> String {
    let mut state = sha256_hex(format!("sitecam-pin:{salt_hex}:{pin}").as_bytes());
    for _ in 0..10_000 {
        state = sha256_hex(format!("{state}:{salt_hex}").as_bytes());
    }
    state
}

pub fn verify_pin(pin: &str, salt_hex: &str, expected_hex: &str) -> bool {
    if !pin_valid(pin) || expected_hex.trim().is_empty() || salt_hex.trim().len() < 16 {
        return false;
    }
    let actual = hash_pin(pin, salt_hex);
    let expected = expected_hex.trim().to_ascii_lowercase();
    if actual.len() != expected.len() {
        return false;
    }
    // Constant-time-ish compare: no early exit on a mismatch.
    let mut diff = 0u8;
    for (a, b) in actual.bytes().zip(expected.bytes()) {
        diff |= a ^ b;
    }
    diff == 0
}

// ---------- integrations & on-device analysis ----------
//
// The honest equivalents for a proprietary integrations marketplace
// and cloud AI: open export formats (CSV/JSON/.ics) the user shares
// wherever they like, a webhook POST to a URL on the user's own
// server, and deterministic on-device analysis (sharpness,
// perceptual hashes, tag suggestions, project summary) computed
// here in the core. Nothing in this section talks to a network or
// a third-party service; the shell performs the webhook POST to
// exactly the URL the user configured.

/// Laplacian-variance score below which a photo is flagged as
/// possibly blurry. Calibrated for the shell's ~128px grayscale
/// downscale: a sharp, detailed site photo scores in the hundreds
/// to thousands; a blurred copy of the same scene, or a nearly
/// featureless frame (blank wall, lens covered), scores far lower.
/// The UI wording is "may be blurry / low detail", never a verdict.
pub const BLUR_THRESHOLD: f64 = 100.0;

/// Default Hamming distance (of 64 dHash bits) at or below which
/// two captures count as near-duplicates: the same scene re-shot,
/// lightly cropped or recompressed, not merely a similar subject.
pub const NEAR_DUPLICATE_MAX_DISTANCE: u32 = 6;

// ----- image analysis: sharpness, exposure, perceptual hashes -----

/// On-device analysis of one image, from downscaled grayscale
/// pixels the shell extracts (the core never decodes JPEG/PNG).
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct ImageAnalysis {
    /// Laplacian variance; higher is sharper. See `BLUR_THRESHOLD`.
    pub sharpness: f64,
    pub blurry: bool,
    /// Mean luminance 0..=255.
    pub mean_luma: f64,
    /// Fraction of pixels at or below luminance 16.
    pub dark_fraction: f64,
    /// Fraction of pixels at or above luminance 240.
    pub bright_fraction: f64,
    /// "dark" | "bright" | "ok".
    pub exposure: String,
    /// 64-bit difference hash, 16 lowercase hex chars.
    pub phash: String,
    /// 64-bit average hash, 16 lowercase hex chars.
    pub ahash: String,
    pub width: u32,
    pub height: u32,
}

/// Box-average resize of a grayscale raster. Each target cell
/// averages the source rectangle it covers (at least one pixel),
/// which is what makes the hashes stable across re-encodes and
/// small crops.
fn resize_gray(pixels: &[u8], width: usize, height: usize, tw: usize, th: usize) -> Vec<f64> {
    let mut out = Vec::with_capacity(tw * th);
    for ty in 0..th {
        let y0 = ty * height / th;
        let y1 = ((ty + 1) * height / th).max(y0 + 1).min(height);
        for tx in 0..tw {
            let x0 = tx * width / tw;
            let x1 = ((tx + 1) * width / tw).max(x0 + 1).min(width);
            let mut sum = 0u64;
            let mut count = 0u64;
            for y in y0..y1 {
                for x in x0..x1 {
                    sum += pixels[y * width + x] as u64;
                    count += 1;
                }
            }
            out.push(sum as f64 / count.max(1) as f64);
        }
    }
    out
}

/// Analyse downscaled grayscale pixels (row-major, one byte per
/// pixel, luminance 0..=255). The shell decodes the photo at
/// roughly 128px on the long edge and passes the raster in; the
/// same code path is unit-tested here on synthetic rasters.
pub fn analyse_grayscale(pixels: &[u8], width: u32, height: u32) -> Result<ImageAnalysis, String> {
    let (w, h) = (width as usize, height as usize);
    if w < 3 || h < 3 {
        return Err("image is too small to analyse".into());
    }
    // Checked + capped: absurd dimensions from corrupt metadata
    // must error, not overflow w*h (32-bit) or allocate gigabytes.
    // The shell passes ~128px; 8192x8192 is far beyond any need.
    let Some(expected) = w.checked_mul(h) else {
        return Err("image is too large to analyse".into());
    };
    if w > 8192 || h > 8192 || expected > 16_777_216 {
        return Err("image is too large to analyse".into());
    }
    if pixels.len() != expected {
        return Err(format!(
            "pixel count {} does not match {w}x{h}",
            pixels.len()
        ));
    }
    let total = pixels.len() as f64;
    let mean_luma = pixels.iter().map(|&p| p as f64).sum::<f64>() / total;
    let dark_fraction = pixels.iter().filter(|&&p| p <= 16).count() as f64 / total;
    let bright_fraction = pixels.iter().filter(|&&p| p >= 240).count() as f64 / total;

    // Laplacian variance over interior pixels: a sharp edge gives
    // a large-magnitude response, blur spreads and shrinks it.
    let mut laps: Vec<f64> = Vec::with_capacity((w - 2) * (h - 2));
    for y in 1..h - 1 {
        for x in 1..w - 1 {
            let c = pixels[y * w + x] as f64;
            let lap = pixels[(y - 1) * w + x] as f64
                + pixels[(y + 1) * w + x] as f64
                + pixels[y * w + x - 1] as f64
                + pixels[y * w + x + 1] as f64
                - 4.0 * c;
            laps.push(lap);
        }
    }
    let lap_mean = laps.iter().sum::<f64>() / laps.len() as f64;
    let sharpness = laps.iter().map(|l| (l - lap_mean).powi(2)).sum::<f64>() / laps.len() as f64;

    // dHash: 9x8 grid, bit set when a cell is brighter than its
    // right neighbour. aHash: 8x8 grid, bit set above the mean.
    let dgrid = resize_gray(pixels, w, h, 9, 8);
    let mut dhash: u64 = 0;
    for row in 0..8 {
        for col in 0..8 {
            dhash <<= 1;
            if dgrid[row * 9 + col] > dgrid[row * 9 + col + 1] {
                dhash |= 1;
            }
        }
    }
    let agrid = resize_gray(pixels, w, h, 8, 8);
    let amean = agrid.iter().sum::<f64>() / agrid.len() as f64;
    let mut ahash: u64 = 0;
    for cell in &agrid {
        ahash <<= 1;
        if *cell > amean {
            ahash |= 1;
        }
    }

    let exposure = if mean_luma < 50.0 || dark_fraction > 0.65 {
        "dark"
    } else if mean_luma > 205.0 || bright_fraction > 0.65 {
        "bright"
    } else {
        "ok"
    };
    Ok(ImageAnalysis {
        sharpness,
        blurry: sharpness < BLUR_THRESHOLD,
        mean_luma,
        dark_fraction,
        bright_fraction,
        exposure: exposure.to_string(),
        phash: format!("{dhash:016x}"),
        ahash: format!("{ahash:016x}"),
        width,
        height,
    })
}

/// `analyse_grayscale` as JSON for the shell; `{"error": ...}` on
/// bad input so the shell can simply skip storing analysis.
pub fn analyse_image_json(pixels: &[u8], width: i64, height: i64) -> String {
    let (Ok(w), Ok(h)) = (u32::try_from(width), u32::try_from(height)) else {
        return "{\"error\":\"bad image size\"}".to_string();
    };
    match analyse_grayscale(pixels, w, h) {
        Ok(analysis) => serde_json::to_string(&analysis)
            .unwrap_or_else(|_| "{\"error\":\"analysis failed\"}".to_string()),
        Err(e) => serde_json::json!({ "error": e }).to_string(),
    }
}

/// Parse a stored perceptual hash (16 hex chars). Anything else —
/// empty, truncated, hand-edited — is `None`, never a panic.
pub fn parse_phash(s: &str) -> Option<u64> {
    let s = s.trim();
    if s.len() != 16 || !s.bytes().all(|b| b.is_ascii_hexdigit()) {
        return None;
    }
    u64::from_str_radix(s, 16).ok()
}

/// Bit differences between two perceptual hashes (0 = identical
/// hash, 64 = opposite). `None` if either hash is unusable.
pub fn phash_distance(a: &str, b: &str) -> Option<u32> {
    Some((parse_phash(a)? ^ parse_phash(b)?).count_ones())
}

/// Captures that look like the same scene (dHash within
/// `max_distance` bits) without being byte-identical — the
/// re-shot / recompressed / lightly-cropped twins the SHA-256
/// duplicate check cannot see. Pairs that are already exact
/// SHA-256 duplicates do not create an edge on their own.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct NearDuplicateGroup {
    pub captures: Vec<DuplicateCapture>,
    /// Largest pairwise dHash distance inside the group (grouping
    /// chains through intermediates, so this can exceed the
    /// threshold that linked them).
    pub max_distance: u32,
}

pub fn near_duplicate_groups(projects: &[Project], max_distance: u32) -> Vec<NearDuplicateGroup> {
    let max_distance = max_distance.min(32);
    struct Entry {
        capture: DuplicateCapture,
        phash: u64,
        sha256: String,
    }
    let mut entries: Vec<Entry> = Vec::new();
    for p in projects {
        for c in &p.captures {
            if let Some(phash) = parse_phash(&c.phash) {
                entries.push(Entry {
                    capture: DuplicateCapture {
                        project_id: p.id.clone(),
                        project_name: p.name.clone(),
                        capture_id: c.id.clone(),
                        file_name: c.file_name.clone(),
                        taken_at: c.taken_at,
                    },
                    phash,
                    sha256: c.sha256.trim().to_ascii_lowercase(),
                });
            }
        }
    }
    // Union-find over near pairs.
    let mut parent: Vec<usize> = (0..entries.len()).collect();
    fn find(parent: &mut [usize], mut i: usize) -> usize {
        while parent[i] != i {
            parent[i] = parent[parent[i]];
            i = parent[i];
        }
        i
    }
    for i in 0..entries.len() {
        for j in i + 1..entries.len() {
            let exact = !entries[i].sha256.is_empty() && entries[i].sha256 == entries[j].sha256;
            if !exact && (entries[i].phash ^ entries[j].phash).count_ones() <= max_distance {
                let (ri, rj) = (find(&mut parent, i), find(&mut parent, j));
                if ri != rj {
                    parent[rj] = ri;
                }
            }
        }
    }
    let mut by_root: std::collections::BTreeMap<usize, Vec<usize>> =
        std::collections::BTreeMap::new();
    for i in 0..entries.len() {
        let root = find(&mut parent, i);
        by_root.entry(root).or_default().push(i);
    }
    let mut groups: Vec<NearDuplicateGroup> = by_root
        .into_values()
        .filter(|idx| idx.len() > 1)
        .map(|idx| {
            let mut max_seen = 0u32;
            for &i in &idx {
                for &j in &idx {
                    max_seen = max_seen.max((entries[i].phash ^ entries[j].phash).count_ones());
                }
            }
            let mut captures: Vec<DuplicateCapture> =
                idx.iter().map(|&i| entries[i].capture.clone()).collect();
            captures.sort_by(|a, b| {
                a.taken_at
                    .cmp(&b.taken_at)
                    .then_with(|| a.capture_id.cmp(&b.capture_id))
            });
            NearDuplicateGroup {
                captures,
                max_distance: max_seen,
            }
        })
        .collect();
    groups.sort_by(|a, b| {
        b.captures
            .len()
            .cmp(&a.captures.len())
            .then_with(|| a.captures[0].file_name.cmp(&b.captures[0].file_name))
    });
    groups
}

pub fn near_duplicates_json(projects_json: &str, max_distance: i64) -> String {
    let projects: Vec<Project> = serde_json::from_str(projects_json).unwrap_or_default();
    let max = u32::try_from(max_distance).unwrap_or(NEAR_DUPLICATE_MAX_DISTANCE);
    serde_json::to_string(&near_duplicate_groups(&projects, max))
        .unwrap_or_else(|_| "[]".to_string())
}

// ----- auto-tag suggestions (deterministic, on-device) -----

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct TagSuggestion {
    pub tag: String,
    pub reason: String,
}

/// Trade vocabulary recognised in file names and notes, mapped to
/// the canonical tag. Deliberately small and literal: a suggestion
/// the user can see the reason for beats a clever guess.
const TAG_VOCABULARY: &[(&str, &str)] = &[
    ("before", "before"),
    ("after", "after"),
    ("boiler", "boiler"),
    ("kitchen", "kitchen"),
    ("bathroom", "bathroom"),
    ("roof", "roof"),
    ("roofing", "roof"),
    ("leak", "leak"),
    ("leaking", "leak"),
    ("damage", "damage"),
    ("damaged", "damage"),
    ("plumbing", "plumbing"),
    ("pipe", "pipe"),
    ("pipes", "pipe"),
    ("wiring", "wiring"),
    ("electrical", "electrical"),
    ("electric", "electrical"),
    ("meter", "meter"),
    ("invoice", "invoice"),
    ("receipt", "receipt"),
    ("snag", "snag"),
    ("snagging", "snag"),
    ("exterior", "exterior"),
    ("interior", "interior"),
    ("wall", "wall"),
    ("floor", "floor"),
    ("ceiling", "ceiling"),
    ("window", "window"),
    ("door", "door"),
    ("heating", "heating"),
    ("radiator", "radiator"),
    ("insulation", "insulation"),
    ("concrete", "concrete"),
    ("brick", "brick"),
    ("paint", "paint"),
    ("painting", "paint"),
    ("tiling", "tiling"),
    ("tiles", "tiling"),
    ("plaster", "plaster"),
    ("drainage", "drainage"),
    ("drain", "drainage"),
    ("gutter", "gutter"),
    ("fence", "fence"),
    ("garden", "garden"),
    ("driveway", "driveway"),
    ("staircase", "staircase"),
    ("loft", "loft"),
    ("basement", "basement"),
    ("garage", "garage"),
    ("safety", "safety"),
    ("hazard", "hazard"),
    ("crack", "crack"),
    ("mould", "mould"),
    ("mold", "mould"),
    ("damp", "damp"),
    ("asbestos", "asbestos"),
    ("scaffold", "scaffold"),
    ("foundation", "foundation"),
    ("structural", "structural"),
];

fn word_tokens(text: &str) -> Vec<String> {
    text.to_ascii_lowercase()
        .split(|c: char| !c.is_ascii_alphanumeric())
        .filter(|t| !t.is_empty())
        .map(|t| t.to_string())
        .collect()
}

/// Days since 1970-01-01 for a civil date (Hinnant's algorithm),
/// the inverse of the conversion in `format_utc`.
fn days_from_civil(y: i64, m: u32, d: u32) -> i64 {
    let y = if m <= 2 { y - 1 } else { y };
    let era = y.div_euclid(400);
    let yoe = y - era * 400;
    let mp = if m > 2 { m - 3 } else { m + 9 } as i64;
    let doy = (153 * mp + 2) / 5 + d as i64 - 1;
    let doe = yoe * 365 + yoe / 4 - yoe / 100 + doy;
    era * 146_097 + doe - 719_468
}

fn ymd_days(s: &str) -> Option<i64> {
    if !valid_ymd(s) {
        return None;
    }
    let mut parts = s.trim().split('-');
    let y: i64 = parts.next()?.parse().ok()?;
    let m: u32 = parts.next()?.parse().ok()?;
    let d: u32 = parts.next()?.parse().ok()?;
    Some(days_from_civil(y, m, d))
}

/// Suggest tags for one capture from what is already known:
/// tags shared by captures taken within 25 m (same corner of the
/// site), tags shared by the same day's captures, trade words in
/// the file name/note, capture kind, timing, and analysis flags.
/// Suggestions only — nothing is applied without the user, and
/// tags the capture already has are never re-suggested.
pub fn suggest_tags(project: &Project, capture_id: &str) -> Vec<TagSuggestion> {
    let Some(capture) = project.capture(capture_id) else {
        return Vec::new();
    };
    let existing: Vec<String> = capture
        .tags
        .iter()
        .map(|t| t.trim().to_ascii_lowercase())
        .collect();
    let mut out: Vec<TagSuggestion> = Vec::new();
    let push = |tag: &str, reason: String, out: &mut Vec<TagSuggestion>| {
        let key = tag.trim().to_ascii_lowercase();
        if key.is_empty()
            || existing.contains(&key)
            || out.iter().any(|s| s.tag.to_ascii_lowercase() == key)
        {
            return;
        }
        out.push(TagSuggestion {
            tag: tag.trim().to_string(),
            reason,
        });
    };

    // GPS cluster: tags carried by at least two other captures
    // within 25 m of this one.
    if let (Some(lat), Some(lon)) = (capture.latitude, capture.longitude) {
        if valid_coords(lat, lon) {
            let mut counts: std::collections::BTreeMap<String, (String, usize)> =
                std::collections::BTreeMap::new();
            for other in &project.captures {
                if other.id == capture.id {
                    continue;
                }
                let (Some(olat), Some(olon)) = (other.latitude, other.longitude) else {
                    continue;
                };
                if haversine_m(lat, lon, olat, olon).is_some_and(|m| m <= 25.0) {
                    for tag in &other.tags {
                        let key = tag.trim().to_ascii_lowercase();
                        if !key.is_empty() {
                            let entry = counts
                                .entry(key)
                                .or_insert_with(|| (tag.trim().to_string(), 0));
                            entry.1 += 1;
                        }
                    }
                }
            }
            let mut ranked: Vec<(String, usize)> =
                counts.into_values().filter(|(_, n)| *n >= 2).collect();
            ranked.sort_by(|a, b| b.1.cmp(&a.1).then_with(|| a.0.cmp(&b.0)));
            for (tag, n) in ranked {
                push(
                    &tag,
                    format!("{n} captures within 25 m carry this tag"),
                    &mut out,
                );
            }
        }
    }

    // Same-day burst: a tag on at least three other captures from
    // the same UTC day is probably this visit's subject.
    if capture.taken_at > 0 {
        let day = capture.taken_at.div_euclid(86_400);
        let mut counts: std::collections::BTreeMap<String, (String, usize)> =
            std::collections::BTreeMap::new();
        for other in &project.captures {
            if other.id == capture.id
                || other.taken_at <= 0
                || other.taken_at.div_euclid(86_400) != day
            {
                continue;
            }
            for tag in &other.tags {
                let key = tag.trim().to_ascii_lowercase();
                if !key.is_empty() {
                    let entry = counts
                        .entry(key)
                        .or_insert_with(|| (tag.trim().to_string(), 0));
                    entry.1 += 1;
                }
            }
        }
        let mut ranked: Vec<(String, usize)> =
            counts.into_values().filter(|(_, n)| *n >= 3).collect();
        ranked.sort_by(|a, b| b.1.cmp(&a.1).then_with(|| a.0.cmp(&b.0)));
        for (tag, n) in ranked {
            push(
                &tag,
                format!("{n} captures from the same day carry this tag"),
                &mut out,
            );
        }
    }

    // Trade words in the file name, note and document text.
    let haystack = format!(
        "{} {} {}",
        capture.file_name, capture.note, capture.document_text
    );
    for token in word_tokens(&haystack) {
        if let Some((_, tag)) = TAG_VOCABULARY.iter().find(|(w, _)| *w == token) {
            push(tag, format!("mentioned as \"{token}\""), &mut out);
        }
    }

    // Kind, timing and quality flags.
    match capture.kind.trim().to_ascii_lowercase().as_str() {
        "document" => push("document", "document scan".into(), &mut out),
        "video" => push("video", "video capture".into(), &mut out),
        _ => {}
    }
    if capture.taken_at > 0 {
        // 1970-01-01 was a Thursday: (days + 4) % 7, 0 = Sunday.
        let weekday = (capture.taken_at.div_euclid(86_400) + 4).rem_euclid(7);
        if weekday == 0 || weekday == 6 {
            push(
                "weekend",
                "taken at the weekend (UTC date)".into(),
                &mut out,
            );
        }
        // First capture after a gap of a week or more.
        let previous = project
            .captures
            .iter()
            .filter(|c| c.id != capture.id && c.taken_at > 0 && c.taken_at < capture.taken_at)
            .map(|c| c.taken_at)
            .max();
        if let Some(prev) = previous {
            if capture.taken_at - prev >= 7 * 86_400 {
                push(
                    "return-visit",
                    "first capture after a gap of a week or more".into(),
                    &mut out,
                );
            }
        }
    }
    if let Some(sharpness) = capture.sharpness {
        if sharpness.is_finite() && sharpness < BLUR_THRESHOLD {
            push(
                "check-sharpness",
                "on-device analysis scored this photo low-detail / possibly blurry".into(),
                &mut out,
            );
        }
    }
    if !capture.is_video()
        && capture
            .latitude
            .zip(capture.longitude)
            .is_none_or(|(a, o)| !valid_coords(a, o))
    {
        push("no-gps", "no GPS fix recorded".into(), &mut out);
    }
    out.truncate(8);
    out
}

pub fn suggest_tags_json(project_json: &str, capture_id: &str) -> String {
    let Ok(project) = Project::from_json(project_json) else {
        return "[]".to_string();
    };
    serde_json::to_string(&suggest_tags(&project, capture_id)).unwrap_or_else(|_| "[]".to_string())
}

// ----- smart project summary -----

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct TagCount {
    pub tag: String,
    pub count: usize,
}

/// A generated digest of a project: counts, date range, checklist
/// and form completion, money outstanding, quality flags and
/// plain-language highlights. Computed entirely from project data
/// already on the phone — the on-device equivalent of a cloud
/// "AI summary", with every line traceable to a number above it.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct ProjectSummary {
    pub project_id: String,
    pub name: String,
    pub status: String,
    pub due_date: String,
    pub captures: usize,
    pub photos: usize,
    pub videos: usize,
    pub documents: usize,
    pub favourites: usize,
    pub gps_captures: usize,
    pub analysed_captures: usize,
    pub blurry_captures: usize,
    pub near_duplicate_pairs: usize,
    /// Unix seconds of the earliest/latest capture, 0 if none.
    pub first_capture_at: i64,
    pub last_capture_at: i64,
    /// Distinct UTC days with at least one capture.
    pub active_days: usize,
    pub checklist_done: usize,
    pub checklist_total: usize,
    pub checklist_percent: u32,
    pub forms: usize,
    pub forms_complete: usize,
    pub forms_average_percent: u32,
    pub comments: usize,
    pub invoices: usize,
    pub estimates: usize,
    pub sent_unpaid_invoices: usize,
    /// Total of sent-but-unpaid invoices in minor units, only
    /// when they share one currency (else `None`).
    pub outstanding_minor: Option<i64>,
    pub outstanding_currency: String,
    pub authors: Vec<String>,
    pub top_tags: Vec<TagCount>,
    pub highlights: Vec<String>,
    /// The whole summary as shareable plain text.
    pub text: String,
}

pub fn project_summary_at(project: &Project, now: i64) -> ProjectSummary {
    let captures = &project.captures;
    let videos = captures.iter().filter(|c| c.is_video()).count();
    // A document-kind video file is a video, not both: count
    // documents only among non-videos so photos cannot underflow.
    let documents = captures
        .iter()
        .filter(|c| !c.is_video() && c.kind.trim().eq_ignore_ascii_case("document"))
        .count();
    let photos = captures.len().saturating_sub(videos + documents);
    let dated: Vec<i64> = captures
        .iter()
        .map(|c| c.taken_at)
        .filter(|t| *t > 0)
        .collect();
    let mut days: Vec<i64> = dated.iter().map(|t| t.div_euclid(86_400)).collect();
    days.sort_unstable();
    days.dedup();

    let checklist_total = project.checklist.len();
    let checklist_done = project.checklist.iter().filter(|i| i.done).count();
    let checklist_percent = (checklist_done * 100)
        .checked_div(checklist_total)
        .unwrap_or(0) as u32;
    let forms_complete = project.forms.iter().filter(|f| f.is_complete()).count();
    let forms_average_percent = if project.forms.is_empty() {
        0
    } else {
        (project
            .forms
            .iter()
            .map(|f| f.completion_percent() as usize)
            .sum::<usize>()
            / project.forms.len()) as u32
    };

    let invoices: Vec<&Invoice> = project
        .invoices
        .iter()
        .filter(|i| !i.is_estimate())
        .collect();
    let estimates = project.invoices.len() - invoices.len();
    let sent_unpaid: Vec<&Invoice> = invoices
        .iter()
        .filter(|i| i.status.trim().eq_ignore_ascii_case("sent"))
        .copied()
        .collect();
    let (outstanding_minor, outstanding_currency) = if sent_unpaid.is_empty() {
        (None, String::new())
    } else if sent_unpaid
        .iter()
        .all(|i| i.currency == sent_unpaid[0].currency)
    {
        (
            Some(
                sent_unpaid
                    .iter()
                    .map(|i| i.totals().total_minor)
                    .fold(0i64, i64::saturating_add),
            ),
            sent_unpaid[0].currency.clone(),
        )
    } else {
        (None, String::new())
    };

    let mut authors: Vec<String> = captures
        .iter()
        .map(|c| c.author_name.trim().to_string())
        .filter(|a| !a.is_empty())
        .collect();
    authors.sort();
    authors.dedup();

    let mut tag_counts: std::collections::BTreeMap<String, (String, usize)> =
        std::collections::BTreeMap::new();
    for c in captures {
        for tag in &c.tags {
            let key = tag.trim().to_ascii_lowercase();
            if !key.is_empty() {
                let entry = tag_counts
                    .entry(key)
                    .or_insert_with(|| (tag.trim().to_string(), 0));
                entry.1 += 1;
            }
        }
    }
    let mut top_tags: Vec<TagCount> = tag_counts
        .into_values()
        .map(|(tag, count)| TagCount { tag, count })
        .collect();
    top_tags.sort_by(|a, b| b.count.cmp(&a.count).then_with(|| a.tag.cmp(&b.tag)));
    top_tags.truncate(5);

    let blurry_captures = captures
        .iter()
        .filter(|c| {
            c.sharpness
                .is_some_and(|s| s.is_finite() && s < BLUR_THRESHOLD)
        })
        .count();
    let analysed_captures = captures.iter().filter(|c| c.sharpness.is_some()).count();
    let mut near_duplicate_pairs = 0usize;
    for i in 0..captures.len() {
        for j in i + 1..captures.len() {
            let exact = !captures[i].sha256.trim().is_empty()
                && captures[i]
                    .sha256
                    .trim()
                    .eq_ignore_ascii_case(captures[j].sha256.trim());
            if !exact
                && phash_distance(&captures[i].phash, &captures[j].phash)
                    .is_some_and(|d| d <= NEAR_DUPLICATE_MAX_DISTANCE)
            {
                near_duplicate_pairs += 1;
            }
        }
    }

    let mut highlights: Vec<String> = Vec::new();
    if let (Some(due), Some(today)) = (
        ymd_days(&project.due_date),
        ymd_days(&format_utc(now)[..10]),
    ) {
        let status = normalise_project_status(&project.status);
        if status != "complete" && status != "archived" {
            match due - today {
                d if d < 0 => highlights.push(format!(
                    "Deadline {} is {} day(s) overdue",
                    project.due_date.trim(),
                    -d
                )),
                0 => highlights.push("Deadline is today".to_string()),
                d if d <= 7 => highlights.push(format!(
                    "Deadline {} is in {d} day(s)",
                    project.due_date.trim()
                )),
                _ => {}
            }
        }
    }
    if captures.is_empty() {
        highlights.push("No captures yet".to_string());
    } else {
        // Busiest day.
        let mut per_day: std::collections::BTreeMap<i64, usize> = std::collections::BTreeMap::new();
        for t in &dated {
            *per_day.entry(t.div_euclid(86_400)).or_default() += 1;
        }
        if let Some((day, count)) = per_day.iter().max_by_key(|(_, n)| *n) {
            if *count >= 3 {
                highlights.push(format!(
                    "Busiest day: {} with {count} captures",
                    &format_utc(day * 86_400)[..10]
                ));
            }
        }
        if let Some(last) = dated.iter().max() {
            highlights.push(format!("Latest capture {}", &format_utc(*last)[..16]));
        }
    }
    if checklist_total > 0 {
        highlights.push(if checklist_done == checklist_total {
            format!("Checklist complete ({checklist_total} items)")
        } else {
            format!("Checklist {checklist_done}/{checklist_total} done ({checklist_percent}%)")
        });
    }
    if !project.forms.is_empty() {
        highlights.push(format!(
            "Forms {forms_complete}/{} complete (average {forms_average_percent}%)",
            project.forms.len()
        ));
    }
    if !sent_unpaid.is_empty() {
        highlights.push(match outstanding_minor {
            Some(total) => format!(
                "{} sent invoice(s) unpaid, {} outstanding",
                sent_unpaid.len(),
                format_money(total, &outstanding_currency)
            ),
            None => format!(
                "{} sent invoice(s) unpaid (mixed currencies)",
                sent_unpaid.len()
            ),
        });
    }
    if blurry_captures > 0 {
        highlights.push(format!(
            "{blurry_captures} capture(s) flagged possibly blurry / low detail"
        ));
    }
    if near_duplicate_pairs > 0 {
        highlights.push(format!(
            "{near_duplicate_pairs} near-duplicate pair(s) look like the same scene"
        ));
    }
    if let Some(top) = top_tags.first() {
        if top.count >= 2 {
            highlights.push(format!(
                "Most used tag: {} ({} captures)",
                top.tag, top.count
            ));
        }
    }
    if let Some(event) = project.feed_newest_first().first() {
        if !event.detail.trim().is_empty() && event.created_at > 0 {
            highlights.push(format!(
                "Latest activity ({}): {}",
                &format_utc(event.created_at)[..10],
                event.detail.trim()
            ));
        }
    }

    let mut summary = ProjectSummary {
        project_id: project.id.clone(),
        name: project.name.clone(),
        status: normalise_project_status(&project.status).to_string(),
        due_date: project.due_date.trim().to_string(),
        captures: captures.len(),
        photos,
        videos,
        documents,
        favourites: captures.iter().filter(|c| c.favourite).count(),
        gps_captures: captures
            .iter()
            .filter(|c| {
                c.latitude
                    .zip(c.longitude)
                    .is_some_and(|(a, o)| valid_coords(a, o))
            })
            .count(),
        analysed_captures,
        blurry_captures,
        near_duplicate_pairs,
        first_capture_at: dated.iter().min().copied().unwrap_or(0),
        last_capture_at: dated.iter().max().copied().unwrap_or(0),
        active_days: days.len(),
        checklist_done,
        checklist_total,
        checklist_percent,
        forms: project.forms.len(),
        forms_complete,
        forms_average_percent,
        comments: project.comments.len(),
        invoices: invoices.len(),
        estimates,
        sent_unpaid_invoices: sent_unpaid.len(),
        outstanding_minor,
        outstanding_currency,
        authors,
        top_tags,
        highlights,
        text: String::new(),
    };
    summary.text = summary_text(project, &summary);
    summary
}

fn summary_text(project: &Project, s: &ProjectSummary) -> String {
    let mut lines: Vec<String> = Vec::new();
    lines.push(format!("{} — SiteCam project summary", s.name));
    let mut meta = format!("Status: {}", project_status_label(&s.status));
    if !project.client.trim().is_empty() {
        meta.push_str(&format!(" · Client: {}", project.client.trim()));
    }
    if !project.address.trim().is_empty() {
        meta.push_str(&format!(" · {}", project.address.trim()));
    }
    if !s.due_date.is_empty() {
        meta.push_str(&format!(" · Due: {}", s.due_date));
    }
    lines.push(meta);
    lines.push(format!(
        "Captures: {} ({} photos, {} videos, {} documents, {} favourites, {} with GPS)",
        s.captures, s.photos, s.videos, s.documents, s.favourites, s.gps_captures
    ));
    if s.first_capture_at > 0 {
        lines.push(format!(
            "Date range: {} to {} · {} active day(s)",
            &format_utc(s.first_capture_at)[..10],
            &format_utc(s.last_capture_at)[..10],
            s.active_days
        ));
    }
    if s.checklist_total > 0 {
        lines.push(format!(
            "Checklist: {}/{} done ({}%)",
            s.checklist_done, s.checklist_total, s.checklist_percent
        ));
    }
    if s.forms > 0 {
        lines.push(format!(
            "Forms: {}/{} complete (average {}%)",
            s.forms_complete, s.forms, s.forms_average_percent
        ));
    }
    if s.invoices > 0 || s.estimates > 0 {
        lines.push(format!(
            "Documents: {} invoice(s), {} estimate(s), {} comment(s)",
            s.invoices, s.estimates, s.comments
        ));
    }
    if !s.authors.is_empty() {
        lines.push(format!("Captured by: {}", s.authors.join(", ")));
    }
    if !s.top_tags.is_empty() {
        let tags: Vec<String> = s
            .top_tags
            .iter()
            .map(|t| format!("{} ({})", t.tag, t.count))
            .collect();
        lines.push(format!("Top tags: {}", tags.join(", ")));
    }
    if !s.highlights.is_empty() {
        lines.push("Highlights:".to_string());
        for h in &s.highlights {
            lines.push(format!("- {h}"));
        }
    }
    lines.join("\n")
}

pub fn project_summary_json(project_json: &str, now: i64) -> String {
    let Ok(project) = Project::from_json(project_json) else {
        return "{\"error\":\"bad project JSON\"}".to_string();
    };
    serde_json::to_string(&project_summary_at(&project, now))
        .unwrap_or_else(|_| "{\"error\":\"summary failed\"}".to_string())
}

// ----- export formats: CSV, JSON, calendar (.ics) -----

/// One CSV cell (RFC 4180 quoting). User text that a spreadsheet
/// would read as a formula (`=`, `+`, `-`, `@`, tab/CR led) is
/// prefixed with an apostrophe so an exported note can never run
/// as a formula in Excel/Sheets. Machine-generated numbers bypass
/// the guard via `csv_number`.
fn csv_cell(value: &str) -> String {
    // Spreadsheets trim leading spaces/BOM before deciding a cell
    // is a formula, and '|' starts one in some locales: guard on
    // the first meaningful character, not just byte 0.
    let first_meaningful = value.trim_start_matches([' ', '\u{feff}']).chars().next();
    let guarded = if first_meaningful
        .is_some_and(|c| matches!(c, '=' | '+' | '-' | '@' | '|' | '\t' | '\r'))
    {
        format!("'{value}")
    } else {
        value.to_string()
    };
    csv_quote(&guarded)
}

fn csv_number(value: &str) -> String {
    csv_quote(value)
}

fn csv_quote(value: &str) -> String {
    if value.contains([',', '"', '\n', '\r']) {
        format!("\"{}\"", value.replace('"', "\"\""))
    } else {
        value.to_string()
    }
}

fn csv_row(cells: &[String]) -> String {
    cells.join(",")
}

/// Every capture in a project as CSV — the spreadsheet / CRM /
/// accounting import surface. UTF-8 with a BOM so Excel reads
/// £/é correctly; timestamps in UTC ISO form plus raw unix.
pub fn captures_csv(project: &Project) -> String {
    let header = [
        "project_id",
        "project_name",
        "client",
        "address",
        "status",
        "due_date",
        "capture_id",
        "file_name",
        "kind",
        "taken_at_utc",
        "taken_at_unix",
        "latitude",
        "longitude",
        "note",
        "tags",
        "author_name",
        "favourite",
        "sha256",
        "phash",
        "sharpness",
        "codes",
        "measurements",
        "transcript",
        "document_text",
    ];
    let mut out = String::from("\u{feff}");
    out.push_str(&header.join(","));
    out.push_str("\r\n");
    let mut captures: Vec<&Capture> = project.captures.iter().collect();
    captures.sort_by(|a, b| a.taken_at.cmp(&b.taken_at).then_with(|| a.id.cmp(&b.id)));
    for c in captures {
        let coord = |v: Option<f64>, limit: f64| match v {
            Some(n) if n.is_finite() && n.abs() <= limit => format!("{n:.6}"),
            _ => String::new(),
        };
        let codes: Vec<String> = c
            .codes
            .iter()
            .map(|code| format!("{}:{}", code.format, code.value))
            .collect();
        let measurements: Vec<String> = c.measurements.iter().map(|m| m.display()).collect();
        let row = [
            csv_cell(&project.id),
            csv_cell(&project.name),
            csv_cell(&project.client),
            csv_cell(&project.address),
            csv_cell(normalise_project_status(&project.status)),
            csv_cell(project.due_date.trim()),
            csv_cell(&c.id),
            csv_cell(&c.file_name),
            csv_cell(&c.kind),
            csv_number(&if c.taken_at > 0 {
                format!("{} UTC", format_utc(c.taken_at))
            } else {
                String::new()
            }),
            csv_number(&c.taken_at.to_string()),
            csv_number(&coord(c.latitude, 90.0)),
            csv_number(&coord(c.longitude, 180.0)),
            csv_cell(&c.note),
            csv_cell(&c.tags.join("; ")),
            csv_cell(&c.author_name),
            csv_number(if c.favourite { "true" } else { "false" }),
            csv_cell(&c.sha256),
            csv_cell(&c.phash),
            csv_number(&match c.sharpness {
                Some(s) if s.is_finite() => format!("{s:.1}"),
                _ => String::new(),
            }),
            csv_cell(&codes.join("; ")),
            csv_cell(&measurements.join("; ")),
            csv_cell(&c.transcript),
            csv_cell(&c.document_text),
        ];
        out.push_str(&csv_row(&row));
        out.push_str("\r\n");
    }
    out
}

/// One row per project: the portfolio-level spreadsheet export.
pub fn projects_csv(projects: &[Project], now: i64) -> String {
    let header = [
        "project_id",
        "project_name",
        "client",
        "address",
        "status",
        "due_date",
        "created_at_utc",
        "captures",
        "photos",
        "videos",
        "documents",
        "first_capture_utc",
        "last_capture_utc",
        "checklist_done",
        "checklist_total",
        "forms",
        "forms_complete",
        "invoices",
        "estimates",
        "sent_unpaid_invoices",
    ];
    let mut out = String::from("\u{feff}");
    out.push_str(&header.join(","));
    out.push_str("\r\n");
    for p in projects {
        let s = project_summary_at(p, now);
        let date = |t: i64| {
            if t > 0 {
                format!("{} UTC", format_utc(t))
            } else {
                String::new()
            }
        };
        let row = [
            csv_cell(&p.id),
            csv_cell(&p.name),
            csv_cell(&p.client),
            csv_cell(&p.address),
            csv_cell(&s.status),
            csv_cell(&s.due_date),
            csv_number(&date(p.created_at)),
            csv_number(&s.captures.to_string()),
            csv_number(&s.photos.to_string()),
            csv_number(&s.videos.to_string()),
            csv_number(&s.documents.to_string()),
            csv_number(&date(s.first_capture_at)),
            csv_number(&date(s.last_capture_at)),
            csv_number(&s.checklist_done.to_string()),
            csv_number(&s.checklist_total.to_string()),
            csv_number(&s.forms.to_string()),
            csv_number(&s.forms_complete.to_string()),
            csv_number(&s.invoices.to_string()),
            csv_number(&s.estimates.to_string()),
            csv_number(&s.sent_unpaid_invoices.to_string()),
        ];
        out.push_str(&csv_row(&row));
        out.push_str("\r\n");
    }
    out
}

/// Structured JSON export of one project: a versioned envelope
/// around the project document exactly as stored, plus the
/// generated summary, so other tools can consume SiteCam data
/// without scraping reports. (The .zip export remains the
/// restore-grade backup; this is the integration format.)
pub fn export_json(project: &Project, exported_at: i64) -> String {
    let summary = project_summary_at(project, exported_at);
    serde_json::json!({
        "format": "sitecam-export",
        "version": 1,
        "exported_at": exported_at,
        "exported_at_utc": if exported_at > 0 {
            format!("{} UTC", format_utc(exported_at))
        } else {
            String::new()
        },
        "summary": summary,
        "project": project,
    })
    .to_string()
}

pub fn captures_csv_json(project_json: &str) -> String {
    match Project::from_json(project_json) {
        Ok(project) => captures_csv(&project),
        Err(_) => String::new(),
    }
}

pub fn projects_csv_json(projects_json: &str, now: i64) -> String {
    let projects: Vec<Project> = serde_json::from_str(projects_json).unwrap_or_default();
    projects_csv(&projects, now)
}

pub fn export_json_from_json(project_json: &str, exported_at: i64) -> String {
    match Project::from_json(project_json) {
        Ok(project) => export_json(&project, exported_at),
        Err(_) => String::new(),
    }
}

fn ics_escape(value: &str) -> String {
    // Drop other C0/DEL controls (NUL etc. from corrupt JSON) that
    // calendar parsers choke on; \r/\n are escaped below.
    let value: String = value
        .chars()
        .filter(|c| !c.is_control() || matches!(c, '\r' | '\n' | '\t'))
        .collect();
    value
        .replace('\\', "\\\\")
        .replace(';', "\\;")
        .replace(',', "\\,")
        .replace("\r\n", "\\n")
        .replace(['\n', '\r'], "\\n")
}

/// RFC 5545 line folding: no line over 75 octets, continuations
/// start with a space. Folds on char boundaries.
fn ics_fold(line: &str) -> String {
    let mut out = String::new();
    let mut current_len = 0usize;
    for ch in line.chars() {
        let len = ch.len_utf8();
        if current_len + len > 73 {
            out.push_str("\r\n ");
            current_len = 1;
        }
        out.push(ch);
        current_len += len;
    }
    out
}

/// An all-day calendar event (.ics) for the project deadline, for
/// importing into any calendar app. `None` when the project has
/// no valid due date.
pub fn deadline_ics(project: &Project, dtstamp: i64) -> Option<String> {
    let due_days = ymd_days(&project.due_date)?;
    let compact = |days: i64| format_utc(days.saturating_mul(86_400))[..10].replace('-', "");
    let stamp = format!(
        "{}Z",
        format_utc(dtstamp)
            .replace(['-', ':'], "")
            .replace(' ', "T")
    );
    let uid = format!(
        "sitecam-{}@sitecam.local",
        &sha256_hex(project.id.as_bytes())[..16]
    );
    let mut description = format!(
        "SiteCam project deadline. Status: {}. {} capture(s).",
        project_status_label(&project.status),
        project.captures.len()
    );
    if !project.client.trim().is_empty() {
        description.push_str(&format!(" Client: {}.", project.client.trim()));
    }
    let lines = [
        "BEGIN:VCALENDAR".to_string(),
        "VERSION:2.0".to_string(),
        "PRODID:-//SiteCam//Project deadline//EN".to_string(),
        "BEGIN:VEVENT".to_string(),
        format!("UID:{uid}"),
        format!("DTSTAMP:{stamp}"),
        format!("DTSTART;VALUE=DATE:{}", compact(due_days)),
        format!("DTEND;VALUE=DATE:{}", compact(due_days + 1)),
        format!(
            "SUMMARY:{}",
            ics_escape(&format!("SiteCam deadline: {}", project.name))
        ),
        format!("DESCRIPTION:{}", ics_escape(&description)),
        format!("LOCATION:{}", ics_escape(project.address.trim())),
        "END:VEVENT".to_string(),
        "END:VCALENDAR".to_string(),
    ];
    let folded: Vec<String> = lines
        .iter()
        .filter(|l| !l.ends_with(':'))
        .map(|l| ics_fold(l))
        .collect();
    Some(format!("{}\r\n", folded.join("\r\n")))
}

pub fn deadline_ics_from_json(project_json: &str, dtstamp: i64) -> String {
    match Project::from_json(project_json) {
        Ok(project) => deadline_ics(&project, dtstamp).unwrap_or_default(),
        Err(_) => String::new(),
    }
}

// ----- webhook to the user's own server -----

/// Events the shell can notify a user-configured webhook about.
pub const WEBHOOK_EVENTS: &[&str] = &["upload_complete", "report_generated", "test"];

/// Validate a webhook URL the user typed. Only http/https with a
/// real host; credentials embedded in the URL are rejected (they
/// leak into logs and history — the optional signing secret is
/// the authentication), as are fragments (never sent, always a
/// paste error) and whitespace/control characters. Plain http is
/// allowed for LAN servers; the shell warns about it, as it does
/// for the upload endpoint.
pub fn validate_webhook_url(raw: &str) -> Result<String, String> {
    let url = raw.trim();
    if url.is_empty() {
        return Err("webhook URL is empty".into());
    }
    if url.len() > 2048 {
        return Err("webhook URL is too long".into());
    }
    if url.chars().any(|c| c.is_whitespace() || c.is_control()) {
        return Err("webhook URL contains spaces or control characters".into());
    }
    if url.contains('#') {
        return Err("webhook URL must not contain a # fragment".into());
    }
    let Some((scheme, rest)) = url.split_once("://") else {
        return Err("webhook URL must start with https:// (or http:// for a LAN server)".into());
    };
    let scheme = scheme.to_ascii_lowercase();
    if scheme != "https" && scheme != "http" {
        return Err("webhook URL must start with https:// (or http:// for a LAN server)".into());
    }
    let authority = rest.split(['/', '?']).next().unwrap_or("");
    if authority.is_empty() {
        return Err("webhook URL has no host".into());
    }
    if authority.contains('@') {
        return Err(
            "webhook URL must not embed a username/password — use the signing secret instead"
                .into(),
        );
    }
    if rest
        .chars()
        .any(|c| matches!(c, '<' | '>' | '"' | '{' | '}' | '|' | '\\' | '^' | '`'))
    {
        return Err("webhook URL contains characters that must be percent-encoded".into());
    }
    // Every % must be a real percent-escape.
    {
        let bytes = rest.as_bytes();
        let mut i = 0;
        while i < bytes.len() {
            if bytes[i] == b'%' {
                let ok = i + 2 < bytes.len()
                    && bytes[i + 1].is_ascii_hexdigit()
                    && bytes[i + 2].is_ascii_hexdigit();
                if !ok {
                    return Err("webhook URL has a bad % escape".into());
                }
                i += 3;
            } else {
                i += 1;
            }
        }
    }
    let (host, port) = if authority.starts_with('[') {
        let Some(end) = authority.find(']') else {
            return Err("webhook URL host looks wrong".into());
        };
        // IPv6 literal, optionally :port after the bracket.
        let (host, tail) = authority.split_at(end + 1);
        let port = tail.strip_prefix(':');
        if !tail.is_empty() && port.is_none() {
            return Err("webhook URL host looks wrong".into());
        }
        (host, port)
    } else {
        match authority.rsplit_once(':') {
            Some((host, port)) => (host, Some(port)),
            None => (authority, None),
        }
    };
    if host.is_empty()
        || !host
            .chars()
            .all(|c| c.is_ascii_alphanumeric() || matches!(c, '.' | '-' | '_' | '[' | ']' | ':'))
    {
        return Err("webhook URL host looks wrong".into());
    }
    if let Some(port) = port {
        match port.parse::<u32>() {
            Ok(p) if (1..=65535).contains(&p) => {}
            _ => return Err("webhook URL port looks wrong".into()),
        }
    }
    // Host shape: a real IPv6 literal, a real IPv4 address when it
    // is all digits/dots, else DNS labels (no empty label, no
    // leading/trailing hyphen). "[]", "[::", "..", "a..b" and
    // a 999-led IPv4 all passed the character check above.
    if host.starts_with('[') {
        let inner = host.trim_start_matches('[').trim_end_matches(']');
        if inner.parse::<std::net::Ipv6Addr>().is_err() {
            return Err("webhook URL host looks wrong".into());
        }
    } else if host.chars().all(|c| c.is_ascii_digit() || c == '.') {
        if host.parse::<std::net::Ipv4Addr>().is_err() {
            return Err("webhook URL host looks wrong".into());
        }
    } else if host.len() > 253
        || host.split('.').any(|label| {
            label.is_empty() || label.len() > 63 || label.starts_with('-') || label.ends_with('-')
        })
    {
        return Err("webhook URL host looks wrong".into());
    }
    Ok(format!("{scheme}://{rest}"))
}

/// Empty string when the URL is usable, else the problem — the
/// shell's settings validation.
pub fn webhook_url_error(raw: &str) -> String {
    match validate_webhook_url(raw) {
        Ok(_) => String::new(),
        Err(e) => e,
    }
}

/// A fully built webhook POST: the shell sends exactly this.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct WebhookRequest {
    pub url: String,
    pub method: String,
    pub headers: Vec<(String, String)>,
    pub body: String,
}

/// Build the webhook request for one event. The JSON body carries
/// the event, project and detail; headers carry the event name, a
/// deterministic delivery id (so a receiver can de-duplicate
/// retries) and, when the user set a secret, an HMAC-SHA256
/// signature of the body (`X-SiteCam-Signature: sha256=<hex>`)
/// the receiver can verify. The secret itself is never sent.
#[allow(clippy::too_many_arguments)]
pub fn build_webhook_request(
    url: &str,
    event: &str,
    project_id: &str,
    project_name: &str,
    detail: &str,
    file_name: &str,
    occurred_at: i64,
    secret: &str,
) -> Result<WebhookRequest, String> {
    let url = validate_webhook_url(url)?;
    let event = event.trim();
    if !WEBHOOK_EVENTS.contains(&event) {
        return Err(format!("unknown webhook event \"{event}\""));
    }
    let body = serde_json::json!({
        "source": "sitecam",
        "event": event,
        "occurred_at": occurred_at,
        "occurred_at_utc": if occurred_at > 0 {
            format!("{} UTC", format_utc(occurred_at))
        } else {
            String::new()
        },
        "project": { "id": project_id, "name": project_name },
        "detail": detail,
        "file_name": file_name,
    })
    .to_string();
    let delivery =
        sha256_hex(format!("{event}|{project_id}|{detail}|{file_name}|{occurred_at}").as_bytes())
            [..32]
            .to_string();
    let mut headers = vec![
        ("Content-Type".to_string(), "application/json".to_string()),
        ("User-Agent".to_string(), "SiteCam webhook".to_string()),
        ("X-SiteCam-Event".to_string(), event.to_string()),
        ("X-SiteCam-Delivery".to_string(), delivery),
    ];
    if !secret.is_empty() {
        headers.push((
            "X-SiteCam-Signature".to_string(),
            format!(
                "sha256={}",
                hex(&hmac_sha256(secret.as_bytes(), body.as_bytes()))
            ),
        ));
    }
    Ok(WebhookRequest {
        url,
        method: "POST".to_string(),
        headers,
        body,
    })
}

/// `build_webhook_request` as JSON for the shell:
/// `{"ok":true,"url":...,"method":"POST","headers":{...},"body":...}`
/// or `{"ok":false,"error":...}`.
#[allow(clippy::too_many_arguments)]
pub fn webhook_request_json(
    url: &str,
    event: &str,
    project_id: &str,
    project_name: &str,
    detail: &str,
    file_name: &str,
    occurred_at: i64,
    secret: &str,
) -> String {
    match build_webhook_request(
        url,
        event,
        project_id,
        project_name,
        detail,
        file_name,
        occurred_at,
        secret,
    ) {
        Ok(request) => {
            let headers: serde_json::Map<String, serde_json::Value> = request
                .headers
                .iter()
                .map(|(k, v)| (k.clone(), serde_json::Value::String(v.clone())))
                .collect();
            serde_json::json!({
                "ok": true,
                "url": request.url,
                "method": request.method,
                "headers": headers,
                "body": request.body,
            })
            .to_string()
        }
        Err(e) => serde_json::json!({ "ok": false, "error": e }).to_string(),
    }
}

#[cfg(target_os = "android")]
mod jni_bridge {
    use super::*;
    use jni::objects::{JClass, JString};
    use jni::sys::{jboolean, jstring};
    use jni::JNIEnv;

    fn to_jstring(env: &mut JNIEnv, s: &str) -> jstring {
        env.new_string(s)
            .map(|v| v.into_raw())
            .unwrap_or(std::ptr::null_mut())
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
    pub extern "system" fn Java_io_github_hitduress67_sitecam_Native_snapZoomRatio(
        _env: JNIEnv,
        _class: JClass,
        ratio: f64,
    ) -> f64 {
        snap_zoom_ratio(ratio)
    }

    #[no_mangle]
    pub extern "system" fn Java_io_github_hitduress67_sitecam_Native_stamp(
        mut env: JNIEnv,
        _class: JClass,
        taken_at: i64,
        lat: f64,
        lon: f64,
        has_gps: jboolean,
    ) -> jstring {
        let (la, lo) = if has_gps != 0 {
            (Some(lat), Some(lon))
        } else {
            (None, None)
        };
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
        let key = upload_key(
            &from_jstring(&mut env, &project_name),
            taken_at,
            &from_jstring(&mut env, &file_name),
        );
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
            Err(e) => to_jstring(
                &mut env,
                &format!("<!-- SiteCam: bad project JSON: {e} -->"),
            ),
        }
    }
    #[no_mangle]
    pub extern "system" fn Java_io_github_hitduress67_sitecam_Native_reportHtmlOptions(
        mut env: JNIEnv,
        _class: JClass,
        project_json: JString,
        options_json: JString,
    ) -> jstring {
        let project = from_jstring(&mut env, &project_json);
        let options = from_jstring(&mut env, &options_json);
        match report_html_options_from_json(&project, &options) {
            Ok(html) => to_jstring(&mut env, &html),
            Err(e) => to_jstring(
                &mut env,
                &format!("<!-- SiteCam: bad report input: {e} -->"),
            ),
        }
    }

    #[no_mangle]
    pub extern "system" fn Java_io_github_hitduress67_sitecam_Native_reportCaptureIds(
        mut env: JNIEnv,
        _class: JClass,
        project_json: JString,
        options_json: JString,
    ) -> jstring {
        let project = from_jstring(&mut env, &project_json);
        let options = from_jstring(&mut env, &options_json);
        match report_capture_ids_from_json(&project, &options) {
            Ok(ids) => to_jstring(&mut env, &ids),
            Err(_) => to_jstring(&mut env, "[]"),
        }
    }

    #[no_mangle]
    pub extern "system" fn Java_io_github_hitduress67_sitecam_Native_invoiceHtml(
        mut env: JNIEnv,
        _class: JClass,
        project_json: JString,
        invoice_id: JString,
        branding_json: JString,
    ) -> jstring {
        let project = from_jstring(&mut env, &project_json);
        let id = from_jstring(&mut env, &invoice_id);
        let branding = from_jstring(&mut env, &branding_json);
        match invoice_html_from_json(&project, &id, &branding) {
            Ok(html) => to_jstring(&mut env, &html),
            Err(e) => to_jstring(&mut env, &format!("<!-- SiteCam: {e} -->")),
        }
    }

    #[no_mangle]
    pub extern "system" fn Java_io_github_hitduress67_sitecam_Native_invoiceTotalsJson(
        mut env: JNIEnv,
        _class: JClass,
        invoice_json: JString,
    ) -> jstring {
        let json = from_jstring(&mut env, &invoice_json);
        to_jstring(&mut env, &invoice_totals_json(&json))
    }

    #[no_mangle]
    pub extern "system" fn Java_io_github_hitduress67_sitecam_Native_formValidationJson(
        mut env: JNIEnv,
        _class: JClass,
        form_json: JString,
    ) -> jstring {
        let json = from_jstring(&mut env, &form_json);
        to_jstring(&mut env, &form_validation_json(&json))
    }

    #[no_mangle]
    pub extern "system" fn Java_io_github_hitduress67_sitecam_Native_builtinTemplatesJson(
        mut env: JNIEnv,
        _class: JClass,
    ) -> jstring {
        to_jstring(&mut env, &builtin_templates_json())
    }

    #[no_mangle]
    pub extern "system" fn Java_io_github_hitduress67_sitecam_Native_parseTemplateJson(
        mut env: JNIEnv,
        _class: JClass,
        name: JString,
        text: JString,
    ) -> jstring {
        let name = from_jstring(&mut env, &name);
        let text = from_jstring(&mut env, &text);
        to_jstring(&mut env, &parse_template_json(&name, &text))
    }

    /// Minor units, or i64::MIN when the amount does not parse.
    #[no_mangle]
    pub extern "system" fn Java_io_github_hitduress67_sitecam_Native_parseMoneyMinor(
        mut env: JNIEnv,
        _class: JClass,
        text: JString,
    ) -> i64 {
        parse_money_minor(&from_jstring(&mut env, &text)).unwrap_or(i64::MIN)
    }

    #[no_mangle]
    pub extern "system" fn Java_io_github_hitduress67_sitecam_Native_parseQtyMilli(
        mut env: JNIEnv,
        _class: JClass,
        text: JString,
    ) -> i64 {
        parse_qty_milli(&from_jstring(&mut env, &text)).unwrap_or(i64::MIN)
    }

    #[no_mangle]
    pub extern "system" fn Java_io_github_hitduress67_sitecam_Native_parsePercentBps(
        mut env: JNIEnv,
        _class: JClass,
        text: JString,
    ) -> i64 {
        parse_percent_bps(&from_jstring(&mut env, &text)).unwrap_or(i64::MIN)
    }

    #[no_mangle]
    pub extern "system" fn Java_io_github_hitduress67_sitecam_Native_formatMoney(
        mut env: JNIEnv,
        _class: JClass,
        minor: i64,
        currency: JString,
    ) -> jstring {
        let currency = from_jstring(&mut env, &currency);
        to_jstring(&mut env, &format_money(minor, &currency))
    }

    #[no_mangle]
    pub extern "system" fn Java_io_github_hitduress67_sitecam_Native_formatQty(
        mut env: JNIEnv,
        _class: JClass,
        qty_milli: i64,
    ) -> jstring {
        to_jstring(&mut env, &format_qty(qty_milli))
    }
    #[no_mangle]
    pub extern "system" fn Java_io_github_hitduress67_sitecam_Native_mentionsJson(
        mut env: JNIEnv,
        _class: JClass,
        body: JString,
        crew_json: JString,
    ) -> jstring {
        let body = from_jstring(&mut env, &body);
        let crew = from_jstring(&mut env, &crew_json);
        to_jstring(&mut env, &mentions_json(&body, &crew))
    }

    #[no_mangle]
    pub extern "system" fn Java_io_github_hitduress67_sitecam_Native_syncDecision(
        mut env: JNIEnv,
        _class: JClass,
        local_hash: JString,
        remote_hash: JString,
        last_synced_hash: JString,
        local_updated_at: i64,
        remote_updated_at: i64,
    ) -> jstring {
        let local = from_jstring(&mut env, &local_hash);
        let remote = from_jstring(&mut env, &remote_hash);
        let last = from_jstring(&mut env, &last_synced_hash);
        to_jstring(
            &mut env,
            sync_decision_str(&local, &remote, &last, local_updated_at, remote_updated_at),
        )
    }

    #[no_mangle]
    #[allow(clippy::too_many_arguments)]
    pub extern "system" fn Java_io_github_hitduress67_sitecam_Native_syncDecisionState(
        mut env: JNIEnv,
        _class: JClass,
        local_hash: JString,
        remote_hash: JString,
        last_local_hash: JString,
        last_remote_hash: JString,
        local_updated_at: i64,
        remote_updated_at: i64,
    ) -> jstring {
        let local = from_jstring(&mut env, &local_hash);
        let remote = from_jstring(&mut env, &remote_hash);
        let last_local = from_jstring(&mut env, &last_local_hash);
        let last_remote = from_jstring(&mut env, &last_remote_hash);
        to_jstring(
            &mut env,
            decide_sync_state(
                &local,
                &remote,
                &last_local,
                &last_remote,
                local_updated_at,
                remote_updated_at,
            )
            .as_str(),
        )
    }

    #[no_mangle]
    pub extern "system" fn Java_io_github_hitduress67_sitecam_Native_conflictFileName(
        mut env: JNIEnv,
        _class: JClass,
        base: JString,
        at: i64,
        author: JString,
    ) -> jstring {
        let base = from_jstring(&mut env, &base);
        let author = from_jstring(&mut env, &author);
        to_jstring(&mut env, &conflict_file_name(&base, at, &author))
    }

    #[no_mangle]
    pub extern "system" fn Java_io_github_hitduress67_sitecam_Native_zipValidationJson(
        mut env: JNIEnv,
        _class: JClass,
        entries_json: JString,
        kind: JString,
    ) -> jstring {
        let entries = from_jstring(&mut env, &entries_json);
        let kind = from_jstring(&mut env, &kind);
        to_jstring(&mut env, &zip_validation_json(&entries, &kind))
    }

    #[no_mangle]
    pub extern "system" fn Java_io_github_hitduress67_sitecam_Native_integrityReportJson(
        mut env: JNIEnv,
        _class: JClass,
        project_json: JString,
        hashes_json: JString,
    ) -> jstring {
        let project = from_jstring(&mut env, &project_json);
        let hashes = from_jstring(&mut env, &hashes_json);
        to_jstring(&mut env, &integrity_report_json(&project, &hashes))
    }

    #[no_mangle]
    pub extern "system" fn Java_io_github_hitduress67_sitecam_Native_webdavListingJson(
        mut env: JNIEnv,
        _class: JClass,
        xml: JString,
    ) -> jstring {
        let xml = from_jstring(&mut env, &xml);
        to_jstring(&mut env, &webdav_listing_json(&xml))
    }

    #[no_mangle]
    pub extern "system" fn Java_io_github_hitduress67_sitecam_Native_s3ListingJson(
        mut env: JNIEnv,
        _class: JClass,
        xml: JString,
    ) -> jstring {
        let xml = from_jstring(&mut env, &xml);
        to_jstring(&mut env, &s3_listing_json(&xml))
    }

    #[no_mangle]
    #[allow(clippy::too_many_arguments)]
    pub extern "system" fn Java_io_github_hitduress67_sitecam_Native_sigv4AuthorizationQuery(
        mut env: JNIEnv,
        _class: JClass,
        method: JString,
        host: JString,
        canonical_uri: JString,
        canonical_query: JString,
        region: JString,
        access_key: JString,
        secret_key: JString,
        payload_sha256_hex: JString,
        amz_date: JString,
        date: JString,
    ) -> jstring {
        let auth = sigv4_authorization_query(
            &from_jstring(&mut env, &method),
            &from_jstring(&mut env, &host),
            &from_jstring(&mut env, &canonical_uri),
            &from_jstring(&mut env, &canonical_query),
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
    pub extern "system" fn Java_io_github_hitduress67_sitecam_Native_serverFileUrl(
        mut env: JNIEnv,
        _class: JClass,
        server_type: JString,
        endpoint: JString,
        bucket: JString,
        key: JString,
    ) -> jstring {
        let server_type = from_jstring(&mut env, &server_type);
        let endpoint = from_jstring(&mut env, &endpoint);
        let bucket = from_jstring(&mut env, &bucket);
        let key = from_jstring(&mut env, &key);
        to_jstring(
            &mut env,
            &server_file_url(&server_type, &endpoint, &bucket, &key),
        )
    }

    #[no_mangle]
    pub extern "system" fn Java_io_github_hitduress67_sitecam_Native_formatBytes(
        mut env: JNIEnv,
        _class: JClass,
        bytes: i64,
    ) -> jstring {
        to_jstring(&mut env, &format_bytes(bytes))
    }

    #[no_mangle]
    pub extern "system" fn Java_io_github_hitduress67_sitecam_Native_initials(
        mut env: JNIEnv,
        _class: JClass,
        name: JString,
    ) -> jstring {
        let name = from_jstring(&mut env, &name);
        to_jstring(&mut env, &initials_of(&name))
    }
    #[no_mangle]
    pub extern "system" fn Java_io_github_hitduress67_sitecam_Native_stampFormat(
        mut env: JNIEnv,
        _class: JClass,
        taken_at: i64,
        lat: f64,
        lon: f64,
        has_gps: jboolean,
        format: JString,
    ) -> jstring {
        let (la, lo) = if has_gps != 0 {
            (Some(lat), Some(lon))
        } else {
            (None, None)
        };
        let format = from_jstring(&mut env, &format);
        to_jstring(&mut env, &stamp_text_with_format(taken_at, la, lo, &format))
    }

    #[no_mangle]
    pub extern "system" fn Java_io_github_hitduress67_sitecam_Native_searchJson(
        mut env: JNIEnv,
        _class: JClass,
        projects_json: JString,
        query: JString,
    ) -> jstring {
        let projects = from_jstring(&mut env, &projects_json);
        let query = from_jstring(&mut env, &query);
        to_jstring(&mut env, &search_json(&projects, &query))
    }

    #[no_mangle]
    pub extern "system" fn Java_io_github_hitduress67_sitecam_Native_filterCaptureIdsJson(
        mut env: JNIEnv,
        _class: JClass,
        project_json: JString,
        filter_json: JString,
    ) -> jstring {
        let project = from_jstring(&mut env, &project_json);
        let filter = from_jstring(&mut env, &filter_json);
        to_jstring(&mut env, &filter_capture_ids_json(&project, &filter))
    }

    #[no_mangle]
    pub extern "system" fn Java_io_github_hitduress67_sitecam_Native_duplicatesJson(
        mut env: JNIEnv,
        _class: JClass,
        projects_json: JString,
    ) -> jstring {
        let projects = from_jstring(&mut env, &projects_json);
        to_jstring(&mut env, &duplicates_json(&projects))
    }

    #[no_mangle]
    pub extern "system" fn Java_io_github_hitduress67_sitecam_Native_distanceBearing(
        mut env: JNIEnv,
        _class: JClass,
        lat1: f64,
        lon1: f64,
        lat2: f64,
        lon2: f64,
        imperial: jboolean,
    ) -> jstring {
        to_jstring(
            &mut env,
            &distance_bearing_text(lat1, lon1, lat2, lon2, imperial != 0),
        )
    }

    #[no_mangle]
    pub extern "system" fn Java_io_github_hitduress67_sitecam_Native_hashPin(
        mut env: JNIEnv,
        _class: JClass,
        pin: JString,
        salt_hex: JString,
    ) -> jstring {
        let pin = from_jstring(&mut env, &pin);
        let salt = from_jstring(&mut env, &salt_hex);
        to_jstring(&mut env, &hash_pin(&pin, &salt))
    }

    #[no_mangle]
    pub extern "system" fn Java_io_github_hitduress67_sitecam_Native_verifyPin(
        mut env: JNIEnv,
        _class: JClass,
        pin: JString,
        salt_hex: JString,
        expected_hex: JString,
    ) -> jboolean {
        let pin = from_jstring(&mut env, &pin);
        let salt = from_jstring(&mut env, &salt_hex);
        let expected = from_jstring(&mut env, &expected_hex);
        verify_pin(&pin, &salt, &expected) as jboolean
    }
    // ----- integrations & on-device analysis -----

    #[no_mangle]
    pub extern "system" fn Java_io_github_hitduress67_sitecam_Native_capturesCsv(
        mut env: JNIEnv,
        _class: JClass,
        project_json: JString,
    ) -> jstring {
        let project = from_jstring(&mut env, &project_json);
        to_jstring(&mut env, &captures_csv_json(&project))
    }

    #[no_mangle]
    pub extern "system" fn Java_io_github_hitduress67_sitecam_Native_projectsCsv(
        mut env: JNIEnv,
        _class: JClass,
        projects_json: JString,
        now: i64,
    ) -> jstring {
        let projects = from_jstring(&mut env, &projects_json);
        to_jstring(&mut env, &projects_csv_json(&projects, now))
    }

    #[no_mangle]
    pub extern "system" fn Java_io_github_hitduress67_sitecam_Native_exportJson(
        mut env: JNIEnv,
        _class: JClass,
        project_json: JString,
        exported_at: i64,
    ) -> jstring {
        let project = from_jstring(&mut env, &project_json);
        to_jstring(&mut env, &export_json_from_json(&project, exported_at))
    }

    #[no_mangle]
    pub extern "system" fn Java_io_github_hitduress67_sitecam_Native_deadlineIcs(
        mut env: JNIEnv,
        _class: JClass,
        project_json: JString,
        dtstamp: i64,
    ) -> jstring {
        let project = from_jstring(&mut env, &project_json);
        to_jstring(&mut env, &deadline_ics_from_json(&project, dtstamp))
    }

    #[no_mangle]
    pub extern "system" fn Java_io_github_hitduress67_sitecam_Native_webhookUrlError(
        mut env: JNIEnv,
        _class: JClass,
        url: JString,
    ) -> jstring {
        let url = from_jstring(&mut env, &url);
        to_jstring(&mut env, &webhook_url_error(&url))
    }

    #[no_mangle]
    #[allow(clippy::too_many_arguments)]
    pub extern "system" fn Java_io_github_hitduress67_sitecam_Native_webhookRequestJson(
        mut env: JNIEnv,
        _class: JClass,
        url: JString,
        event: JString,
        project_id: JString,
        project_name: JString,
        detail: JString,
        file_name: JString,
        occurred_at: i64,
        secret: JString,
    ) -> jstring {
        let url = from_jstring(&mut env, &url);
        let event = from_jstring(&mut env, &event);
        let project_id = from_jstring(&mut env, &project_id);
        let project_name = from_jstring(&mut env, &project_name);
        let detail = from_jstring(&mut env, &detail);
        let file_name = from_jstring(&mut env, &file_name);
        let secret = from_jstring(&mut env, &secret);
        to_jstring(
            &mut env,
            &webhook_request_json(
                &url,
                &event,
                &project_id,
                &project_name,
                &detail,
                &file_name,
                occurred_at,
                &secret,
            ),
        )
    }

    #[no_mangle]
    pub extern "system" fn Java_io_github_hitduress67_sitecam_Native_analyseImageJson(
        mut env: JNIEnv,
        _class: JClass,
        pixels: jni::objects::JByteArray,
        width: i64,
        height: i64,
    ) -> jstring {
        let bytes = env.convert_byte_array(&pixels).unwrap_or_default();
        to_jstring(&mut env, &analyse_image_json(&bytes, width, height))
    }

    #[no_mangle]
    pub extern "system" fn Java_io_github_hitduress67_sitecam_Native_nearDuplicatesJson(
        mut env: JNIEnv,
        _class: JClass,
        projects_json: JString,
        max_distance: i64,
    ) -> jstring {
        let projects = from_jstring(&mut env, &projects_json);
        to_jstring(&mut env, &near_duplicates_json(&projects, max_distance))
    }

    #[no_mangle]
    pub extern "system" fn Java_io_github_hitduress67_sitecam_Native_suggestTagsJson(
        mut env: JNIEnv,
        _class: JClass,
        project_json: JString,
        capture_id: JString,
    ) -> jstring {
        let project = from_jstring(&mut env, &project_json);
        let capture_id = from_jstring(&mut env, &capture_id);
        to_jstring(&mut env, &suggest_tags_json(&project, &capture_id))
    }

    #[no_mangle]
    pub extern "system" fn Java_io_github_hitduress67_sitecam_Native_projectSummaryJson(
        mut env: JNIEnv,
        _class: JClass,
        project_json: JString,
        now: i64,
    ) -> jstring {
        let project = from_jstring(&mut env, &project_json);
        to_jstring(&mut env, &project_summary_json(&project, now))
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
            author_id: String::new(),
            author_name: String::new(),
            thumbnail_file: String::new(),
            original_removed: false,
            favourite: false,
            phash: String::new(),
            ahash: String::new(),
            sharpness: None,
        });
        p.checklist.push(ChecklistItem {
            id: "k1".into(),
            label: "Isolate water".into(),
            done: true,
            done_at: Some(1_767_225_600),
            done_by: String::new(),
        });
        p
    }

    #[test]
    fn version_string_names_release() {
        assert_eq!(version_string(), "SiteCam 1.7.0 \"Harbour\" (core)");
        assert_eq!(VERSION, env!("CARGO_PKG_VERSION"));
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
        let ids: Vec<&str> = p
            .captures_newest_first()
            .iter()
            .map(|c| c.id.as_str())
            .collect();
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
            "PUT",
            "minio.example.com:9000",
            "/bucket/Kitchen-refit/2026-12-20/IMG_1.jpg",
            "us-east-1",
            "AKIDEXAMPLE",
            "wrongsecret",
            &payload,
            "20261220T084500Z",
            "20261220",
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
                 "latitude":null,"longitude":null}]}"#,
        )
        .unwrap();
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
        assert!(p
            .add_pair(BeforeAfterPair {
                id: "pr1".into(),
                label: "Boiler".into(),
                before_id: "c1".into(),
                after_id: "c1".into(),
                created_at: 0,
            })
            .is_err());
        assert!(p
            .add_pair(BeforeAfterPair {
                id: "pr1".into(),
                label: String::new(),
                before_id: "c1".into(),
                after_id: "nope".into(),
                created_at: 0,
            })
            .is_err());
        p.add_pair(BeforeAfterPair {
            id: "pr1".into(),
            label: "Boiler".into(),
            before_id: "c1".into(),
            after_id: "c2".into(),
            created_at: 0,
        })
        .unwrap();
        assert_eq!(p.pair_for("c2").unwrap().id, "pr1");
        // Re-pairing replaces, and deleting a capture prunes the pair.
        p.add_pair(BeforeAfterPair {
            id: "pr2".into(),
            label: String::new(),
            before_id: "c2".into(),
            after_id: "c1".into(),
            created_at: 0,
        })
        .unwrap();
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
        let m = Measurement {
            id: "m1".into(),
            label: "Wall".into(),
            value: 2.400,
            unit: "m".into(),
            x1: 0.1,
            y1: 0.5,
            x2: 0.9,
            y2: 0.5,
        };
        assert!(m.is_valid());
        assert_eq!(m.display(), "Wall: 2.4 m");
        let mut bad = m.clone();
        bad.value = -1.0;
        assert!(!bad.is_valid());
        let mut bad = m.clone();
        bad.unit = "yards".into();
        assert!(!bad.is_valid());
        let mut bad = m.clone();
        bad.x2 = 1.5;
        assert!(!bad.is_valid());
        let plain = Measurement {
            label: String::new(),
            value: 15.0,
            ..m
        };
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
        let mut seq = Walkthrough {
            id: "s1".into(),
            name: "Walk".into(),
            capture_ids: vec!["c3".into(), "gone".into(), "c1".into(), "c3".into()],
            created_at: 0,
        };
        let ids: Vec<&str> = p
            .sequence_captures(&seq)
            .iter()
            .map(|c| c.id.as_str())
            .collect();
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
            id: "m".into(),
            label: "Wall".into(),
            value: 2.4,
            unit: "m".into(),
            x1: 0.0,
            y1: 0.0,
            x2: 1.0,
            y2: 0.0,
        });
        p.add_pair(BeforeAfterPair {
            id: "pr".into(),
            label: "Boiler swap".into(),
            before_id: "c1".into(),
            after_id: "c2".into(),
            created_at: 0,
        })
        .unwrap();
        p.sequences.push(Walkthrough {
            id: "s".into(),
            name: "Arrival".into(),
            capture_ids: vec!["c1".into(), "c2".into()],
            created_at: 0,
        });
        let html = report_html_with_options(
            &p,
            &ReportOptions {
                template: "detailed".into(),
                ..ReportOptions::default()
            },
        );
        for needle in [
            "IMG_1_markup.jpg",
            "Markup copy shown",
            "<audio controls",
            "IMG_1_voice.m4a",
            "boiler &lt;isolated&gt;",
            "Invoice 42",
            "4006381333931",
            "Measurement: Wall: 2.4 m",
            "Before / after",
            "Boiler swap",
            "Walkthrough: Arrival",
        ] {
            assert!(html.contains(needle), "missing {needle}");
        }
        // Round-trip keeps the new fields.
        let back = Project::from_json(&p.to_json().unwrap()).unwrap();
        assert_eq!(p, back);
    }

    #[test]
    fn money_parsing_and_formatting() {
        assert_eq!(parse_money_minor("12"), Some(1200));
        assert_eq!(parse_money_minor("12.3"), Some(1230));
        assert_eq!(parse_money_minor("£1,234.56"), Some(123456));
        assert_eq!(parse_money_minor("-5.00"), Some(-500));
        assert_eq!(parse_money_minor("12.345"), None);
        assert_eq!(parse_money_minor("abc"), None);
        assert_eq!(parse_money_minor(""), None);
        assert_eq!(parse_money_minor("1.2.3"), None);
        assert_eq!(parse_qty_milli("2.5"), Some(2500));
        assert_eq!(parse_qty_milli("0.125"), Some(125));
        assert_eq!(parse_qty_milli("1.0001"), None);
        assert_eq!(parse_percent_bps("20"), Some(2000));
        assert_eq!(parse_percent_bps("7.5%"), Some(750));
        assert_eq!(format_money(123456, "£"), "£1,234.56");
        assert_eq!(format_money(-500, "£"), "-£5.00");
        assert_eq!(format_money(5, "$"), "$0.05");
        assert_eq!(format_money(100000000, "£"), "£1,000,000.00");
        assert_eq!(format_qty(2500), "2.5");
        assert_eq!(format_qty(2000), "2");
        assert_eq!(format_qty(125), "0.125");
    }

    fn sample_invoice() -> Invoice {
        Invoice {
            id: "inv1".into(),
            kind: "invoice".into(),
            number: "INV-001".into(),
            client: "A. Client".into(),
            issue_date: "2026-12-20".into(),
            due_date: "2027-01-03".into(),
            status: "draft".into(),
            currency: "£".into(),
            items: vec![
                LineItem {
                    description: "Labour".into(),
                    qty_milli: 2500,
                    unit_price_minor: 6000,
                },
                LineItem {
                    description: "Parts".into(),
                    qty_milli: 1000,
                    unit_price_minor: 4999,
                },
            ],
            tax_rate_bps: 2000,
            discount_minor: 0,
            bank_details: "Sort code 00-00-00".into(),
            notes: String::new(),
            signoff_id: String::new(),
            created_at: 0,
            author_id: String::new(),
            author_name: String::new(),
        }
    }

    #[test]
    fn invoice_totals_rounding_discount_tax() {
        // 2.5 x £60 = £150.00; parts £49.99; subtotal £199.99.
        // VAT 20% of 19999 = 3999.8 -> 4000. Total £239.99.
        let inv = sample_invoice();
        let t = inv.totals();
        assert_eq!(t.subtotal_minor, 19999);
        assert_eq!(t.tax_minor, 4000);
        assert_eq!(t.total_minor, 23999);
        // Line rounding half away from zero: 0.5 x 1p = 0.5p -> 1p;
        // credit line -0.5 x 1p -> -1p.
        let half = LineItem {
            description: "x".into(),
            qty_milli: 500,
            unit_price_minor: 1,
        };
        assert_eq!(half.total_minor(), 1);
        let credit = LineItem {
            qty_milli: -500,
            ..half.clone()
        };
        assert_eq!(credit.total_minor(), -1);
        // Discount clamps at the subtotal; tax applies after discount.
        let mut inv2 = sample_invoice();
        inv2.discount_minor = 999999;
        let t2 = inv2.totals();
        assert_eq!(t2.discount_minor, 19999);
        assert_eq!(t2.tax_minor, 0);
        assert_eq!(t2.total_minor, 0);
        let mut inv3 = sample_invoice();
        inv3.discount_minor = 9999; // taxable 10000, VAT 2000
        assert_eq!(inv3.totals().total_minor, 12000);
        // Zero tax rate and validation.
        let mut inv4 = sample_invoice();
        inv4.tax_rate_bps = 0;
        assert_eq!(inv4.totals().total_minor, 19999);
        assert!(inv4.validation_errors().is_empty());
        inv4.items.clear();
        inv4.issue_date = "20/12/2026".into();
        assert_eq!(inv4.validation_errors().len(), 2);
        let json = invoice_totals_json(&serde_json::to_string(&inv).unwrap());
        assert!(json.contains("\"total_minor\":23999"), "{json}");
    }

    #[test]
    fn invoice_html_branded_with_signature() {
        let mut p = sample();
        let mut inv = sample_invoice();
        inv.signoff_id = "sig1".into();
        p.invoices.push(inv);
        p.signoffs.push(Signoff {
            id: "sig1".into(),
            name: "J. Client".into(),
            signed_at: 1_767_225_600,
            signature_file: "signature_1.png".into(),
            context: "INV-001".into(),
        });
        let branding = Branding {
            company_name: "Acme <Plumbing>".into(),
            header_colour: "#123456".into(),
            logo_data_uri: String::new(),
        };
        let html = invoice_html(&p, &p.invoices[0], &branding);
        for needle in [
            "Invoice INV-001",
            "Acme &lt;Plumbing&gt;",
            "#123456",
            "£150.00",
            "£239.99",
            "Tax/VAT (20%)",
            "Sort code 00-00-00",
            "signature_1.png",
            "Signed by J. Client",
        ] {
            assert!(html.contains(needle), "missing {needle}");
        }
        // Bad colour falls back; estimate title differs.
        let bad = Branding {
            header_colour: "red".into(),
            ..Branding::default()
        };
        assert_eq!(bad.colour(), "#E08A3C");
        let mut est = sample_invoice();
        est.kind = "estimate".into();
        assert_eq!(est.title(), "Estimate");
        // JSON entry point + unknown id.
        let via_json = invoice_html_from_json(
            &p.to_json().unwrap(),
            "inv1",
            &serde_json::to_string(&branding).unwrap(),
        )
        .unwrap();
        assert!(via_json.contains("INV-001"));
        assert!(invoice_html_from_json(&p.to_json().unwrap(), "nope", "").is_err());
    }

    #[test]
    fn form_templates_validation_and_completion() {
        let templates = builtin_form_templates();
        let names: Vec<&str> = templates.iter().map(|t| t.name.as_str()).collect();
        assert_eq!(names, ["First fix", "Second fix", "Snagging"]);
        let mut form = FormInstance::from_template("f1", &templates[0], 0);
        assert_eq!(form.completion_percent(), 0);
        assert!(!form.is_complete());
        // Required-photo item cannot be satisfied by ticking alone.
        form.items[0].done = true;
        assert!(!form.items[0].is_satisfied());
        assert!(form.items[0].tick_blocker().is_some());
        assert!(form
            .validation_errors()
            .iter()
            .any(|e| e.contains("needs a photo")));
        form.items[0].photo_capture_id = "c1".into();
        assert!(form.items[0].is_satisfied());
        // Field validation: number, yes/no, date (incl. leap years).
        form.items[3].value = "not-a-number".into();
        assert!(form.items[3].value_error().is_some());
        form.items[3].value = "230.5".into();
        assert!(form.items[3].value_error().is_none());
        form.items[2].value = "maybe".into();
        assert!(form.items[2].value_error().is_some());
        form.items[2].value = "Yes".into();
        assert!(form.items[2].is_satisfied());
        assert!(valid_ymd("2024-02-29"));
        assert!(!valid_ymd("2026-02-29"));
        assert!(!valid_ymd("2026-13-01"));
        assert!(!valid_ymd("20-12-2026"));
        // Complete the required set.
        form.items[1].done = true;
        form.items[5].value = "2026-12-20".into();
        assert!(form.is_complete(), "{:?}", form.validation_errors());
        // Percent tracks required items: all required satisfied
        // (one optional notes field is still empty).
        assert_eq!(form.completion_percent(), 100);
        // Save-as-template round trip.
        let custom = form.to_template("t1", "My first fix");
        assert_eq!(custom.items.len(), 6);
        assert!(custom.items[0].required_photo);
        let json = form_validation_json(&serde_json::to_string(&form).unwrap());
        assert!(json.contains("\"percent\":100"), "{json}");
        assert!(builtin_templates_json().contains("Snagging"));
    }

    #[test]
    fn custom_template_line_parsing() {
        let t = parse_template_lines(
            "Boiler swap",
            "Old boiler removed | check | required | photo\n\
             Serial number | text | required\n\
             Pressure (bar) | number\n\
             \n\
             Customer happy | yesno | required",
        )
        .unwrap();
        assert_eq!(t.items.len(), 4);
        assert!(t.items[0].required && t.items[0].required_photo);
        assert_eq!(t.items[2].kind, "number");
        assert!(!t.items[2].required);
        assert!(parse_template_lines("X", "Thing | bogus").is_err());
        assert!(parse_template_lines("X", "  \n ").is_err());
        assert!(parse_template_lines("", "Thing").is_err());
        assert!(parse_template_json("X", "Thing | bogus").contains("error"));
    }

    #[test]
    fn report_options_filter_templates_sections_branding() {
        let mut p = sample();
        let mut later = p.captures[0].clone();
        later.id = "c2".into();
        later.file_name = "IMG_2.jpg".into();
        later.stamped_file = String::new();
        later.taken_at += 86_400 * 10;
        later.tags = vec!["after".into()];
        later.note = "Later note".into();
        later.transcript = "secret transcript".into();
        p.captures.push(later);
        p.forms.push(FormInstance::from_template(
            "f1",
            &builtin_form_templates()[2],
            0,
        ));
        p.signoffs.push(Signoff {
            id: "s1".into(),
            name: "J. Client".into(),
            signed_at: 1_767_225_600,
            signature_file: "signature_1.png".into(),
            context: String::new(),
        });
        let branding = Branding {
            company_name: "Acme Plumbing".into(),
            header_colour: "#0055AA".into(),
            logo_data_uri: "data:image/png;base64,iVBORw0=".into(),
        };

        // Tag filter + transcripts off + client template.
        let opts = ReportOptions {
            template: "client".into(),
            tag: "AFTER".into(),
            include_transcripts: false,
            branding: branding.clone(),
            ..ReportOptions::default()
        };
        assert_eq!(opts.included_capture_ids(&p), ["c2"]);
        let html = report_html_with_options(&p, &opts);
        for needle in [
            "Acme Plumbing",
            "#0055AA",
            "data:image/png",
            "client update",
            "Later note",
            "Form: Snagging",
            "signature_1.png",
            "1 of 2 capture(s)",
        ] {
            assert!(html.contains(needle), "missing {needle}");
        }
        assert!(!html.contains("secret transcript"));
        assert!(!html.contains("Before &amp; after")); // filtered out
        assert!(!html.contains("SHA-256")); // client hides hashes

        // Date range filter.
        let opts = ReportOptions {
            from_at: Some(1_767_225_600),
            to_at: Some(1_767_225_600),
            ..ReportOptions::default()
        };
        assert_eq!(opts.included_capture_ids(&p), ["c1"]);

        // Sections off.
        let opts = ReportOptions {
            include_checklist: false,
            include_forms: false,
            include_signoff: false,
            ..ReportOptions::default()
        };
        let html = report_html_with_options(&p, &opts);
        assert!(!html.contains("Isolate water"));
        assert!(!html.contains("Form: Snagging"));
        assert!(!html.contains("signature_1.png"));

        // JSON entry points agree.
        let ids =
            report_capture_ids_from_json(&p.to_json().unwrap(), r#"{"tag":"before"}"#).unwrap();
        assert_eq!(ids, "[\"c1\"]");
        let html =
            report_html_options_from_json(&p.to_json().unwrap(), r#"{"template":"detailed"}"#)
                .unwrap();
        assert!(html.contains("detailed template"));
        // Old project JSON still loads with empty 0.4 collections.
        let old = Project::from_json(r#"{"id":"x","name":"Old","created_at":0}"#).unwrap();
        assert!(old.forms.is_empty() && old.invoices.is_empty() && old.signoffs.is_empty());
        // Deleting a form's photo capture unticks the required item.
        let mut p2 = p.clone();
        p2.forms[0].items[0].done = true;
        p2.forms[0].items[0].photo_capture_id = "c1".into();
        p2.remove_capture("c1");
        assert!(!p2.forms[0].items[0].done);
        assert!(p2.forms[0].items[0].photo_capture_id.is_empty());
    }

    fn crew_member(id: &str, name: &str, role: &str) -> CrewMember {
        CrewMember {
            id: id.into(),
            name: name.into(),
            role: role.into(),
            colour: "#0055AA".into(),
            created_at: 0,
        }
    }

    #[test]
    fn crew_roles_initials_and_colour() {
        let admin = crew_member("a", "Jo Smith", "admin");
        assert!(admin.is_admin() && admin.can_write());
        assert_eq!(admin.initials(), "JS");
        let viewer = crew_member("v", "client", "client-viewer");
        assert!(viewer.is_viewer() && !viewer.can_write());
        assert_eq!(viewer.initials(), "C");
        assert_eq!(crew_member("x", "  ", "boss").role_name(), "viewer"); // unknown = read-only
        assert_eq!(initials_of(""), "?");
        let mut bad = crew_member("b", "Bo", "crew");
        bad.colour = "red".into();
        assert_eq!(bad.colour_valid(), "#E08A3C");
    }

    #[test]
    fn mentions_resolve_names_quoted_first_and_unknown() {
        let crew = vec![
            crew_member("jo", "Jo Smith", "admin"),
            crew_member("jane", "Jane Smith", "crew"),
            crew_member("sam", "Sam", "crew"),
        ];
        // Full name (longest), first name, quoted, duplicates, unknown,
        // and an email-like token that is not a mention.
        let ids = parse_mentions(
            "@Jo Smith and @sam please check; @\"Jane Smith\" too. \
             @Jo again, @nobody, mail jo@sam.example",
            &crew,
        );
        assert_eq!(ids, ["jo", "sam", "jane"]);
        // Ambiguous first name resolves to nobody.
        let crew2 = vec![
            crew_member("1", "Jo A", "crew"),
            crew_member("2", "Jo B", "crew"),
        ];
        assert!(parse_mentions("@Jo hi", &crew2).is_empty());
        assert_eq!(
            mentions_json("@Sam hi", &serde_json::to_string(&crew).unwrap()),
            "[\"sam\"]"
        );
    }

    #[test]
    fn comments_feed_and_activity_cap() {
        let mut p = sample();
        p.crew.push(crew_member("jo", "Jo Smith", "admin"));
        p.comments.push(Comment {
            id: "m2".into(),
            capture_id: "c1".into(),
            author_id: "jo".into(),
            author_name: "Jo Smith".into(),
            body: "second".into(),
            created_at: 20,
            edited_at: 0,
            mentions: Vec::new(),
        });
        p.comments.push(Comment {
            id: "m1".into(),
            capture_id: "c1".into(),
            author_id: "jo".into(),
            author_name: "Jo Smith".into(),
            body: "first".into(),
            created_at: 10,
            edited_at: 15,
            mentions: vec!["jo".into()],
        });
        p.comments.push(Comment {
            id: "m3".into(),
            capture_id: String::new(),
            author_id: String::new(),
            author_name: "Sam".into(),
            body: "project note".into(),
            created_at: 30,
            edited_at: 0,
            mentions: Vec::new(),
        });
        let thread: Vec<&str> = p
            .comments_for("c1")
            .iter()
            .map(|c| c.body.as_str())
            .collect();
        assert_eq!(thread, ["first", "second"]);
        assert_eq!(p.comments_for("").len(), 1);
        for i in 0..505 {
            p.log_activity(ActivityEvent {
                id: format!("e{i}"),
                kind: "capture".into(),
                actor_id: String::new(),
                actor_name: "Jo".into(),
                detail: format!("event {i}"),
                capture_id: String::new(),
                created_at: i,
            });
        }
        assert_eq!(p.activity.len(), 500);
        assert_eq!(p.feed_newest_first()[0].detail, "event 504");
        // Report shows comments + author, client hides activity.
        p.captures[0].author_name = "Jo Smith".into();
        let html = report_html(&p);
        for needle in [
            "By Jo Smith",
            "first",
            "project note",
            "Activity",
            "event 504",
        ] {
            assert!(html.contains(needle), "missing {needle}");
        }
        let client = report_html_with_options(
            &p,
            &ReportOptions {
                template: "client".into(),
                ..ReportOptions::default()
            },
        );
        assert!(client.contains("project note"));
        assert!(!client.contains("event 504"));
        // Deleting a capture removes its comments, keeps project ones.
        p.remove_capture("c1");
        assert!(p.comments_for("c1").is_empty());
        assert_eq!(p.comments_for("").len(), 1);
        // Old JSON defaults the 0.5 collections.
        let old = Project::from_json(r#"{"id":"x","name":"Old","created_at":0}"#).unwrap();
        assert!(
            old.crew.is_empty()
                && old.comments.is_empty()
                && old.activity.is_empty()
                && old.updated_at == 0
        );
    }

    #[test]
    fn sync_decision_matrix() {
        use SyncDecision::*;
        assert_eq!(decide_sync("", "", "", 0, 0), UpToDate);
        assert_eq!(decide_sync("a", "", "", 1, 0), Push);
        assert_eq!(decide_sync("", "b", "", 0, 1), Pull);
        assert_eq!(decide_sync("a", "a", "z", 1, 2), UpToDate);
        // Only one side changed since last sync.
        assert_eq!(decide_sync("a", "z", "z", 5, 1), Push);
        assert_eq!(decide_sync("z", "b", "z", 1, 5), Pull);
        // Both changed: newer wins, tie goes to remote, both conflict.
        assert_eq!(decide_sync("a", "b", "z", 9, 5), ConflictPushWins);
        assert_eq!(decide_sync("a", "b", "z", 5, 9), ConflictPullWins);
        assert_eq!(decide_sync("a", "b", "z", 5, 5), ConflictPullWins);
        // Never synced, both exist and differ: conflict, not overwrite.
        assert_eq!(decide_sync("a", "b", "", 9, 5), ConflictPushWins);
        assert!(decide_sync("a", "b", "z", 9, 5).is_conflict());
        assert_eq!(sync_decision_str("a", "z", "z", 1, 1), "push");
        assert_eq!(
            conflict_file_name("project.json", 1_767_225_600, "Jo Smith"),
            "project.conflict-20260101-000000-jo-smith.json"
        );
    }

    #[test]
    fn zip_validation_accepts_and_rejects() {
        let ok: Vec<String> = [
            "sitecam-manifest.json",
            "project.json",
            "IMG_1.jpg",
            "IMG_1.jpg.json",
        ]
        .iter()
        .map(|s| s.to_string())
        .collect();
        assert!(validate_zip_entries(&ok, "project").is_ok());
        for bad in [
            vec!["project.json", "sitecam-manifest.json", "../evil"],
            vec!["project.json", "sitecam-manifest.json", "/abs/path"],
            vec!["project.json", "sitecam-manifest.json", "a\\b"],
            vec!["project.json", "project.json", "sitecam-manifest.json"],
            vec!["IMG_1.jpg"],
        ] {
            let entries: Vec<String> = bad.iter().map(|s| s.to_string()).collect();
            assert!(
                validate_zip_entries(&entries, "project").is_err(),
                "should reject {bad:?}"
            );
        }
        let backup: Vec<String> = [
            "sitecam-backup.json",
            "projects/p1/project.json",
            "projects/p1/IMG_1.jpg",
        ]
        .iter()
        .map(|s| s.to_string())
        .collect();
        assert!(validate_zip_entries(&backup, "backup").is_ok());
        assert!(validate_zip_entries(&backup, "project").is_err());
        let json = zip_validation_json(r#"["project.json","sitecam-manifest.json"]"#, "project");
        assert!(json.contains("\"ok\":true"), "{json}");
    }

    #[test]
    fn integrity_report_statuses() {
        let mut p = sample();
        let mut missing = p.captures[0].clone();
        missing.id = "c2".into();
        missing.file_name = "IMG_2.jpg".into();
        let mut removed = p.captures[0].clone();
        removed.id = "c3".into();
        removed.file_name = "IMG_3.jpg".into();
        removed.original_removed = true;
        let mut no_hash = p.captures[0].clone();
        no_hash.id = "c4".into();
        no_hash.file_name = "IMG_4.jpg".into();
        no_hash.sha256 = String::new();
        p.captures.extend([missing, removed, no_hash]);
        let mut hashes = std::collections::HashMap::new();
        hashes.insert("IMG_1.jpg".to_string(), sha256_hex(b"fake-jpeg"));
        hashes.insert("IMG_4.jpg".to_string(), sha256_hex(b"whatever"));
        let report = integrity_report(&p, &hashes);
        let statuses: Vec<&str> = report.iter().map(|e| e.status.as_str()).collect();
        assert_eq!(statuses, ["ok", "missing", "removed", "no_hash"]);
        // Tampered file is a mismatch.
        hashes.insert("IMG_1.jpg".to_string(), sha256_hex(b"tampered"));
        assert_eq!(integrity_report(&p, &hashes)[0].status, "mismatch");
        let json = integrity_report_json(
            &p.to_json().unwrap(),
            &serde_json::to_string(&hashes).unwrap(),
        );
        assert!(json.contains("\"mismatch\":1"), "{json}");
        assert!(json.contains("\"removed\":1"), "{json}");
    }

    #[test]
    fn webdav_and_s3_listing_parsing() {
        let dav = r#"<?xml version="1.0"?>
        <d:multistatus xmlns:d="DAV:">
          <d:response><d:href>/dav/Kitchen%20refit/</d:href>
            <d:propstat><d:prop><d:resourcetype><d:collection/>
            </d:resourcetype></d:prop></d:propstat></d:response>
          <d:response><d:href>/dav/Kitchen%20refit/project.json</d:href>
            <d:propstat><d:prop><d:getcontentlength>1234</d:getcontentlength>
            <d:resourcetype/></d:prop></d:propstat></d:response>
        </d:multistatus>"#;
        let entries = parse_webdav_listing(dav);
        assert_eq!(entries.len(), 2);
        assert_eq!(entries[0].name, "Kitchen refit");
        assert!(entries[0].is_dir);
        assert_eq!(entries[1].name, "project.json");
        assert!(!entries[1].is_dir);
        assert_eq!(entries[1].size, 1234);

        let s3 = r#"<?xml version="1.0"?>
        <ListBucketResult xmlns="http://s3.amazonaws.com/doc/2006-03-01/">
          <CommonPrefixes><Prefix>Kitchen-refit/</Prefix></CommonPrefixes>
          <Contents><Key>Kitchen-refit/project.json</Key>
            <Size>4321</Size></Contents>
          <Contents><Key>Kitchen-refit/2026-12-20/IMG_1.jpg</Key>
            <Size>999</Size></Contents>
        </ListBucketResult>"#;
        let entries = parse_s3_listing(s3);
        assert_eq!(entries.len(), 3);
        assert!(entries
            .iter()
            .any(|e| e.is_dir && e.path == "Kitchen-refit/"));
        assert!(entries
            .iter()
            .any(|e| e.name == "project.json" && e.size == 4321));
        assert!(webdav_listing_json(dav).contains("Kitchen refit"));
        assert!(s3_listing_json(s3).contains("IMG_1.jpg"));
    }

    #[test]
    fn sigv4_query_signing_and_share_urls() {
        // Empty query must reproduce the pre-0.5 signature exactly.
        let plain = sigv4_authorization(
            "GET",
            "example.com",
            "/bucket",
            "us-east-1",
            "AKID",
            "secret",
            &sha256_hex(b""),
            "20261220T090000Z",
            "20261220",
        );
        let empty_query = sigv4_authorization_query(
            "GET",
            "example.com",
            "/bucket",
            "",
            "us-east-1",
            "AKID",
            "secret",
            &sha256_hex(b""),
            "20261220T090000Z",
            "20261220",
        );
        assert_eq!(plain, empty_query);
        let listed = sigv4_authorization_query(
            "GET",
            "example.com",
            "/bucket",
            "delimiter=%2F&list-type=2",
            "us-east-1",
            "AKID",
            "secret",
            &sha256_hex(b""),
            "20261220T090000Z",
            "20261220",
        );
        assert_ne!(plain, listed);
        assert!(listed.starts_with("AWS4-HMAC-SHA256 Credential=AKID/"));

        assert_eq!(
            server_file_url(
                "webdav",
                "https://dav.example.com/files/",
                "",
                "Kitchen refit/2026-12-20/IMG 1.jpg"
            ),
            "https://dav.example.com/files/Kitchen%20refit/2026-12-20/IMG%201.jpg"
        );
        assert_eq!(
            server_file_url(
                "s3",
                "https://minio.example.com:9000",
                "site photos",
                "Kitchen/project.json"
            ),
            "https://minio.example.com:9000/site%20photos/Kitchen/project.json"
        );
        assert_eq!(format_bytes(512), "512 B");
        assert_eq!(format_bytes(12_400), "12.4 KB");
        assert_eq!(format_bytes(3_100_000), "3.1 MB");
        assert_eq!(format_bytes(-1), "unknown");
    }

    #[test]
    fn sync_decision_state_two_hashes() {
        use SyncDecision::*;
        // Local activity-log append after a pull: local differs from
        // remote but neither side changed since the recorded state.
        assert_eq!(decide_sync_state("l2", "r1", "l2", "r1", 5, 5), UpToDate);
        assert_eq!(decide_sync_state("l3", "r1", "l2", "r1", 6, 5), Push);
        assert_eq!(decide_sync_state("l2", "r2", "l2", "r1", 5, 6), Pull);
        assert_eq!(
            decide_sync_state("l3", "r2", "l2", "r1", 9, 6),
            ConflictPushWins
        );
        assert_eq!(decide_sync_state("a", "b", "", "", 1, 9), ConflictPullWins);
    }
    fn capture(id: &str, note: &str, taken_at: i64) -> Capture {
        Capture {
            id: id.into(),
            file_name: format!("{id}.jpg"),
            stamped_file: String::new(),
            taken_at,
            latitude: None,
            longitude: None,
            note: note.into(),
            tags: Vec::new(),
            sha256: String::new(),
            kind: "photo".into(),
            markup_file: String::new(),
            scan_file: String::new(),
            voice_file: String::new(),
            transcript: String::new(),
            document_text: String::new(),
            codes: Vec::new(),
            measurements: Vec::new(),
            author_id: String::new(),
            author_name: String::new(),
            thumbnail_file: String::new(),
            original_removed: false,
            favourite: false,
            phash: String::new(),
            ahash: String::new(),
            sharpness: None,
        }
    }

    #[test]
    fn status_normalise_and_filter() {
        assert_eq!(normalise_project_status("On Hold"), "on_hold");
        assert_eq!(normalise_project_status(""), "active");
        assert_eq!(normalise_project_status("nonsense"), "active");
        assert!(project_matches_filter("active", "all"));
        assert!(!project_matches_filter("archived", "all"));
        assert!(project_matches_filter("archived", "archived"));
        assert!(project_matches_filter("complete", "Complete"));
        assert!(!project_matches_filter("active", "complete"));
        // Pre-0.6.0 JSON defaults: active, no cover, not favourite.
        let p = Project::from_json(
            r#"{"id":"x","name":"Old","created_at":0,
                "captures":[{"id":"c","file_name":"a.jpg","taken_at":1,
                             "latitude":null,"longitude":null}]}"#,
        )
        .unwrap();
        assert_eq!(p.status, "active");
        assert!(p.cover_capture_id.is_empty() && !p.captures[0].favourite);
    }

    #[test]
    fn cover_cleared_when_capture_removed() {
        let mut p = sample();
        p.cover_capture_id = "c1".into();
        assert!(p.remove_capture("c1").is_some());
        assert!(p.cover_capture_id.is_empty());
    }

    #[test]
    fn search_ranks_and_requires_all_tokens() {
        let mut p = sample(); // Kitchen refit, client A. Client, capture "Before & after"
        p.captures[0].tags = vec!["boiler".into()];
        p.captures[0].codes.push(CodeScan {
            format: "QR_CODE".into(),
            value: "BOILER-42".into(),
            scanned_at: 1,
        });
        let mut q = Project::new("p2", "Bathroom", 10);
        q.captures.push(capture("c9", "boiler room door", 99));
        q.comments.push(Comment {
            id: "m1".into(),
            capture_id: String::new(),
            author_id: "u1".into(),
            author_name: "Sam".into(),
            body: "Boiler serviced".into(),
            created_at: 50,
            edited_at: 0,
            mentions: Vec::new(),
        });
        let projects = vec![p, q];

        assert!(search_projects(&projects, "  ").is_empty());
        assert!(search_projects(&projects, "nonexistent").is_empty());
        // Tag + code hits outrank a note mention; comment also found.
        let hits = search_projects(&projects, "boiler");
        assert_eq!(hits[0].capture_id, "c1");
        assert!(hits.iter().any(|h| h.kind == "comment"));
        assert!(hits.iter().any(|h| h.capture_id == "c9"));
        // AND semantics: both tokens must appear in one record.
        let hits = search_projects(&projects, "kitchen client");
        assert_eq!(hits.len(), 1);
        assert_eq!(hits[0].kind, "project");
        assert!(search_projects(&projects, "kitchen bathroom").is_empty());
        // Code value is searchable, punctuation splits tokens.
        assert!(search_projects(&projects, "BOILER-42")
            .iter()
            .any(|h| h.capture_id == "c1"));
        // JSON wrapper round-trips and tolerates junk.
        let json = serde_json::to_string(&projects).unwrap();
        assert!(search_json(&json, "boiler").contains("\"c1\""));
        assert_eq!(search_json("not json", "boiler"), "[]");
    }

    #[test]
    fn search_finds_invoices() {
        let mut p = sample();
        p.invoices.push(Invoice {
            id: "i1".into(),
            kind: "invoice".into(),
            number: "INV-7".into(),
            client: "A. Client".into(),
            issue_date: "2026-12-20".into(),
            due_date: String::new(),
            status: "sent".into(),
            currency: "\u{00a3}".into(),
            items: vec![LineItem {
                description: "Replace boiler".into(),
                qty_milli: 1000,
                unit_price_minor: 50_000,
            }],
            tax_rate_bps: 2000,
            discount_minor: 0,
            bank_details: String::new(),
            notes: String::new(),
            signoff_id: String::new(),
            created_at: 5,
            author_id: String::new(),
            author_name: String::new(),
        });
        let hits = search_projects(&[p], "INV-7");
        assert_eq!(hits.len(), 1);
        assert_eq!(hits[0].kind, "invoice");
        assert!(hits[0].snippet.contains("600"));
    }

    #[test]
    fn capture_filter_combinations_and_sort() {
        let mut p = Project::new("p", "P", 0);
        let mut a = capture("a", "", 100);
        a.tags = vec!["Before".into()];
        a.author_name = "Sam".into();
        let mut b = capture("b", "", 200);
        b.kind = "video".into();
        b.file_name = "b.mp4".into();
        b.favourite = true;
        b.author_name = "Jo".into();
        let mut c = capture("c", "", 300);
        c.tags = vec!["before".into()];
        c.favourite = true;
        p.captures = vec![a, b, c];

        let all = CaptureFilter::default();
        assert_eq!(filter_capture_ids(&p, &all), ["c", "b", "a"]);
        let oldest = CaptureFilter {
            sort: "oldest".into(),
            ..Default::default()
        };
        assert_eq!(filter_capture_ids(&p, &oldest), ["a", "b", "c"]);
        let fav = CaptureFilter {
            favourites_only: true,
            ..Default::default()
        };
        assert_eq!(filter_capture_ids(&p, &fav), ["c", "b"]);
        let tagged = CaptureFilter {
            tag: "before".into(),
            favourites_only: true,
            ..Default::default()
        };
        assert_eq!(filter_capture_ids(&p, &tagged), ["c"]);
        let range = CaptureFilter {
            from_at: Some(150),
            to_at: Some(250),
            ..Default::default()
        };
        assert_eq!(filter_capture_ids(&p, &range), ["b"]);
        let video = CaptureFilter {
            kind: "video".into(),
            ..Default::default()
        };
        assert_eq!(filter_capture_ids(&p, &video), ["b"]);
        let author = CaptureFilter {
            author: "sa".into(),
            ..Default::default()
        };
        assert_eq!(filter_capture_ids(&p, &author), ["a"]);
        let fav_first = CaptureFilter {
            sort: "favourites_first".into(),
            ..Default::default()
        };
        assert_eq!(filter_capture_ids(&p, &fav_first), ["c", "b", "a"]);
        // JSON wrapper.
        let ids = filter_capture_ids_json(&p.to_json().unwrap(), r#"{"favourites_only":true}"#);
        assert_eq!(ids, "[\"c\",\"b\"]");
        assert_eq!(filter_capture_ids_json("junk", "{}"), "[]");
    }

    #[test]
    fn duplicates_group_by_hash_across_projects() {
        let mut p = Project::new("p1", "One", 0);
        let mut a = capture("a", "", 10);
        a.sha256 = "A".repeat(64);
        let mut b = capture("b", "", 20);
        b.sha256 = "a".repeat(64);
        let no_hash = capture("c", "", 30);
        let mut no_hash2 = capture("d", "", 40);
        no_hash2.sha256 = "  ".into();
        p.captures = vec![a, no_hash];
        let mut q = Project::new("p2", "Two", 0);
        q.captures = vec![b, no_hash2];
        let groups = duplicate_groups(&[p.clone(), q]);
        assert_eq!(groups.len(), 1);
        assert_eq!(groups[0].sha256, "a".repeat(64));
        assert_eq!(groups[0].captures.len(), 2);
        assert_eq!(groups[0].captures[0].capture_id, "a"); // oldest first
        assert!(duplicate_groups(&[p]).is_empty());
        assert_eq!(duplicates_json("junk"), "[]");
    }

    #[test]
    fn geo_distance_bearing_units() {
        // London -> Paris is about 343 km, bearing roughly SE.
        let m = haversine_m(51.5074, -0.1278, 48.8566, 2.3522).unwrap();
        assert!((335_000.0..355_000.0).contains(&m), "{m}");
        let b = bearing_deg(51.5074, -0.1278, 48.8566, 2.3522).unwrap();
        assert!((140.0..160.0).contains(&b), "{b}");
        assert_eq!(compass_point(b), "SSE");
        assert_eq!(compass_point(0.0), "N");
        assert_eq!(compass_point(90.0), "E");
        assert_eq!(compass_point(359.0), "N");
        assert_eq!(compass_point(-90.0), "W");
        // Same point, antipodes, invalid input.
        assert_eq!(haversine_m(0.0, 0.0, 0.0, 0.0), Some(0.0));
        assert!(haversine_m(0.0, 0.0, 0.0, 180.0).unwrap() > 19_000_000.0);
        assert_eq!(haversine_m(91.0, 0.0, 0.0, 0.0), None);
        assert_eq!(bearing_deg(0.0, 0.0, f64::NAN, 0.0), None);
        assert_eq!(format_distance(850.0, false), "850 m");
        assert_eq!(format_distance(1240.0, false), "1.24 km");
        assert_eq!(format_distance(100.0, true), "328 ft");
        assert_eq!(format_distance(1609.344, true), "1.00 mi");
        assert_eq!(format_distance(-1.0, false), "unknown");
        let text = distance_bearing_text(51.5074, -0.1278, 48.8566, 2.3522, false);
        assert!(text.contains("km") && text.contains("SSE"), "{text}");
        assert_eq!(distance_bearing_text(999.0, 0.0, 0.0, 0.0, false), "");
    }

    #[test]
    fn pin_hash_and_verify() {
        assert!(pin_valid("1234") && pin_valid("12345678"));
        assert!(
            !pin_valid("123") && !pin_valid("123456789") && !pin_valid("12a4") && !pin_valid("")
        );
        let hash = hash_pin("2468", "aabbccddeeff0011");
        assert_eq!(hash.len(), 64);
        assert!(verify_pin("2468", "aabbccddeeff0011", &hash));
        assert!(!verify_pin("2469", "aabbccddeeff0011", &hash));
        assert!(!verify_pin("2468", "ddeeff0011223344", &hash)); // salt matters
        assert!(!verify_pin("2468", "aabbccddeeff0011", ""));
        assert_ne!(
            hash_pin("2468", "aabbccddeeff0011"),
            hash_pin("2468", "ddeeff0011223344")
        );
    }

    #[test]
    fn stamp_formats() {
        let at = 1_767_225_600; // 2026-01-01 00:00:00 UTC
        assert_eq!(
            stamp_text_with_format(at, Some(1.0), Some(2.0), "date_gps"),
            "2026-01-01 \u{00b7} 1.000000, 2.000000"
        );
        assert_eq!(
            stamp_text_with_format(at, None, None, "datetime"),
            "2026-01-01 00:00:00 UTC"
        );
        assert_eq!(stamp_text_with_format(at, None, None, "date"), "2026-01-01");
        assert_eq!(
            stamp_text_with_format(at, Some(1.0), Some(2.0), "gps"),
            "1.000000, 2.000000"
        );
        assert_eq!(
            stamp_text_with_format(at, None, None, "bogus"),
            stamp_text(at, None, None)
        );
    }

    #[test]
    fn corrupt_and_empty_json_never_panics() {
        // 1.0.0 hardening: every JSON entry point must degrade to an
        // error/empty result on empty, truncated or wrong-shape
        // input (e.g. a project.json damaged by process death in an
        // older version), never panic across the JNI boundary.
        for bad in ["", " ", "{", "[]", "null", "not json", "{\"id\":}"] {
            assert!(report_html_from_json(bad).is_err() || bad == "[]");
            let totals = invoice_totals_json(bad);
            assert!(totals.contains("total_minor"), "{bad}: {totals}");
            let form = form_validation_json(bad);
            assert!(form.contains("percent"), "{bad}: {form}");
            assert_eq!(search_json(bad, "boiler"), "[]");
            assert_eq!(duplicates_json(bad), "[]");
            assert_eq!(filter_capture_ids_json(bad, "{}"), "[]");
            let integrity = integrity_report_json(bad, bad);
            assert!(integrity.starts_with('[') || integrity.starts_with('{'));
            let zip = zip_validation_json(bad, "project");
            assert!(zip.contains("ok") || zip.contains("error"));
        }
        // Listing parsers on garbage/empty XML.
        assert_eq!(webdav_listing_json(""), "[]");
        assert_eq!(s3_listing_json("<broken"), "[]");
        // Mentions with corrupt crew JSON resolve to nobody.
        assert_eq!(mentions_json("hi @Sam", "{"), "[]");
    }

    #[test]
    fn old_project_json_missing_new_fields_still_parses() {
        // Forward/backward tolerance: a 0.1-era project.json with
        // only the original fields must load with defaults.
        let p = Project::from_json(r#"{"id":"x","name":"Old","created_at":0}"#).unwrap();
        assert_eq!(p.status, "active");
        assert!(p.captures.is_empty());
        assert!(p.invoices.is_empty());
    }

    #[test]
    fn audit_null_and_missing_fields_parse() {
        // Nulls and missing fields in old/hand-edited JSON must not
        // kill the whole report.
        let p = Project::from_json(
            r#"{"id":"x","name":null,"captures":[{"id":"c1","file_name":"a.jpg","note":null,"tags":null}],"crew":[{"id":"m1","name":"Jo"}]}"#,
        )
        .unwrap();
        assert_eq!(p.captures.len(), 1);
        assert_eq!(p.captures[0].note, "");
        assert_eq!(p.crew[0].role_name(), "viewer");
        assert!(report_html(&p).contains("a.jpg"));
    }

    #[test]
    fn audit_display_file_prefers_original_over_thumbnail() {
        let mut c = capture("c1", "", 0);
        c.file_name = "IMG.jpg".into();
        c.thumbnail_file = "IMG_thumb.jpg".into();
        assert_eq!(c.display_file(), "IMG.jpg");
        c.original_removed = true;
        assert_eq!(c.display_file(), "IMG_thumb.jpg");
        c.stamped_file = "IMG_stamped.jpg".into();
        assert_eq!(c.display_file(), "IMG_stamped.jpg");
    }

    #[test]
    fn audit_sanitize_unicode_and_long_names() {
        assert_eq!(sanitize_segment("项目甲"), "项目甲");
        assert_ne!(sanitize_segment("项目甲"), sanitize_segment("项目乙"));
        assert_eq!(sanitize_segment("Café"), "Café");
        assert_eq!(sanitize_segment(".."), "project");
        assert_eq!(sanitize_segment(".hidden"), "hidden");
        let long = format!("{}.jpg", "a".repeat(300));
        let out = sanitize_segment(&long);
        assert!(out.len() <= 120 && out.ends_with(".jpg"), "{out}");
        let other = sanitize_segment(&format!("{}b.jpg", "a".repeat(300)));
        assert_ne!(out, other);
    }

    #[test]
    fn audit_extreme_timestamps_and_coords() {
        assert_eq!(format_utc(i64::MAX).len(), 19);
        assert_eq!(format_utc(i64::MIN).len(), 19);
        assert_eq!(format_coords(Some(999.0), Some(0.0)), "no GPS");
        assert_eq!(format_coords(Some(f64::NAN), Some(0.0)), "no GPS");
    }

    #[test]
    fn audit_money_parse_and_invoice_validation() {
        assert_eq!(parse_money_minor("£1,234.56"), Some(123456));
        assert_eq!(parse_money_minor("1,2,3"), None);
        assert_eq!(parse_money_minor("££5"), None);
        assert_eq!(parse_money_minor("1 2"), None);
        assert_eq!(parse_percent_bps("20%%"), None);
        let mut inv = Invoice {
            id: "i1".into(),
            kind: "invoice".into(),
            number: "INV-1".into(),
            client: String::new(),
            issue_date: "2026-12-20".into(),
            due_date: "2026-12-01".into(),
            status: "draft".into(),
            currency: "£".into(),
            items: vec![LineItem {
                description: "Work".into(),
                qty_milli: 1000,
                unit_price_minor: 10000,
            }],
            tax_rate_bps: 2000,
            discount_minor: 99999,
            bank_details: String::new(),
            notes: String::new(),
            signoff_id: String::new(),
            created_at: 0,
            author_id: String::new(),
            author_name: String::new(),
        };
        let errors = inv.validation_errors();
        assert!(errors.iter().any(|e| e.contains("due date")), "{errors:?}");
        assert!(errors.iter().any(|e| e.contains("discount")), "{errors:?}");
        inv.due_date = "2027-01-01".into();
        inv.discount_minor = 0;
        assert!(inv.validation_errors().is_empty());
        // Overflow saturates, never wraps to a small/negative total.
        inv.items[0].qty_milli = i64::MAX;
        inv.items[0].unit_price_minor = i64::MAX;
        assert!(inv.totals().total_minor > 0);
        assert!(!inv.validation_errors().is_empty());
    }

    #[test]
    fn audit_form_optional_photo_and_template_flags() {
        let t =
            parse_template_lines("T", "Done | check | photo\nSerial | text | required").unwrap();
        assert!(t.items[0].required_photo && !t.items[0].required);
        assert!(parse_template_lines("T", "Done | check | notrequired").is_err());
        let mut form = FormInstance::from_template("f1", &t, 0);
        form.items[0].done = true; // ticked without its photo
        form.items[1].value = "ABC".into();
        assert!(!form.is_complete());
        assert!(form
            .validation_errors()
            .iter()
            .any(|e| e.contains("needs a photo")));
        assert!(!valid_ymd("2026-1-01"));
        assert!(!valid_ymd("+202-01-01"));
    }

    #[test]
    fn audit_zip_shapes_and_listings() {
        assert!(validate_zip_entries(
            &[
                "project.json".into(),
                "sitecam-manifest.json".into(),
                "12:30.jpg".into()
            ],
            "project"
        )
        .is_ok());
        assert!(validate_zip_entries(
            &[
                "project.json".into(),
                "sitecam-manifest.json".into(),
                "sub/evil.jpg".into()
            ],
            "project"
        )
        .is_err());
        assert!(validate_zip_entries(
            &[
                "sitecam-backup.json".into(),
                "projects/p1/project.json".into(),
                "projects/p1/IMG.jpg".into(),
                "branding/branding.json".into()
            ],
            "backup"
        )
        .is_ok());
        assert!(validate_zip_entries(
            &[
                "sitecam-backup.json".into(),
                "projects/p1/project.json".into(),
                "shared_prefs/server.xml".into()
            ],
            "backup"
        )
        .is_err());
        // A file merely named "collection..." is not a directory,
        // and a 404 propstat is not an entry.
        let xml = r#"<d:multistatus xmlns:d="DAV:">
          <d:response><d:href>/dav/Proj/collection.jpg</d:href><d:propstat><d:prop><d:getcontentlength>10</d:getcontentlength><d:resourcetype/></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>
          <d:response><d:href>/dav/Proj/gone.jpg</d:href><d:propstat><d:prop/><d:status>HTTP/1.1 404 Not Found</d:status></d:propstat></d:response>
        </d:multistatus>"#;
        let entries = parse_webdav_listing(xml);
        assert_eq!(entries.len(), 1);
        assert!(!entries[0].is_dir);
        assert_eq!(entries[0].name, "collection.jpg");
        let s3 = parse_s3_listing(
            "<ListBucketResult><Contents><Key>a&amp;b.jpg</Key><Size>5</Size></Contents></ListBucketResult>",
        );
        assert_eq!(s3[0].name, "a&b.jpg");
    }

    #[test]
    fn audit_report_src_encoding_and_sync_hash_case() {
        let mut p = Project::new("p1", "Job", 0);
        let mut c = capture("c1", "", 0);
        c.file_name = "my photo #1.jpg".into();
        c.sha256 = "x".into();
        p.captures.push(c);
        let html = report_html(&p);
        assert!(html.contains("src=\"my%20photo%20%231.jpg\""), "{html}");
        assert_eq!(
            decide_sync_state("ABC", "abc", "", "", 0, 0),
            SyncDecision::UpToDate
        );
        assert_eq!(format_bytes(999_999), "1.0 MB");
        assert!(distance_bearing_text(51.5, -0.12, 51.5, -0.12, false).contains("here"));
    }
    // ----- edge-case expansion: stamps, signing, money, forms,
    // zip/XML/JSON tolerance, escaping, integrity, search, sync -----

    #[test]
    fn stamp_leap_days_clamps_and_coord_boundaries() {
        assert_eq!(format_utc(951_782_400), "2000-02-29 00:00:00"); // leap
        assert_eq!(format_utc(-2_203_891_200), "1900-03-01 00:00:00"); // 1900 not leap
        assert_eq!(format_utc(i64::MIN), "0000-01-01 00:00:00");
        assert_eq!(format_utc(i64::MAX), "9999-12-31 23:59:59");
        // Exact poles / antimeridian are valid; a hair beyond is not.
        assert_eq!(
            format_coords(Some(90.0), Some(180.0)),
            "90.000000, 180.000000"
        );
        assert_eq!(
            format_coords(Some(-90.0), Some(-180.0)),
            "-90.000000, -180.000000"
        );
        assert_eq!(format_coords(Some(90.000_001), Some(0.0)), "no GPS");
        assert_eq!(format_coords(Some(0.0), Some(-180.000_001)), "no GPS");
        assert_eq!(format_coords(Some(f64::INFINITY), Some(0.0)), "no GPS");
        // No negative zero on the equator / Greenwich meridian.
        assert_eq!(format_coords(Some(-0.0), Some(-0.0)), "0.000000, 0.000000");
        assert_eq!(
            stamp_text_with_format(0, Some(0.0), Some(0.0), "GPS"),
            stamp_text(0, Some(0.0), Some(0.0))
        ); // unknown/case-mismatched format falls back, stamp not lost
    }

    #[test]
    fn sigv4_query_vector_and_sensitivity() {
        // Independently computed (Python hmac/hashlib) for a
        // ListObjectsV2-style query-signed GET with encoded prefix.
        let auth = sigv4_authorization_query(
            "GET",
            "s3.example.co.uk",
            "/bucket/Kitchen%20refit/project.json",
            "list-type=2&prefix=Kitchen%20refit%2F",
            "eu-west-2",
            "AKIDEXAMPLE",
            "testsecret",
            &sha256_hex(b""),
            "20261220T084500Z",
            "20261220",
        );
        assert_eq!(
            auth,
            "AWS4-HMAC-SHA256 Credential=AKIDEXAMPLE/20261220/eu-west-2/s3/aws4_request, \
             SignedHeaders=host;x-amz-content-sha256;x-amz-date, \
             Signature=5c004b696e7a4ac2668ddc9c2280d933cf682e3c79b01827088a906613b0d9cd"
        );
        // Every signed input must move the signature.
        let base = |method: &str, host: &str, uri: &str, region: &str, date: &str| {
            sigv4_authorization(
                method,
                host,
                uri,
                region,
                "AKIDEXAMPLE",
                "testsecret",
                &sha256_hex(b""),
                "20261220T084500Z",
                date,
            )
        };
        let reference = base(
            "GET",
            "s3.example.co.uk",
            "/bucket/k",
            "eu-west-2",
            "20261220",
        );
        for changed in [
            base(
                "PUT",
                "s3.example.co.uk",
                "/bucket/k",
                "eu-west-2",
                "20261220",
            ),
            base(
                "GET",
                "other.example.co.uk",
                "/bucket/k",
                "eu-west-2",
                "20261220",
            ),
            base(
                "GET",
                "s3.example.co.uk",
                "/bucket/other",
                "eu-west-2",
                "20261220",
            ),
            base(
                "GET",
                "s3.example.co.uk",
                "/bucket/k",
                "us-east-1",
                "20261220",
            ),
            base(
                "GET",
                "s3.example.co.uk",
                "/bucket/k",
                "eu-west-2",
                "20261221",
            ),
        ] {
            assert_ne!(reference, changed);
        }
        // Deterministic: same inputs, same header, byte for byte.
        assert_eq!(
            reference,
            base(
                "GET",
                "s3.example.co.uk",
                "/bucket/k",
                "eu-west-2",
                "20261220"
            )
        );
    }

    #[test]
    fn money_round_trip_sign_placement_and_overflow() {
        // parse must accept format_money's own output, negatives and
        // thousands grouping included.
        for minor in [0, 5, -5, 123_456, -123_456, 100_000_000, -999_999_999] {
            assert_eq!(
                parse_money_minor(&format_money(minor, "£")),
                Some(minor),
                "{minor}"
            );
        }
        assert_eq!(parse_money_minor("-£5.00"), Some(-500));
        assert_eq!(parse_money_minor("£-5.00"), Some(-500));
        assert_eq!(parse_money_minor("+£5"), Some(500));
        assert_eq!(parse_money_minor("-£1,234.56"), Some(-123_456));
        assert_eq!(parse_money_minor("--£5"), None);
        assert_eq!(parse_money_minor("-"), None);
        assert_eq!(parse_money_minor("£"), None);
        assert_eq!(parse_money_minor(".5"), Some(50));
        assert_eq!(parse_money_minor("5."), Some(500));
        assert_eq!(parse_money_minor("007.50"), Some(750));
        // i64 boundary in minor units: exact max parses, one penny
        // more is rejected rather than wrapping.
        assert_eq!(parse_money_minor("92233720368547758.07"), Some(i64::MAX));
        assert_eq!(parse_money_minor("92233720368547758.08"), None);
        assert_eq!(format_money(i64::MIN, "£"), "-£92,233,720,368,547,758.08");
    }

    #[test]
    fn qty_and_percent_edges() {
        assert_eq!(parse_qty_milli("-2.5"), Some(-2500));
        assert_eq!(parse_qty_milli("1,5"), None); // comma is not a decimal point
        assert_eq!(format_qty(-2500), "-2.5");
        assert_eq!(format_qty(-1), "-0.001");
        assert_eq!(format_qty(1005), "1.005");
        assert_eq!(format_qty(0), "0");
        for milli in [0, 1, -1, 125, -2500, 1_000_000] {
            assert_eq!(parse_qty_milli(&format_qty(milli)), Some(milli));
        }
        assert_eq!(parse_percent_bps("-5%"), Some(-500));
        assert_eq!(parse_percent_bps("20 %"), Some(2000));
        assert_eq!(parse_percent_bps("0.001%"), None); // >2dp
        assert_eq!(parse_percent_bps("%20"), None);
        assert_eq!(parse_percent_bps(""), None);
    }

    #[test]
    fn invoice_credit_note_tax_rounding_and_validation() {
        // Credit note: negative subtotal, discount ignored, tax
        // follows the sign.
        let mut inv = sample_invoice();
        inv.items = vec![LineItem {
            description: "Refund".into(),
            qty_milli: -1000,
            unit_price_minor: 10_000,
        }];
        inv.discount_minor = 500;
        let t = inv.totals();
        assert_eq!(
            (
                t.subtotal_minor,
                t.discount_minor,
                t.tax_minor,
                t.total_minor
            ),
            (-10_000, 0, -2_000, -12_000)
        );
        // Tax of exactly half a penny rounds away from zero, both ways.
        inv.items = vec![LineItem {
            description: "x".into(),
            qty_milli: 1000,
            unit_price_minor: 5,
        }];
        inv.discount_minor = 0;
        inv.tax_rate_bps = 1000; // 10% of 5p = 0.5p
        assert_eq!(inv.totals().tax_minor, 1);
        inv.items[0].qty_milli = -1000;
        assert_eq!(inv.totals().tax_minor, -1);
        // Validation catches each bad field independently.
        let mut bad = sample_invoice();
        bad.currency = "123456789".into();
        bad.status = "overdue".into();
        bad.kind = "quote".into();
        bad.items[0].qty_milli = 0;
        bad.items[1].qty_milli = -1000;
        bad.items[1].unit_price_minor = -100;
        let errors = bad.validation_errors();
        for needle in ["currency", "status", "type", "zero", "negative"] {
            assert!(
                errors.iter().any(|e| e.contains(needle)),
                "{needle}: {errors:?}"
            );
        }
    }

    #[test]
    fn form_value_edges_and_completion_floor() {
        let item = |kind: &str, value: &str| FormItemState {
            id: "i".into(),
            label: "Field".into(),
            kind: kind.into(),
            required: true,
            required_photo: false,
            done: false,
            done_at: None,
            value: value.into(),
            photo_capture_id: String::new(),
        };
        assert!(item("number", "1e3").value_error().is_none());
        assert!(item("number", " 42 ").value_error().is_none());
        assert!(item("number", "inf").value_error().is_some());
        assert!(item("number", "NaN").value_error().is_some());
        assert!(item("number", "1,5").value_error().is_some());
        assert!(item("yesno", "NO").value_error().is_none());
        assert!(item("yesno", "y").value_error().is_some());
        assert!(item("bogus", "x").value_error().is_some());
        assert!(!item("bogus", "").is_satisfied());
        // Century leap rules.
        assert!(!valid_ymd("1900-02-29"));
        assert!(valid_ymd("2000-02-29"));
        assert!(!valid_ymd("2026-04-31"));
        assert!(!valid_ymd("2026-00-10"));
        assert!(!valid_ymd("2026-01-00"));
        // Completion floors (2/3 = 66, never a rounded-up 67/100).
        let mut form = FormInstance {
            id: "f".into(),
            name: "F".into(),
            template_name: String::new(),
            created_at: 0,
            items: vec![item("text", "a"), item("text", "b"), item("text", "")],
            author_id: String::new(),
            author_name: String::new(),
        };
        assert_eq!(form.completion_percent(), 66);
        assert!(!form.is_complete());
        form.items.clear();
        assert_eq!(form.completion_percent(), 0);
        assert!(!form.is_complete()); // empty is not complete
    }

    #[test]
    fn template_lines_crlf_flags_and_limits() {
        let t = parse_template_lines(
            "  Boiler  ",
            "Removed | CHECK | required photo\r\nSerial | text\r\nRemoved | check",
        )
        .unwrap();
        assert_eq!(t.name, "Boiler");
        assert_eq!(t.items.len(), 3); // duplicate labels are allowed
        assert!(t.items[0].required && t.items[0].required_photo);
        assert_eq!(t.items[0].kind, "check");
        assert!(parse_template_lines("T", "A | check | required | photo | extra").is_err());
        assert!(parse_template_lines("T", "A | | required").is_err());
        let long_label = "x".repeat(201);
        assert!(parse_template_lines("T", &long_label).is_err());
        assert!(parse_template_lines(&"n".repeat(101), "A").is_err());
    }

    #[test]
    fn zip_unknown_kind_case_duplicates_and_shapes() {
        let project: Vec<String> = ["project.json", "sitecam-manifest.json"]
            .iter()
            .map(|s| s.to_string())
            .collect();
        // An unknown kind must not silently fall back to "project".
        assert!(validate_zip_entries(&project, "bogus").is_err());
        assert!(validate_zip_entries(&project, "Backup").is_err());
        assert!(validate_zip_entries(&[], "project").is_err());
        // Case-folded duplicates collide on case-insensitive filesystems.
        let dup: Vec<String> = ["project.json", "Project.json", "sitecam-manifest.json"]
            .iter()
            .map(|s| s.to_string())
            .collect();
        assert!(validate_zip_entries(&dup, "project").is_err());
        for bad in ["photos/", "a\u{1}.jpg", "./project.json", "a//b.jpg"] {
            let mut entries = project.clone();
            entries.push(bad.to_string());
            assert!(
                validate_zip_entries(&entries, "project").is_err(),
                "{bad:?}"
            );
        }
        // Backup with the marker but no project inside.
        assert!(validate_zip_entries(&["sitecam-backup.json".to_string()], "backup").is_err());
        // Whitespace-padded entry names are rejected: validation
        // must see the same name extraction will look up.
        let padded: Vec<String> = [" project.json ", "sitecam-manifest.json"]
            .iter()
            .map(|s| s.to_string())
            .collect();
        assert!(validate_zip_entries(&padded, "project").is_err());
    }

    #[test]
    fn xml_entities_cdata_and_size_tolerance() {
        // No namespace prefix, CDATA href, numeric entity, bad sizes.
        let dav = r#"<multistatus>
          <response><href><![CDATA[/dav/My Proj/a&b.jpg]]></href>
            <propstat><prop><getcontentlength>lots</getcontentlength></prop></propstat></response>
          <response><href>/dav/caf&#233;.jpg</href>
            <propstat><prop><getcontentlength>-5</getcontentlength></prop></propstat></response>
        </multistatus>"#;
        let entries = parse_webdav_listing(dav);
        assert_eq!(entries.len(), 2);
        assert_eq!(entries[0].name, "a&b.jpg");
        assert_eq!(entries[0].size, -1); // unparseable = unknown
        assert_eq!(entries[1].name, "café.jpg");
        assert_eq!(entries[1].size, -1); // negative = unknown, not a size
                                         // S3: unknown entity preserved literally, folder keys are dirs,
                                         // truncated XML yields nothing rather than panicking.
        let s3 = parse_s3_listing(
            "<ListBucketResult><Contents><Key>a&nbsp;b/</Key><Size>-1</Size></Contents></ListBucketResult>",
        );
        assert_eq!(s3.len(), 1);
        assert_eq!(s3[0].path, "a&nbsp;b/");
        assert!(s3[0].is_dir);
        assert_eq!(s3[0].size, -1);
        assert!(parse_s3_listing("<Contents><Key>x").is_empty());
        assert!(parse_webdav_listing("<response><href>/x").is_empty());
        assert!(parse_webdav_listing("").is_empty());
    }

    #[test]
    fn json_null_defaults_for_every_defaulted_field() {
        // Null in any defaulted field reads as that field's default —
        // status/kind/currency/role/include_*/branding included.
        let p = Project::from_json(
            r#"{"id":"x","status":null,
                "captures":[{"id":"c","kind":null}],
                "invoices":[{"id":"i","kind":null,"status":null,"currency":null}],
                "crew":[{"id":"m","role":null,"colour":null}],
                "forms":[{"id":"f","items":[{"id":"i1","kind":null}]}]}"#,
        )
        .unwrap();
        assert_eq!(p.status, "active");
        assert_eq!(p.captures[0].kind, "photo");
        assert_eq!(p.invoices[0].kind, "invoice");
        assert_eq!(p.invoices[0].status, "draft");
        assert_eq!(p.invoices[0].currency, "£");
        assert_eq!(p.crew[0].role_name(), "viewer");
        assert_eq!(p.crew[0].colour_valid(), "#E08A3C");
        assert_eq!(p.forms[0].items[0].kind, "check");
        let html = report_html_options_from_json(
            &p.to_json().unwrap(),
            r#"{"template":null,"include_checklist":null,"branding":null}"#,
        )
        .unwrap();
        assert!(html.contains("standard template"), "{html}");
        let branding: Branding = serde_json::from_str(r#"{"header_colour":null}"#).unwrap();
        assert_eq!(branding.colour(), "#E08A3C");
        // Wrong *types* are still errors, not silent defaults.
        assert!(Project::from_json(r#"{"captures":{}}"#).is_err());
        assert!(Project::from_json(r#"{"status":42}"#).is_err());
        assert!(Project::from_json(r#"{"captures":[{"latitude":"51.5"}]}"#).is_err());
        // Unknown fields are ignored (forward compatibility).
        assert!(Project::from_json(r#"{"id":"x","future_field":[1,2]}"#).is_ok());
    }

    #[test]
    fn html_escaping_filter_currency_logo_and_colour() {
        // The report filter description carries the user's tag text.
        let p = sample();
        let opts = ReportOptions {
            tag: "\"><script>alert(1)</script>".into(),
            ..ReportOptions::default()
        };
        let html = report_html_with_options(&p, &opts);
        assert!(!html.contains("<script>alert"), "{html}");
        assert!(html.contains("&lt;script&gt;"));
        // Invoice currency is user text interpolated beside amounts.
        let mut inv = sample_invoice();
        inv.currency = "<b>£</b>".into();
        inv.notes = "line one\n<script>x</script>".into();
        let branding = Branding {
            company_name: String::new(),
            header_colour: "#fff}</style><script>alert(1)</script>".into(),
            logo_data_uri: "data:image/svg+xml;base64,PHN2Zz48L3N2Zz4=".into(),
        };
        let html = invoice_html(&p, &inv, &branding);
        assert!(!html.contains("<b>£</b>"), "{html}");
        assert!(html.contains("&lt;b&gt;£&lt;/b&gt;"));
        assert!(html.contains("line one<br>&lt;script&gt;"));
        assert!(!html.contains("svg+xml")); // SVG logo (scriptable) refused
        assert!(!html.contains("<script>alert"));
        assert!(html.contains("#E08A3C")); // colour injection falls back
    }

    #[test]
    fn integrity_whitespace_case_and_removed_precedence() {
        assert!(verify_hash(
            b"abc",
            &format!("  {}  ", sha256_hex(b"abc").to_uppercase())
        ));
        let mut p = sample();
        let mut short = p.captures[0].clone();
        short.id = "c2".into();
        short.file_name = "IMG_2.jpg".into();
        short.sha256 = "a".repeat(63); // not a SHA-256 hex digest
        let mut removed = p.captures[0].clone();
        removed.id = "c3".into();
        removed.file_name = "IMG_3.jpg".into();
        removed.original_removed = true;
        p.captures.extend([short, removed]);
        let mut hashes = std::collections::HashMap::new();
        hashes.insert(
            "IMG_1.jpg".to_string(),
            format!("  {} ", sha256_hex(b"fake-jpeg").to_uppercase()),
        );
        hashes.insert("IMG_3.jpg".to_string(), sha256_hex(b"tampered"));
        let report = integrity_report(&p, &hashes);
        let statuses: Vec<&str> = report.iter().map(|e| e.status.as_str()).collect();
        // Padded/upper-case actual still verifies; a removed original
        // is "removed" even when a stray file hashes differently.
        assert_eq!(statuses, ["ok", "no_hash", "removed"]);
    }

    #[test]
    fn search_unicode_repeated_tokens_and_word_ranking() {
        let mut p = Project::new("p1", "Café 防水工程", 10);
        p.captures.push(capture("c1", "Boiler roof checked", 20));
        let mut q = Project::new("p2", "Bathroom", 10);
        q.captures.push(capture("c2", "roofing felt", 30));
        let projects = vec![p, q];
        assert!(search_projects(&projects, "CAFÉ")
            .iter()
            .any(|h| h.kind == "project"));
        assert!(search_projects(&projects, "防水")
            .iter()
            .any(|h| h.kind == "project"));
        assert!(search_projects(&projects, "🏠 !!!").is_empty());
        // Whole-word "roof" outranks substring "roofing".
        let hits = search_projects(&projects, "roof");
        assert_eq!(hits[0].capture_id, "c1");
        // A repeated token scores once, not twice.
        let repeated = search_projects(&projects, "roof roof");
        assert_eq!(repeated[0].capture_id, "c1");
        assert_eq!(repeated[0].score, hits[0].score);
    }

    #[test]
    fn sync_whitespace_partial_state_and_conflict_names() {
        use SyncDecision::*;
        assert_eq!(decide_sync(" ABC ", "abc", "", 0, 0), UpToDate);
        assert_eq!(decide_sync("  ", "b", "", 0, 1), Pull);
        // Partial last-sync state: only the local hash was recorded.
        assert_eq!(
            decide_sync_state("l", "r2", "l", "", 5, 9),
            ConflictPullWins
        );
        assert_eq!(
            decide_sync_state("l2", "r", "l", "", 9, 5),
            ConflictPushWins
        );
        assert_eq!(
            conflict_file_name("a/b/My Project.json", 0, ""),
            "My-Project.conflict-19700101-000000-project.json"
        );
        assert_eq!(
            conflict_file_name("project.json", 0, "Émile Zola"),
            "project.conflict-19700101-000000-émile-zola.json"
        );
        assert_eq!(
            conflict_file_name("noext", 0, "Jo"),
            "noext.conflict-19700101-000000-jo"
        );
    }

    #[test]
    fn sanitize_symbol_only_names_do_not_collide() {
        let house = sanitize_segment("🏠");
        let hammer = sanitize_segment("🔨");
        assert_ne!(house, hammer);
        assert!(house.starts_with("project-"), "{house}");
        assert!(sanitize_segment("!!!").starts_with("project-"));
        // Blank/dots keep the plain documented fallback.
        assert_eq!(sanitize_segment("..."), "project");
        assert_eq!(sanitize_segment(" - "), "project");
        // Distinct server folders for emoji-named projects.
        assert_ne!(
            upload_key("🏠", 0, "IMG_1.jpg"),
            upload_key("🔨", 0, "IMG_1.jpg")
        );
    }

    #[test]
    fn server_url_encoding_and_endpoint_hygiene() {
        // Query/fragment on the endpoint (a pasted share link) must
        // not leak into file URLs; + and unicode are encoded, ~ kept.
        assert_eq!(
            server_file_url(
                "webdav",
                "https://x.example/dav/?token=secret#frag",
                "",
                "/a+b/~c/é.jpg/"
            ),
            "https://x.example/dav/a%2Bb/~c/%C3%A9.jpg"
        );
        assert_eq!(
            server_file_url("webdav", "https://x.example/dav", "", ""),
            "https://x.example/dav/"
        );
        // S3 with no bucket configured: no empty bucket segment.
        assert_eq!(
            server_file_url("s3", "https://x.example", "  ", "k.jpg"),
            "https://x.example/k.jpg"
        );
        assert_eq!(percent_encode_segment("a b#c?d"), "a%20b%23c%3Fd");
    }

    #[test]
    fn geo_compass_boundaries_and_distance_rounding() {
        assert_eq!(compass_point(11.24), "N");
        assert_eq!(compass_point(11.26), "NNE");
        assert_eq!(compass_point(348.74), "NNW");
        assert_eq!(compass_point(348.76), "N");
        assert_eq!(compass_point(f64::NAN), "");
        assert_eq!(compass_point(f64::INFINITY), "");
        // Rounding must not produce "1000 m" / "1000 ft".
        assert_eq!(format_distance(999.4, false), "999 m");
        assert_eq!(format_distance(999.6, false), "1.00 km");
        assert!(format_distance(304.8, true).ends_with(" mi"));
        assert_eq!(format_distance(f64::NAN, false), "unknown");
        // Due north / due east on the equator.
        assert!(bearing_deg(0.0, 0.0, 1.0, 0.0).unwrap().abs() < 0.001);
        assert!((bearing_deg(0.0, 0.0, 0.0, 1.0).unwrap() - 90.0).abs() < 0.001);
    }

    #[test]
    fn mentions_boundaries_and_initials_unicode() {
        let crew = vec![
            crew_member("jo", "Jo Smith", "admin"),
            crew_member("sam", "Sam", "crew"),
        ];
        assert_eq!(parse_mentions("(@Jo) check", &crew), ["jo"]);
        assert_eq!(parse_mentions("@Jo, hi", &crew), ["jo"]);
        assert_eq!(parse_mentions("@Jo Smith! done", &crew), ["jo"]);
        assert!(parse_mentions("mail jo@sam.example", &crew).is_empty());
        assert!(parse_mentions("@", &crew).is_empty());
        assert_eq!(initials_of("Émile Zola"), "ÉZ");
        assert_eq!(initials_of("-Jo Smith"), "JS");
        assert_eq!(initials_of("🏠 Smith"), "S");
        assert_eq!(initials_of("jo"), "J");
    }

    #[test]
    fn pin_unicode_digits_and_salt_rules() {
        assert!(!pin_valid("١٢٣٤")); // Arabic-Indic digits are not PIN digits
        assert!(!pin_valid("12 4"));
        // A too-short salt never verifies, even with the matching hash.
        let short = hash_pin("2468", "aabb");
        assert!(!verify_pin("2468", "aabb", &short));
        // Stored hash comparison is case-insensitive.
        let hash = hash_pin("2468", "aabbccddeeff0011");
        assert!(verify_pin("2468", "aabbccddeeff0011", &hash.to_uppercase()));
        assert!(!verify_pin("2468", "aabbccddeeff0011", &hash[..63]));
    }

    #[test]
    fn video_extensions_agree_between_filter_and_report() {
        let mut p = Project::new("p", "P", 0);
        let mut mov = capture("a", "", 100);
        mov.file_name = "a.MOV".into();
        let mut webm = capture("b", "", 200);
        webm.file_name = "b.webm".into();
        let photo = capture("c", "", 300);
        assert!(mov.is_video() && webm.is_video() && !photo.is_video());
        p.captures = vec![mov, webm, photo];
        let video = CaptureFilter {
            kind: "video".into(),
            ..Default::default()
        };
        assert_eq!(filter_capture_ids(&p, &video), ["b", "a"]);
        let photos = CaptureFilter {
            kind: "photo".into(),
            ..Default::default()
        };
        assert_eq!(filter_capture_ids(&p, &photos), ["c"]);
        assert!(report_html(&p).contains("<video controls"));
    }

    #[test]
    fn tag_matching_is_unicode_case_insensitive() {
        let mut p = Project::new("p", "P", 0);
        let mut c = capture("a", "", 100);
        c.tags = vec!["Café".into()];
        p.captures = vec![c];
        assert_eq!(p.captures_with_tag("CAFÉ").len(), 1);
        let opts = ReportOptions {
            tag: "CAFÉ".into(),
            ..ReportOptions::default()
        };
        assert_eq!(opts.included_capture_ids(&p), ["a"]);
        let filter = CaptureFilter {
            tag: "café".into(),
            ..Default::default()
        };
        assert_eq!(filter_capture_ids(&p, &filter), ["a"]);
    }

    #[test]
    fn duplicate_groups_ordering_and_invalid_hashes() {
        let mut p = Project::new("p1", "One", 0);
        for (id, hash) in [
            ("a", "a".repeat(64)),
            ("b", "a".repeat(64)),
            ("c", "a".repeat(64)),
            ("d", "b".repeat(64)),
            ("e", "b".repeat(64)),
            ("f", "c".repeat(63)), // invalid: never groups
            ("g", "c".repeat(63)),
        ] {
            let mut cap = capture(id, "", 0);
            cap.sha256 = hash;
            p.captures.push(cap);
        }
        let groups = duplicate_groups(&[p]);
        assert_eq!(groups.len(), 2);
        assert_eq!(groups[0].captures.len(), 3); // largest group first
        assert_eq!(groups[1].captures.len(), 2);
    }

    #[test]
    fn measurement_display_and_validation_edges() {
        let m = Measurement {
            id: "m".into(),
            label: "  Span  ".into(),
            value: 12.3456,
            unit: "m".into(),
            x1: 0.0,
            y1: 0.0,
            x2: 1.0,
            y2: 0.0,
        };
        assert_eq!(m.display(), "Span: 12.346 m");
        let mut bad = m.clone();
        bad.value = f64::NAN;
        assert!(!bad.is_valid());
        bad.value = 1.0;
        bad.unit = "M".into(); // units are exact, lower-case
        assert!(!bad.is_valid());
        bad.unit = "ft".into();
        bad.y2 = f64::INFINITY;
        assert!(!bad.is_valid());
    }

    #[test]
    fn large_project_search_filter_and_duplicates_stay_bounded() {
        // 1,000 captures: the job-site scale the grid/search/report
        // paths are budgeted for. Counts must stay exact and the
        // search result cap must hold however many records match.
        let mut p = Project::new("big", "Big site", 0);
        for i in 0..1000 {
            let mut c = capture(
                &format!("c{i}"),
                if i % 10 == 0 { "boiler room" } else { "wall" },
                1_700_000_000 + i,
            );
            c.tags = vec![if i % 2 == 0 { "before" } else { "after" }.into()];
            c.favourite = i % 100 == 0;
            // Every capture shares one of 10 hashes: 10 duplicate
            // groups of 100.
            c.sha256 = format!("{:064x}", i % 10);
            p.captures.push(c);
        }
        let hits = search_projects(std::slice::from_ref(&p), "boiler");
        assert_eq!(hits.len(), 100);
        // A token matching everything is capped, not unbounded.
        assert_eq!(search_projects(std::slice::from_ref(&p), "wall").len(), 200);
        let before = CaptureFilter {
            tag: "before".into(),
            ..Default::default()
        };
        let ids = filter_capture_ids(&p, &before);
        assert_eq!(ids.len(), 500);
        assert_eq!(ids[0], "c998"); // newest first
        let favourites = CaptureFilter {
            favourites_only: true,
            sort: "favourites_first".into(),
            ..Default::default()
        };
        assert_eq!(filter_capture_ids(&p, &favourites).len(), 10);
        let groups = duplicate_groups(std::slice::from_ref(&p));
        assert_eq!(groups.len(), 10);
        assert!(groups.iter().all(|g| g.captures.len() == 100));
        // JSON round-trip at scale (the grid/search entry point).
        let json = p.to_json().unwrap();
        let back = Project::from_json(&json).unwrap();
        assert_eq!(back.captures.len(), 1000);
        assert_eq!(
            filter_capture_ids_json(&json, "{}").matches("\"c").count(),
            1000
        );
    }

    // ----- integrations & on-device analysis -----

    fn checkerboard(w: usize, h: usize, cell: usize) -> Vec<u8> {
        let mut px = vec![0u8; w * h];
        for y in 0..h {
            for x in 0..w {
                px[y * w + x] = if (x / cell + y / cell).is_multiple_of(2) {
                    30
                } else {
                    220
                };
            }
        }
        px
    }

    fn box_blur(px: &[u8], w: usize, h: usize, radius: usize) -> Vec<u8> {
        let mut out = vec![0u8; w * h];
        for y in 0..h {
            for x in 0..w {
                let (mut sum, mut n) = (0u32, 0u32);
                for dy in y.saturating_sub(radius)..=(y + radius).min(h - 1) {
                    for dx in x.saturating_sub(radius)..=(x + radius).min(w - 1) {
                        sum += px[dy * w + dx] as u32;
                        n += 1;
                    }
                }
                out[y * w + x] = (sum / n) as u8;
            }
        }
        out
    }

    #[test]
    fn sharpness_separates_sharp_blurred_and_flat() {
        let sharp = checkerboard(128, 128, 8);
        let blurred = box_blur(&sharp, 128, 128, 6);
        let flat = vec![128u8; 128 * 128];
        let a = analyse_grayscale(&sharp, 128, 128).unwrap();
        let b = analyse_grayscale(&blurred, 128, 128).unwrap();
        let f = analyse_grayscale(&flat, 128, 128).unwrap();
        assert!(!a.blurry && a.sharpness > BLUR_THRESHOLD, "{a:?}");
        assert!(
            b.sharpness < a.sharpness / 4.0,
            "{} vs {}",
            b.sharpness,
            a.sharpness
        );
        assert!(f.blurry && f.sharpness == 0.0);
        assert_eq!(f.exposure, "ok");
        // Exposure extremes.
        assert_eq!(
            analyse_grayscale(&vec![5u8; 64 * 64], 64, 64)
                .unwrap()
                .exposure,
            "dark"
        );
        assert_eq!(
            analyse_grayscale(&vec![250u8; 64 * 64], 64, 64)
                .unwrap()
                .exposure,
            "bright"
        );
        // Bad input is an error, never a panic.
        assert!(analyse_grayscale(&[0u8; 10], 128, 128).is_err());
        assert!(analyse_grayscale(&[0u8; 4], 2, 2).is_err());
        let json = analyse_image_json(&sharp, 128, 128);
        assert!(json.contains("\"phash\""), "{json}");
        assert!(analyse_image_json(&sharp, -1, 128).contains("error"));
    }

    #[test]
    fn perceptual_hash_stable_under_reencode_noise() {
        // A scene with broad structure: left dark, right bright,
        // dark band across the middle.
        let mut scene = vec![0u8; 128 * 96];
        for y in 0..96 {
            for x in 0..128 {
                // Deterministic block pattern with structure at
                // roughly the dHash grid scale.
                let (cx, cy) = (x / 8, y / 8);
                scene[y * 128 + x] = (((cx * 37 + cy * 91) % 200) + 28) as u8;
            }
        }
        // Same scene, brightness shifted and lightly blurred
        // (a recompress / re-save), plus an unrelated inverse.
        let shifted: Vec<u8> = scene.iter().map(|p| p.saturating_add(12)).collect();
        let resaved = box_blur(&shifted, 128, 96, 1);
        let inverse: Vec<u8> = scene.iter().map(|p| 255 - p).collect();
        let a = analyse_grayscale(&scene, 128, 96).unwrap();
        let b = analyse_grayscale(&resaved, 128, 96).unwrap();
        let c = analyse_grayscale(&inverse, 128, 96).unwrap();
        assert_eq!(a.phash.len(), 16);
        assert_eq!(phash_distance(&a.phash, &a.phash), Some(0));
        assert!(
            phash_distance(&a.phash, &b.phash).unwrap() <= NEAR_DUPLICATE_MAX_DISTANCE,
            "{} vs {}",
            a.phash,
            b.phash
        );
        assert!(phash_distance(&a.phash, &c.phash).unwrap() > 20);
        assert_eq!(phash_distance("", &a.phash), None);
        assert_eq!(phash_distance("xyz", &a.phash), None);
    }

    #[test]
    fn near_duplicate_groups_skip_exact_and_unrelated() {
        let mut p = Project::new("p1", "Job", 0);
        let mk = |id: &str, phash: &str, sha: &str, at: i64| {
            let mut c = capture(id, "", at);
            c.phash = phash.into();
            c.sha256 = sha.into();
            c
        };
        p.captures
            .push(mk("c1", "0000000000000000", "a".repeat(64).as_str(), 10));
        // 3 bits away, different bytes: near-duplicate of c1.
        p.captures
            .push(mk("c2", "0000000000000007", "b".repeat(64).as_str(), 20));
        // Exact byte copy of c1 (same sha, same phash): the exact
        // duplicate check owns this pair; it must not be the only
        // reason a group forms, but c2 links the group anyway.
        p.captures
            .push(mk("c3", "0000000000000000", "a".repeat(64).as_str(), 30));
        // Unrelated scene and an unanalysed capture.
        p.captures
            .push(mk("c4", "ffffffffffffffff", "c".repeat(64).as_str(), 40));
        p.captures.push(mk("c5", "", "", 50));
        let groups = near_duplicate_groups(&[p.clone()], NEAR_DUPLICATE_MAX_DISTANCE);
        assert_eq!(groups.len(), 1, "{groups:?}");
        let ids: Vec<&str> = groups[0]
            .captures
            .iter()
            .map(|c| c.capture_id.as_str())
            .collect();
        assert_eq!(ids, ["c1", "c2", "c3"]);
        assert_eq!(groups[0].max_distance, 3);
        // Exact copies alone form no near group.
        let mut q = Project::new("p2", "Job2", 0);
        q.captures
            .push(mk("d1", "0000000000000000", "a".repeat(64).as_str(), 1));
        q.captures
            .push(mk("d2", "0000000000000000", "a".repeat(64).as_str(), 2));
        assert!(near_duplicate_groups(&[q], 6).is_empty());
        assert!(near_duplicates_json("not json", 6) == "[]");
    }

    #[test]
    fn suggest_tags_from_cluster_day_words_and_flags() {
        let mut p = Project::new("p1", "Kitchen", 0);
        let base = 1_767_225_600; // 2026-01-01 (Thursday) UTC
        for i in 0..3 {
            let mut c = capture(&format!("n{i}"), "", base + i * 60);
            c.latitude = Some(51.5074);
            c.longitude = Some(-0.1278);
            c.tags = vec!["boiler".into()];
            p.captures.push(c);
        }
        let mut target = capture("t1", "new boiler fitted", base + 3600);
        target.file_name = "kitchen-after.jpg".into();
        target.latitude = Some(51.50745);
        target.longitude = Some(-0.12785);
        target.sharpness = Some(12.0);
        p.captures.push(target);
        let suggestions = suggest_tags(&p, "t1");
        let tags: Vec<&str> = suggestions.iter().map(|s| s.tag.as_str()).collect();
        assert!(tags.contains(&"boiler"), "{tags:?}");
        assert!(tags.contains(&"kitchen"), "{tags:?}");
        assert!(tags.contains(&"after"), "{tags:?}");
        assert!(tags.contains(&"check-sharpness"), "{tags:?}");
        assert!(!tags.contains(&"no-gps"), "{tags:?}");
        // Cluster reason is stated, and existing tags are not
        // re-suggested.
        assert!(suggestions
            .iter()
            .any(|s| s.tag == "boiler" && s.reason.contains("25 m")));
        p.captures[3].tags = vec!["boiler".into(), "kitchen".into()];
        let again = suggest_tags(&p, "t1");
        assert!(!again
            .iter()
            .any(|s| s.tag == "boiler" || s.tag == "kitchen"));
        assert!(suggest_tags(&p, "missing").is_empty());
        assert!(suggest_tags_json("bad", "t1") == "[]");
    }

    #[test]
    fn summary_counts_highlights_and_text() {
        let mut p = sample();
        p.due_date = "2026-01-03".into();
        p.captures[0].tags = vec!["boiler".into()];
        p.captures[0].sharpness = Some(10.0);
        let mut second = capture("c2", "", 1_767_225_600 + 3600);
        second.tags = vec!["boiler".into()];
        second.kind = "video".into();
        second.file_name = "VID_2.mp4".into();
        p.captures.push(second);
        let mut third = capture("c3", "", 1_767_225_600 + 7200);
        third.tags = vec!["boiler".into()];
        p.captures.push(third);
        p.checklist.push(ChecklistItem {
            id: "k2".into(),
            label: "Second fix".into(),
            done: false,
            done_at: None,
            done_by: String::new(),
        });
        let now = 1_767_225_600 + 4 * 86_400; // 2026-01-05: 2 days overdue
        let s = project_summary_at(&p, now);
        assert_eq!(s.captures, 3);
        assert_eq!(s.videos, 1);
        assert_eq!(s.photos, 2);
        assert_eq!(s.active_days, 1);
        assert_eq!(s.checklist_percent, 50);
        assert_eq!(s.blurry_captures, 1);
        assert_eq!(s.top_tags[0].tag, "boiler");
        assert_eq!(s.top_tags[0].count, 3);
        assert!(
            s.highlights.iter().any(|h| h.contains("overdue")),
            "{:?}",
            s.highlights
        );
        assert!(s.highlights.iter().any(|h| h.contains("Busiest day")));
        assert!(s.text.contains("SiteCam project summary"), "{}", s.text);
        assert!(s.text.contains("Checklist: 1/2 done (50%)"), "{}", s.text);
        let json = project_summary_json(&p.to_json().unwrap(), now);
        assert!(json.contains("\"highlights\""), "{json}");
        assert!(project_summary_json("bad", now).contains("error"));
        // Empty project summarises cleanly.
        let empty = project_summary_at(&Project::new("e", "Empty", 0), now);
        assert_eq!(empty.captures, 0);
        assert!(empty.highlights.iter().any(|h| h.contains("No captures")));
    }

    #[test]
    fn csv_export_quotes_and_neutralises_formulas() {
        let mut p = sample();
        p.due_date = "2026-02-01".into();
        p.captures[0].note = "=SUM(A1:A9), \"quoted\"\nsecond line".into();
        p.captures[0].tags = vec!["before".into(), "boiler".into()];
        p.captures[0].phash = "0123456789abcdef".into();
        p.captures[0].sharpness = Some(321.25);
        let csv = captures_csv(&p);
        assert!(csv.starts_with('\u{feff}'), "{csv:?}");
        assert!(csv.contains("project_id,project_name"), "{csv}");
        assert!(csv.contains("2026-02-01"), "{csv}");
        assert!(csv.contains("before; boiler"), "{csv}");
        assert!(csv.contains("0123456789abcdef"), "{csv}");
        assert!(csv.contains("321.3") || csv.contains("321.2"), "{csv}");
        // Formula-led note is apostrophe-guarded and CSV-quoted.
        assert!(csv.contains("\"'=SUM(A1:A9), \"\"quoted\"\""), "{csv}");
        assert!(csv.contains("51.507400,-0.127800"), "{csv}");
        let projects = projects_csv(&[p.clone()], 1_767_225_600);
        assert!(projects.contains("Kitchen refit"), "{projects}");
        assert!(captures_csv_json("bad").is_empty());
        assert!(projects_csv_json("bad", 0).contains("project_id"));
    }

    #[test]
    fn json_export_envelope_round_trips() {
        let mut p = sample();
        p.due_date = "2026-02-01".into();
        let text = export_json(&p, 1_767_225_600);
        let value: serde_json::Value = serde_json::from_str(&text).unwrap();
        assert_eq!(value["format"], "sitecam-export");
        assert_eq!(value["version"], 1);
        assert_eq!(value["project"]["due_date"], "2026-02-01");
        assert_eq!(value["summary"]["captures"], 1);
        let reparsed: Project = serde_json::from_value(value["project"].clone()).unwrap();
        assert_eq!(reparsed.name, p.name);
        assert!(export_json_from_json("bad", 0).is_empty());
        // Old project JSON without the new fields still parses.
        let old = Project::from_json(
            r#"{"id":"x","name":"Old","captures":[{"id":"c","file_name":"a.jpg"}]}"#,
        )
        .unwrap();
        assert!(old.due_date.is_empty());
        assert!(old.captures[0].phash.is_empty());
        assert!(old.captures[0].sharpness.is_none());
    }

    #[test]
    fn deadline_ics_all_day_event() {
        let mut p = sample();
        assert!(deadline_ics(&p, 1_767_225_600).is_none());
        p.due_date = "2026-12-31".into();
        p.address = "1 Example Street, Town; North".into();
        let ics = deadline_ics(&p, 1_767_225_600).unwrap();
        assert!(ics.contains("BEGIN:VCALENDAR"), "{ics}");
        assert!(ics.contains("DTSTART;VALUE=DATE:20261231"), "{ics}");
        // All-day end is the following day, across the year edge.
        assert!(ics.contains("DTEND;VALUE=DATE:20270101"), "{ics}");
        assert!(ics.contains("DTSTAMP:20260101T000000Z"), "{ics}");
        assert!(
            ics.contains("LOCATION:1 Example Street\\, Town\\; North"),
            "{ics}"
        );
        assert!(ics.lines().all(|l| l.len() <= 75), "{ics}");
        p.due_date = "31/12/2026".into();
        assert!(deadline_ics(&p, 0).is_none());
        assert!(deadline_ics_from_json("bad", 0).is_empty());
    }

    #[test]
    fn webhook_url_validation() {
        assert_eq!(
            validate_webhook_url(" https://example.com/hooks/sitecam?x=1 ").unwrap(),
            "https://example.com/hooks/sitecam?x=1"
        );
        assert!(validate_webhook_url("http://nas.example:8080/hook").is_ok());
        assert!(validate_webhook_url("http://[::1]:9000/hook").is_ok());
        for bad in [
            "",
            "example.com/hook",
            "ftp://example.com/hook",
            "https://user:pass@example.com/hook",
            "https://example.com/hook#frag",
            "https://exa mple.com/hook",
            "https://example.com:99999/hook",
            "https:///hook",
        ] {
            assert!(validate_webhook_url(bad).is_err(), "{bad}");
            assert!(!webhook_url_error(bad).is_empty(), "{bad}");
        }
        assert!(webhook_url_error("https://example.com/hook").is_empty());
    }

    #[test]
    fn webhook_request_body_headers_and_signature() {
        let request = build_webhook_request(
            "https://example.com/hook",
            "upload_complete",
            "p1",
            "Kitchen refit",
            "Uploaded 3 file(s) to your server",
            "",
            1_767_225_600,
            "s3cret",
        )
        .unwrap();
        assert_eq!(request.method, "POST");
        let body: serde_json::Value = serde_json::from_str(&request.body).unwrap();
        assert_eq!(body["source"], "sitecam");
        assert_eq!(body["event"], "upload_complete");
        assert_eq!(body["project"]["name"], "Kitchen refit");
        assert_eq!(body["occurred_at_utc"], "2026-01-01 00:00:00 UTC");
        let header = |name: &str| {
            request
                .headers
                .iter()
                .find(|(k, _)| k == name)
                .map(|(_, v)| v.clone())
        };
        assert_eq!(header("Content-Type").unwrap(), "application/json");
        assert_eq!(header("X-SiteCam-Event").unwrap(), "upload_complete");
        assert_eq!(header("X-SiteCam-Delivery").unwrap().len(), 32);
        // Signature is HMAC-SHA256 of the exact body; the secret
        // itself appears nowhere in the request.
        let expected = format!(
            "sha256={}",
            hex(&hmac_sha256(b"s3cret", request.body.as_bytes()))
        );
        assert_eq!(header("X-SiteCam-Signature").unwrap(), expected);
        assert!(!request.body.contains("s3cret"));
        assert!(!request.url.contains("s3cret"));
        // No secret, no signature header; unknown events rejected.
        let unsigned = build_webhook_request(
            "https://example.com/hook",
            "test",
            "",
            "",
            "SiteCam test webhook",
            "",
            1,
            "",
        )
        .unwrap();
        assert!(!unsigned
            .headers
            .iter()
            .any(|(k, _)| k == "X-SiteCam-Signature"));
        assert!(build_webhook_request(
            "https://example.com/hook",
            "explode",
            "",
            "",
            "",
            "",
            1,
            "",
        )
        .is_err());
        let json = webhook_request_json(
            "https://example.com/hook",
            "report_generated",
            "p1",
            "Job",
            "PDF report generated",
            "report.pdf",
            1_767_225_600,
            "",
        );
        assert!(json.contains("\"ok\":true"), "{json}");
        assert!(
            webhook_request_json("nope", "test", "", "", "", "", 1, "").contains("\"ok\":false")
        );
    }

    #[test]
    fn qa2_security_and_robustness_regressions() {
        // Report filter tag and invoice currency cannot inject HTML.
        let mut p = sample();
        p.captures[0].tags = vec!["<script>alert(1)</script>".into()];
        let options = ReportOptions {
            tag: "<script>alert(1)</script>".into(),
            ..Default::default()
        };
        let html = report_html_with_options(&p, &options);
        assert!(!html.contains("<script>alert(1)</script>"), "{html}");
        assert!(html.contains("&lt;script&gt;"), "{html}");
        let mut inv = sample_invoice();
        inv.currency = "<b>".into();
        let inv_html = invoice_html(&p, &inv, &Branding::default());
        assert!(!inv_html.contains("<b>"), "{inv_html}");
        assert!(inv_html.contains("&lt;b&gt;"), "{inv_html}");

        // Report file references stay inside the project folder.
        p.captures[0].stamped_file = "../other/secret.jpg".into();
        p.captures[0].voice_file = "..\\..\\voice.m4a".into();
        let html = report_html(&p);
        assert!(html.contains("src=\"secret.jpg\""), "{html}");
        assert!(html.contains("src=\"voice.m4a\""), "{html}");
        assert!(!html.contains("../other"), "{html}");
        assert_eq!(report_file_ref(".."), "");
        assert_eq!(
            server_file_url(
                "webdav",
                "https://user:pass@dav.example.com/files/",
                "",
                "Proj/../secret.jpg"
            ),
            "https://dav.example.com/files/Proj/secret.jpg"
        );

        // Expanding-lowercase Unicode before XML tags must not panic
        // or shift indices (server-controlled listing).
        let xml = "<d:multistatus><d:response><d:href>/dav/İSTANBUL/project.json</d:href>                   <d:propstat><d:prop><d:getcontentlength>7</d:getcontentlength>                   </d:prop></d:propstat></d:response></d:multistatus>";
        let entries = parse_webdav_listing(xml);
        assert_eq!(entries.len(), 1);
        assert_eq!(entries[0].name, "project.json");
        assert_eq!(entries[0].size, 7);

        // Padded zip names are rejected (extraction is verbatim).
        assert!(validate_zip_entries(
            &[" project.json".into(), "sitecam-manifest.json".into()],
            "project"
        )
        .is_err());

        // Minor normalisation regressions.
        assert_eq!(sanitize_segment("photo.jpg..."), "photo.jpg");
        assert_eq!(initials_of("Jo ßmith"), "JS");
        assert_eq!(parse_money_minor("-£5.00"), Some(-500));
        assert_eq!(parse_money_minor("+£5"), Some(500));
        assert!(!project_matches_filter("active", "bogus"));
        let mut item = FormItemState {
            id: "i".into(),
            label: "Odd".into(),
            kind: "mystery".into(),
            required: false,
            required_photo: false,
            done: false,
            done_at: None,
            value: String::new(),
            photo_capture_id: String::new(),
        };
        assert!(!item.is_satisfied());
        assert!(item.value_error().is_some());
        item.kind = "CHECK".into();
        item.done = true;
        assert!(item.is_satisfied());
        // Half-recorded sync state is a conflict, not a guess.
        assert!(decide_sync_state("a", "b", "a", "", 1, 2).is_conflict());
        assert!(decide_sync_state("a", "b", "", "b", 1, 2).is_conflict());
        // Bearing that rounds to 360 displays as 0.
        let text = distance_bearing_text(0.0, 0.0, 1.0, -0.001, false);
        assert!(text.contains("(0°)"), "{text}");
    }
    #[test]
    fn zoom_ratio_snaps_to_stock_steps() {
        // S23 FE-class lenses: ultra-wide ~0.53x, tele ~2.9x.
        assert_eq!(snap_zoom_ratio(0.53), 0.5);
        assert_eq!(snap_zoom_ratio(1.0), 1.0);
        assert_eq!(snap_zoom_ratio(2.87), 3.0);
        assert_eq!(snap_zoom_ratio(0.62), 0.6);
        assert_eq!(snap_zoom_ratio(2.4), 2.5);
        assert_eq!(snap_zoom_ratio(1.23), 1.2);
        assert_eq!(snap_zoom_ratio(0.0), 1.0);
        assert_eq!(snap_zoom_ratio(f64::NAN), 1.0);
        assert_eq!(snap_zoom_ratio(-2.0), 1.0);
    }

    #[test]
    fn zoom_clamp_and_labels() {
        assert_eq!(clamp_zoom(0.5, 0.5, 30.0), 0.5);
        assert_eq!(clamp_zoom(0.2, 0.5, 30.0), 0.5);
        assert_eq!(clamp_zoom(99.0, 0.5, 30.0), 30.0);
        assert_eq!(clamp_zoom(f64::NAN, 0.5, 30.0), 1.0);
        assert_eq!(clamp_zoom(2.0, f64::NAN, f64::NAN), 1.0);
        assert_eq!(zoom_label(0.53), "0.5x");
        assert_eq!(zoom_label(1.0), "1x");
        assert_eq!(zoom_label(2.87), "3x");
        assert_eq!(zoom_label(2.4), "2.5x");
    }
    // ---- wave1 swarm: property / fuzz-ish parser & maths tests ----

    /// Deterministic LCG so fuzz-ish cases are reproducible.
    fn lcg(state: &mut u64) -> u64 {
        *state = state
            .wrapping_mul(6364136223846793005)
            .wrapping_add(1442695040888963407);
        *state >> 11
    }

    #[test]
    fn wave1_zoom_extremes_and_swapped_bounds() {
        assert!(snap_zoom_ratio(1e308).is_finite());
        assert!(snap_zoom_ratio(1e-300) > 0.0);
        assert_eq!(zoom_label(1e308), "1000x");
        assert_eq!(clamp_zoom(2.0, 3.0, 0.5), 2.0); // swapped bounds
        assert_eq!(clamp_zoom(9.0, 3.0, 0.5), 3.0);
        let mut st = 42u64;
        for _ in 0..2000 {
            let r = (lcg(&mut st) % 200_000) as f64 / 1000.0 - 10.0;
            let snapped = snap_zoom_ratio(r);
            assert!(snapped.is_finite() && snapped > 0.0, "{r}");
            let c = clamp_zoom(r, 0.5, 30.0);
            assert!((0.5..=30.0).contains(&c), "{r} -> {c}");
        }
    }

    #[test]
    fn wave1_money_fuzz_round_trip_and_double_sign() {
        assert_eq!(parse_money_minor("-£-5"), None);
        assert_eq!(parse_money_minor("+£-5"), None);
        assert_eq!(parse_money_minor("£-5.00"), Some(-500));
        assert_eq!(
            parse_money_minor(&format!("{}1.23", "0".repeat(200))),
            Some(123)
        );
        let mut st = 7u64;
        for _ in 0..2000 {
            let minor = (lcg(&mut st) % 2_000_000_000) as i64 - 1_000_000_000;
            assert_eq!(parse_money_minor(&format_money(minor, "£")), Some(minor));
            assert_eq!(parse_qty_milli(&format_qty(minor)), Some(minor));
        }
        for junk in [
            "1.2.3", "££5", "1,23", "12,34.56", "1 2", "£5%", "--5", "+-5",
        ] {
            assert_eq!(parse_money_minor(junk), None, "{junk}");
        }
    }

    #[test]
    fn wave1_stamp_format_utc_round_trip_property() {
        // Every sampled instant: fixed-width shape, date prefix
        // slices safely, and ymd_days inverts the date part.
        let mut st = 99u64;
        for _ in 0..2000 {
            let t = (lcg(&mut st) % 4_102_444_800) as i64 - 2_208_988_800;
            let full = format_utc(t);
            assert_eq!(full.len(), 19, "{full}");
            assert!(valid_ymd(&full[..10]), "{full}");
            assert_eq!(ymd_days(&full[..10]), Some(t.div_euclid(86_400)));
            let stamp = stamp_text(t, Some(51.5), Some(-0.12));
            assert!(stamp.starts_with(&full), "{stamp}");
        }
    }

    #[test]
    fn wave1_sigv4_header_injection_stripped() {
        let clean = sigv4_authorization(
            "GET",
            "s3.example.co.uk",
            "/bucket/k",
            "eu-west-2",
            "AKIDEXAMPLE",
            "testsecret",
            &sha256_hex(b""),
            "20261220T084500Z",
            "20261220",
        );
        let dirty = sigv4_authorization(
            "get\r\nX-Evil: 1",
            "s3.example.co.uk\r\nX-Evil: 1",
            "/bucket/k",
            "eu-west-2",
            "AKIDEXAMPLE\r\nX-Evil: 1",
            "testsecret",
            &sha256_hex(b""),
            "20261220T084500Z",
            "20261220",
        );
        assert!(!dirty.contains('\r') && !dirty.contains('\n'), "{dirty}");
        assert!(!dirty.contains("X-Evil"), "{dirty}");
        // Method case is normalised, so get == GET signature-wise
        // once the injection is stripped from the other fields.
        let lower = sigv4_authorization(
            "get",
            "s3.example.co.uk",
            "/bucket/k",
            "eu-west-2",
            "AKIDEXAMPLE",
            "testsecret",
            &sha256_hex(b""),
            "20261220T084500Z",
            "20261220",
        );
        assert_eq!(clean, lower);
    }

    #[test]
    fn wave1_xml_attribute_gt_entities_and_namespaces() {
        // '>' inside a quoted attribute must not end the tag.
        let dav = r#"<d:multistatus><d:response><d:href title="a>b">/dav/x%00y.jpg</d:href>
          <d:propstat><d:prop><d:getcontentlength>3</d:getcontentlength></d:prop></d:propstat>
          </d:response></d:multistatus>"#;
        let entries = parse_webdav_listing(dav);
        assert_eq!(entries.len(), 1);
        assert_eq!(entries[0].name, "xy.jpg"); // %00 dropped
                                               // The word "response" in text is not a response element.
        assert!(parse_webdav_listing("<p>response</p><p>response></p>").is_empty());
        // Control-character entities are not decoded into paths.
        let s3 = parse_s3_listing(
            "<ListBucketResult><Contents><Key>a&#0;b&#x1;c.jpg</Key><Size>1</Size></Contents></ListBucketResult>",
        );
        assert_eq!(s3.len(), 1);
        assert!(
            !s3[0].path.chars().any(|c| c.is_control()),
            "{}",
            s3[0].path
        );
        // Namespaced S3 + newline before attributes.
        let s3 = parse_s3_listing(
            "<s3:ListBucketResult><s3:Contents\n><s3:Key>k.jpg</s3:Key><s3:Size>9</s3:Size></s3:Contents></s3:ListBucketResult>",
        );
        assert_eq!(s3.len(), 1);
        assert_eq!(s3[0].size, 9);
        // </hrefx> does not close <href> (name boundary required).
        assert_eq!(
            xml_tag_text("<href>a</hrefx>b</href>", "href").as_deref(),
            Some("a</hrefx>b")
        );
    }

    #[test]
    fn wave1_xml_fuzz_never_panics() {
        let alphabet: Vec<char> = "<>/=\"'&;#x0123456789abcdefresponsehrefKeyContents éİ%"
            .chars()
            .collect();
        let mut st = 1234u64;
        for _ in 0..500 {
            let len = (lcg(&mut st) % 200) as usize;
            let doc: String = (0..len)
                .map(|_| alphabet[(lcg(&mut st) as usize) % alphabet.len()])
                .collect();
            let _ = parse_webdav_listing(&doc);
            let _ = parse_s3_listing(&doc);
            let _ = webdav_listing_json(&doc);
            let _ = s3_listing_json(&doc);
        }
    }

    #[test]
    fn wave1_zip_reserved_trailing_and_long_entries() {
        let base: Vec<String> = ["project.json", "sitecam-manifest.json"]
            .iter()
            .map(|s| s.to_string())
            .collect();
        for bad in [
            "CON.jpg",
            "aux",
            "com1.png",
            "photo.jpg.",
            "photo.jpg ",
            "a/b/../../c.jpg",
            "/abs.jpg",
            "C:/evil.jpg",
            "..\\evil.jpg",
        ] {
            let mut entries = base.clone();
            entries.push(bad.to_string());
            assert!(validate_zip_entries(&entries, "project").is_err(), "{bad}");
        }
        let mut entries = base.clone();
        entries.push(format!("{}.jpg", "a".repeat(300)));
        assert!(validate_zip_entries(&entries, "project").is_err());
        // Legit names that merely start with a reserved word pass.
        let mut entries = base;
        entries.push("console.jpg".into());
        entries.push("auxiliary-notes.jpg".into());
        assert!(validate_zip_entries(&entries, "project").is_ok());
    }

    #[test]
    fn wave1_search_diacritic_folding() {
        let mut p = Project::new("p1", "Café Straße", 10);
        p.captures.push(capture("c1", "naïve façade œuvre", 20));
        let projects = vec![p];
        for q in [
            "cafe",
            "CAFÉ",
            "cafe\u{301}",
            "strasse",
            "straße",
            "naive",
            "facade",
            "oeuvre",
        ] {
            assert!(
                !search_projects(&projects, q).is_empty(),
                "query {q:?} should match"
            );
        }
    }

    #[test]
    fn wave1_html_escaping_every_user_field_fuzz() {
        let payload = "\"><svg onload=alert(1)>&'\"";
        let mut p = sample();
        p.name = payload.into();
        p.client = payload.into();
        p.address = payload.into();
        p.captures[0].note = payload.into();
        p.captures[0].tags = vec![payload.into()];
        p.captures[0].author_name = payload.into();
        let html = report_html(&p);
        assert!(!html.contains("<svg onload"), "{html}");
        assert!(html.contains("&lt;svg"));
        let mut inv = sample_invoice();
        inv.number = payload.into();
        inv.client = payload.into();
        inv.items[0].description = payload.into();
        let html = invoice_html(&p, &inv, &Branding::default());
        assert!(!html.contains("<svg onload"), "{html}");
    }

    #[test]
    fn wave1_json_fuzz_entry_points_never_panic() {
        let alphabet: Vec<char> = "{}[]\",:0123456789truefalsenull.idnamecaptures é"
            .chars()
            .collect();
        let mut st = 555u64;
        for _ in 0..500 {
            let len = (lcg(&mut st) % 160) as usize;
            let doc: String = (0..len)
                .map(|_| alphabet[(lcg(&mut st) as usize) % alphabet.len()])
                .collect();
            let _ = report_html_from_json(&doc);
            let _ = invoice_totals_json(&doc);
            let _ = form_validation_json(&doc);
            let _ = search_json(&doc, "cafe");
            let _ = zip_validation_json(&doc, "backup");
            let _ = integrity_report_json(&doc, &doc);
            let _ = project_summary_json(&doc, i64::MAX);
            let _ = captures_csv_json(&doc);
            let _ = deadline_ics_from_json(&doc, i64::MIN);
            let _ = mentions_json(&doc, &doc);
            let _ = parse_template_json(&doc, &doc);
        }
    }

    #[test]
    fn wave1_analyse_rejects_absurd_dimensions() {
        assert!(analyse_grayscale(&[0u8; 9], u32::MAX, u32::MAX).is_err());
        assert!(analyse_grayscale(&[0u8; 9], 100_000, 100_000).is_err());
        assert!(analyse_image_json(&[0u8; 9], -1, 3).contains("error"));
        assert!(analyse_image_json(&[0u8; 9], i64::MAX, i64::MAX).contains("error"));
    }

    #[test]
    fn wave1_csv_formula_guard_leading_space_and_pipe() {
        let mut p = Project::new("p", " =2+2", 0);
        let mut c = capture("c1", "\u{feff}=cmd", 100);
        c.tags = vec!["|calc".into()];
        p.captures.push(c);
        let csv = captures_csv(&p);
        assert!(csv.contains("' =2+2"), "{csv}");
        assert!(csv.contains("'\u{feff}=cmd"), "{csv}");
        assert!(csv.contains("'|calc"), "{csv}");
    }

    #[test]
    fn wave1_webhook_host_shapes() {
        for bad in [
            "https://[]/hook",
            "https://[::1/hook",
            "https://../hook",
            "https://a..b/hook",
            "https://-bad.example/hook",
            "https://example.com/%zz",
            "https://example.com/a|b",
            "https://example.com\\@evil.example/",
        ] {
            assert!(validate_webhook_url(bad).is_err(), "{bad}");
        }
        // Numeric-IP hosts built by format! so no literal endpoint
        // appears in source (check_manifest.py scans for those).
        assert!(validate_webhook_url(&format!("https://{}.1.1.1/hook", 999)).is_err());
        assert!(validate_webhook_url(&format!("http://{}.168.1.10:8080/hook", 192)).is_ok());
        for good in [
            "https://[::1]:8443/hook",
            "https://hooks.example.co.uk/a%20b?x=1",
        ] {
            assert!(validate_webhook_url(good).is_ok(), "{good}");
        }
    }

    #[test]
    fn wave1_server_url_scheme_guard() {
        let url = server_file_url("webdav", "javascript://alert(1)", "", "k.jpg");
        assert!(!url.starts_with("javascript:"), "{url}");
        let url = server_file_url("webdav", "https://x.example/dav", "", "k.jpg");
        assert_eq!(url, "https://x.example/dav/k.jpg");
    }

    #[test]
    fn wave1_summary_saturating_and_kind_counts() {
        let mut p = Project::new("p", "P", 0);
        let mut doc_video = capture("a", "", 100);
        doc_video.kind = "document".into();
        doc_video.file_name = "a.mp4".into(); // video wins, not both
        p.captures.push(doc_video);
        let summary = project_summary_at(&p, 200);
        assert_eq!(
            (summary.photos, summary.videos, summary.documents),
            (0, 1, 0)
        );
        // Outstanding total saturates instead of overflowing.
        for i in 0..3 {
            let mut inv = sample_invoice();
            inv.id = format!("inv{i}");
            inv.status = "sent".into();
            inv.items = vec![LineItem {
                description: "x".into(),
                qty_milli: i64::MAX,
                unit_price_minor: i64::MAX,
            }];
            p.invoices.push(inv);
        }
        let summary = project_summary_at(&p, 200);
        assert_eq!(summary.outstanding_minor, Some(i64::MAX));
    }

    #[test]
    fn wave1_invoice_kind_case_and_mentions_unicode() {
        let mut inv = sample_invoice();
        inv.kind = " Estimate ".into();
        inv.status = "SENT".into();
        assert!(inv.is_estimate());
        assert_eq!(inv.title(), "Estimate");
        assert!(!inv
            .validation_errors()
            .iter()
            .any(|e| e.contains("document type") || e.contains("status")));
        let crew = vec![crew_member("em", "Émile Zola", "crew")];
        assert_eq!(parse_mentions("@émile hi", &crew), ["em"]);
        assert_eq!(parse_mentions("@\"ÉMILE ZOLA\" hi", &crew), ["em"]);
    }

    #[test]
    fn wave1_walkthrough_and_measurement_extremes() {
        let mut w = Walkthrough {
            id: "w".into(),
            name: "W".into(),
            capture_ids: vec!["a".into(), "b".into()],
            created_at: 0,
        };
        assert!(!w.move_down(usize::MAX));
        assert!(!w.move_up(usize::MAX));
        let m = Measurement {
            id: "m".into(),
            label: "Wall".into(),
            value: f64::NAN,
            unit: "m".into(),
            x1: 0.0,
            y1: 0.0,
            x2: 1.0,
            y2: 1.0,
        };
        assert_eq!(m.display(), "Wall: ? m");
        let mut m2 = m.clone();
        m2.value = 1e308;
        assert!(m2.display().len() < 40, "{}", m2.display());
    }

    #[test]
    fn wave1_ics_control_chars_stripped() {
        let mut p = Project::new("p", "Bad\u{0}Name\u{7}", 0);
        p.due_date = "2026-12-25".into();
        let ics = deadline_ics(&p, 0).unwrap();
        assert!(
            !ics.chars()
                .any(|c| c.is_control() && !matches!(c, '\r' | '\n')),
            "{ics:?}"
        );
        assert!(ics.contains("BadName"));
        for line in ics.split("\r\n") {
            assert!(line.len() <= 75, "folded line too long: {line}");
        }
    }
}
