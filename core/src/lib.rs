//! SiteProof core — original, clean-room implementation.
//!
//! Domain logic for offline-first job-site photo documentation:
//! projects, timestamp/GPS-stamped captures, checklists, integrity
//! hashing and shareable HTML reports. No network, no accounts.

use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};

pub const VERSION: &str = "0.1.0";
pub const CODENAME: &str = "Foundation";

pub fn version_string() -> String {
    format!("SiteProof {VERSION} \"{CODENAME}\" (core)")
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
        }
    }
    pub fn to_json(&self) -> Result<String, serde_json::Error> {
        serde_json::to_string_pretty(self)
    }
    pub fn from_json(s: &str) -> Result<Self, serde_json::Error> {
        serde_json::from_str(s)
    }
}

/// Metadata for one photo. The image file itself lives beside this
/// record; `sha256` pins its contents at capture time.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct Capture {
    pub id: String,
    /// File name relative to the project folder.
    pub file_name: String,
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
    out.push_str(&format!("<title>{} — SiteProof report</title>", escape_html(&project.name)));
    out.push_str(
        "<style>body{font-family:system-ui,sans-serif;margin:2rem auto;max-width:56rem;\
         padding:0 1rem;background:#111;color:#eee}h1{margin-bottom:.25rem}\
         .meta{color:#aaa}.capture{border:1px solid #333;border-radius:.5rem;\
         padding:1rem;margin:1rem 0}.capture img{max-width:100%;border-radius:.25rem}\
         .stamp{font-variant-numeric:tabular-nums;color:#9fd}.hash{word-break:break-all;\
         color:#888;font-size:.8rem}.tag{background:#234;border-radius:1rem;\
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

    out.push_str("<h2>Captures</h2>");
    if project.captures.is_empty() {
        out.push_str("<p>No captures yet.</p>");
    }
    for c in &project.captures {
        out.push_str("<div class=\"capture\">");
        out.push_str(&format!(
            "<img src=\"{}\" alt=\"{}\">",
            escape_html(&c.file_name),
            escape_html(&c.file_name)
        ));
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
        if !c.sha256.is_empty() {
            out.push_str(&format!("<p class=\"hash\">SHA-256 {}</p>", escape_html(&c.sha256)));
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
    pub extern "system" fn Java_io_github_hitduress67_siteproof_Native_version(
        mut env: JNIEnv,
        _class: JClass,
    ) -> jstring {
        to_jstring(&mut env, &version_string())
    }

    #[no_mangle]
    pub extern "system" fn Java_io_github_hitduress67_siteproof_Native_stamp(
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
    pub extern "system" fn Java_io_github_hitduress67_siteproof_Native_sha256Hex(
        mut env: JNIEnv,
        _class: JClass,
        data: jni::objects::JByteArray,
    ) -> jstring {
        let bytes = env.convert_byte_array(&data).unwrap_or_default();
        to_jstring(&mut env, &sha256_hex(&bytes))
    }

    #[no_mangle]
    pub extern "system" fn Java_io_github_hitduress67_siteproof_Native_reportHtml(
        mut env: JNIEnv,
        _class: JClass,
        project_json: JString,
    ) -> jstring {
        let json = from_jstring(&mut env, &project_json);
        match report_html_from_json(&json) {
            Ok(html) => to_jstring(&mut env, &html),
            Err(e) => to_jstring(&mut env, &format!("<!-- SiteProof: bad project JSON: {e} -->")),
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
            taken_at: 1_767_225_600,
            latitude: Some(51.5074),
            longitude: Some(-0.1278),
            note: "Before & after".into(),
            tags: vec!["before".into()],
            sha256: sha256_hex(b"fake-jpeg"),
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
        assert_eq!(version_string(), "SiteProof 0.1.0 \"Foundation\" (core)");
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
        assert!(html.contains("IMG_1.jpg"));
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
}
