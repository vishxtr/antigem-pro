//! Lean, zero-dependency Rust hot-path core for AntiGem Pro (`ai.antipro`, `arm64-v8a`).
//!
//! Exposes pure-Rust implementations for:
//! - UI accessibility tree diffing (normalizing volatile `[e#]` element IDs)
//! - Build/test log error digest compression
//! - Fast health/version reporting
//!
//! Zero external crate dependencies keeps the compiled `.so` tiny (~200-350 KB)
//! and builds instantaneously without network downloads.

use std::collections::HashMap;
use std::ffi::{CStr, CString};
use std::os::raw::{c_char, c_int, c_void};

/// Strips leading `[e123] ` prefix so moved/renumbered accessibility nodes match cleanly.
pub fn normalize_ui_line(line: &str) -> &str {
    let trimmed = line.trim();
    if let Some(rest) = trimmed.strip_prefix("[e") {
        if let Some(end) = rest.find(']') {
            let digits = &rest[..end];
            if !digits.is_empty() && digits.bytes().all(|b| b.is_ascii_digit()) {
                return rest[end + 1..].trim_start();
            }
        }
    }
    trimmed
}

/// Computes a compact diff from `prev` to `curr` using normalized line multisets.
pub fn diff_ui_trees(prev: &str, curr: &str, max_lines: usize) -> String {
    if prev.trim().is_empty() {
        return curr.to_string();
    }

    let prev_lines: Vec<&str> = prev.lines().map(str::trim).filter(|l| !l.is_empty()).collect();
    let curr_lines: Vec<&str> = curr.lines().map(str::trim).filter(|l| !l.is_empty()).collect();

    let mut prev_counts: HashMap<&str, usize> = HashMap::with_capacity(prev_lines.len());
    for line in &prev_lines {
        *prev_counts.entry(normalize_ui_line(line)).or_insert(0) += 1;
    }

    let mut matched_prev: HashMap<&str, usize> = HashMap::with_capacity(prev_counts.len());
    let mut added: Vec<&str> = Vec::new();
    for line in &curr_lines {
        let key = normalize_ui_line(line);
        let allowed = prev_counts.get(key).copied().unwrap_or(0);
        let seen = matched_prev.entry(key).or_insert(0);
        if *seen < allowed {
            *seen += 1;
        } else {
            added.push(line);
        }
    }

    let mut consumed: HashMap<&str, usize> = HashMap::with_capacity(matched_prev.len());
    let mut removed: Vec<&str> = Vec::new();
    for line in &prev_lines {
        let key = normalize_ui_line(line);
        let allowed = matched_prev.get(key).copied().unwrap_or(0);
        let used = consumed.entry(key).or_insert(0);
        if *used < allowed {
            *used += 1;
        } else {
            removed.push(line);
        }
    }

    if added.is_empty() && removed.is_empty() {
        return "(no UI changes)".to_string();
    }

    let mut out = String::with_capacity(1024);
    out.push_str(&format!("UI diff (+{} / -{}):\n", added.len(), removed.len()));
    let mut emitted = 0usize;
    for line in &removed {
        if emitted >= max_lines {
            break;
        }
        out.push_str("- ");
        out.push_str(line);
        out.push('\n');
        emitted += 1;
    }
    for line in &added {
        if emitted >= max_lines {
            break;
        }
        out.push_str("+ ");
        out.push_str(line);
        out.push('\n');
        emitted += 1;
    }
    let total = added.len() + removed.len();
    if total > max_lines {
        out.push_str(&format!("…({} more changes truncated)\n", total - max_lines));
    }
    out.trim_end().to_string()
}

/// Fast ASCII case-insensitive build/test failure extractor.
pub fn digest_build_log(raw: &str, max_lines: usize) -> String {
    if raw.trim().is_empty() {
        return "(empty output)".to_string();
    }
    let lines: Vec<&str> = raw.lines().map(str::trim_end).filter(|l| !l.trim().is_empty()).collect();
    let hits: Vec<&str> = lines.iter().copied().filter(|l| is_important_line(l)).collect();
    let selected: &[&str] = if !hits.is_empty() {
        let start = hits.len().saturating_sub(max_lines);
        &hits[start..]
    } else {
        let start = lines.len().saturating_sub(12);
        &lines[start..]
    };

    let mut out = String::with_capacity(selected.len() * 80 + 32);
    out.push_str(&format!("Digest ({}/{} lines):\n", selected.len(), lines.len()));
    for line in selected {
        let slice = if line.len() > 220 {
            let mut end = 220;
            while end > 0 && !line.is_char_boundary(end) {
                end -= 1;
            }
            &line[..end]
        } else {
            line
        };
        out.push_str(slice);
        out.push('\n');
    }
    out.trim_end().to_string()
}

fn is_important_line(line: &str) -> bool {
    let lower = line.to_ascii_lowercase();
    lower.contains("e: ")
        || lower.contains("error:")
        || lower.contains("exception")
        || lower.contains("failed")
        || lower.contains("failure")
        || lower.contains("fatal:")
        || lower.contains("unresolved reference")
        || lower.contains("syntaxerror")
        || lower.contains("typeerror")
        || lower.contains("assertionerror")
        || lower.contains("caused by:")
        || lower.contains("build successful")
        || lower.contains("build failed")
        || lower.contains("tests completed")
}

/// Raw C ABI entrypoints (easy to verify on host & call from JNI bridge).
#[no_mangle]
pub extern "C" fn antipro_version_c() -> *const c_char {
    static VER: &[u8] = b"antipro_core 0.3.0 (rust)\0";
    VER.as_ptr() as *const c_char
}

/// Minimal JNI function table helpers (no `jni` crate needed!)
/// Only indices we need: NewStringUTF (167), GetStringUTFChars (169), ReleaseStringUTFChars (170).
#[repr(C)]
struct JNINativeInterface {
    _reserved: [*const c_void; 167],
    new_string_utf: unsafe extern "C" fn(env: *mut JNIEnv, utf: *const c_char) -> *mut c_void,
    _get_string_utf_length: *const c_void,
    get_string_utf_chars: unsafe extern "C" fn(env: *mut JNIEnv, s: *mut c_void, is_copy: *mut u8) -> *const c_char,
    release_string_utf_chars: unsafe extern "C" fn(env: *mut JNIEnv, s: *mut c_void, chars: *const c_char),
}

#[repr(C)]
pub struct JNIEnv {
    functions: *const JNINativeInterface,
}

unsafe fn jstring_to_string(env: *mut JNIEnv, s: *mut c_void) -> String {
    if env.is_null() || s.is_null() {
        return String::new();
    }
    let funcs = &*(*env).functions;
    let ptr = (funcs.get_string_utf_chars)(env, s, std::ptr::null_mut());
    if ptr.is_null() {
        return String::new();
    }
    let out = CStr::from_ptr(ptr).to_string_lossy().into_owned();
    (funcs.release_string_utf_chars)(env, s, ptr);
    out
}

unsafe fn string_to_jstring(env: *mut JNIEnv, s: &str) -> *mut c_void {
    let funcs = &*(*env).functions;
    let cstr = CString::new(s).unwrap_or_else(|_| CString::new(s.replace('\0', "")).unwrap());
    (funcs.new_string_utf)(env, cstr.as_ptr())
}

#[no_mangle]
pub unsafe extern "C" fn Java_ai_antigem_data_pro_AntiproRustCore_nativeVersion(
    env: *mut JNIEnv,
    _class: *mut c_void,
) -> *mut c_void {
    string_to_jstring(env, "antipro_core 0.3.0 (rust/arm64-v8a/16kb)")
}

#[no_mangle]
pub unsafe extern "C" fn Java_ai_antigem_data_pro_AntiproRustCore_nativeDiffUiTrees(
    env: *mut JNIEnv,
    _class: *mut c_void,
    prev: *mut c_void,
    curr: *mut c_void,
    max_lines: c_int,
) -> *mut c_void {
    let p = jstring_to_string(env, prev);
    let c = jstring_to_string(env, curr);
    let max = if max_lines <= 0 { 80 } else { max_lines as usize };
    let res = diff_ui_trees(&p, &c, max);
    string_to_jstring(env, &res)
}

#[no_mangle]
pub unsafe extern "C" fn Java_ai_antigem_data_pro_AntiproRustCore_nativeDigestBuildLog(
    env: *mut JNIEnv,
    _class: *mut c_void,
    raw: *mut c_void,
    max_lines: c_int,
) -> *mut c_void {
    let r = jstring_to_string(env, raw);
    let max = if max_lines <= 0 { 35 } else { max_lines as usize };
    let res = digest_build_log(&r, max);
    string_to_jstring(env, &res)
}

/// Redacts OTP/passcode digits, API bearer/secret values, and 13-19 digit card numbers.
pub fn redact_sensitive(input: &str) -> String {
    if input.is_empty() {
        return String::new();
    }
    let mut out = input.to_string();

    // 1. Mask ALL occurrences of bearer/token/api_key/secret=... (12+ token chars)
    for key in ["bearer=", "bearer:", "token=", "token:", "api_key=", "api_key:", "apikey=", "secret=", "secret:"] {
        let mut search_from = 0usize;
        while search_from < out.len() {
            let lower = out[search_from..].to_ascii_lowercase();
            let Some(rel_pos) = lower.find(key) else { break; };
            let pos = search_from + rel_pos;
            let val_start = pos + key.len();
            let rest = &out[val_start..];
            let trimmed_ws = rest.len() - rest.trim_start().len();
            let start = val_start + trimmed_ws;
            let end = out[start..]
                .find(|c: char| c.is_whitespace() || c == ',' || c == ';' || c == '"' || c == '\'')
                .map(|i| start + i)
                .unwrap_or(out.len());
            if end - start >= 12 {
                out.replace_range(start..end, "[SECRET_REDACTED]");
                search_from = start + "[SECRET_REDACTED]".len();
            } else {
                search_from = end.max(pos + key.len());
            }
        }
    }

    // 2. Mask 4-8 digit OTP/verification codes when keyword appears nearby
    let lower2 = out.to_ascii_lowercase();
    let has_otp_hint = lower2.contains("otp")
        || lower2.contains("one-time")
        || lower2.contains("one time")
        || lower2.contains("verification")
        || lower2.contains("passcode");
    if has_otp_hint {
        let mut rebuilt = String::with_capacity(out.len());
        let bytes = out.as_bytes();
        let mut i = 0;
        while i < bytes.len() {
            if bytes[i].is_ascii_digit() {
                let start = i;
                while i < bytes.len() && bytes[i].is_ascii_digit() {
                    i += 1;
                }
                let len = i - start;
                if (4..=8).contains(&len) {
                    rebuilt.push_str("[OTP_REDACTED]");
                } else {
                    rebuilt.push_str(&out[start..i]);
                }
            } else {
                let ch = out[i..].chars().next().unwrap();
                rebuilt.push(ch);
                i += ch.len_utf8();
            }
        }
        out = rebuilt;
    }

    // 3. Mask standalone 13-19 digit card runs (ignoring spaces/hyphens)
    let mut result = String::with_capacity(out.len());
    let chars: Vec<char> = out.chars().collect();
    let mut idx = 0;
    while idx < chars.len() {
        if chars[idx].is_ascii_digit() {
            let start = idx;
            let mut digits: Vec<char> = Vec::new();
            while idx < chars.len() && (chars[idx].is_ascii_digit() || chars[idx] == ' ' || chars[idx] == '-') {
                if chars[idx].is_ascii_digit() {
                    digits.push(chars[idx]);
                }
                idx += 1;
            }
            if (13..=19).contains(&digits.len()) {
                let last4: String = digits[digits.len() - 4..].iter().collect();
                result.push_str("[CARD_REDACTED_");
                result.push_str(&last4);
                result.push(']');
            } else {
                for &c in &chars[start..idx] {
                    result.push(c);
                }
            }
        } else {
            result.push(chars[idx]);
            idx += 1;
        }
    }
    result
}

/// Fast case-insensitive token + trigram overlap scorer for shared memory search.
pub fn memory_search_score(query: &str, text: &str) -> i32 {
    let q = query.trim().to_ascii_lowercase();
    if q.is_empty() {
        return 0;
    }
    let hay = text.to_ascii_lowercase();
    let mut score = 0i32;
    for tok in q.split_whitespace() {
        if !tok.is_empty() && hay.contains(tok) {
            score += 4;
        }
    }
    if q.len() >= 3 && hay.len() >= 3 {
        let qb = q.as_bytes();
        let mut i = 0;
        while i + 3 <= qb.len() && i < 24 {
            if let Ok(tri) = std::str::from_utf8(&qb[i..i + 3]) {
                if !tri.trim().is_empty() && hay.contains(tri) {
                    score += 1;
                }
            }
            i += 1;
        }
    }
    score
}

/// Extracts compact `L<n>: <kind> <name>` symbol outlines for a single source file.
pub fn outline_code(content: &str, max_symbols: usize) -> String {
    let mut out = String::new();
    let mut count = 0usize;
    for (idx, raw) in content.lines().enumerate() {
        if count >= max_symbols {
            out.push_str("  …\n");
            break;
        }
        let line = raw.trim();
        for kw in ["class ", "interface ", "object ", "enum class ", "fun ", "def ", "function ", "struct ", "trait ", "impl ", "fn "] {
            if let Some(pos) = find_keyword_decl(line, kw) {
                let name: String = line[pos + kw.len()..]
                    .chars()
                    .take_while(|c| c.is_ascii_alphanumeric() || *c == '_' || *c == '.')
                    .collect();
                if !name.is_empty() {
                    out.push_str(&format!("  L{}: {}{}\n", idx + 1, kw, name));
                    count += 1;
                    break;
                }
            }
        }
    }
    out
}

fn find_keyword_decl(line: &str, kw: &str) -> Option<usize> {
    if line.starts_with(kw) {
        return Some(0);
    }
    for prefix in [
        "public ", "private ", "internal ", "protected ", "open ", "abstract ",
        "sealed ", "data ", "suspend ", "override ", "export ", "async ", "pub ",
    ] {
        if let Some(rest) = line.strip_prefix(prefix) {
            if let Some(off) = find_keyword_decl(rest.trim_start(), kw) {
                return Some(line.len() - rest.trim_start().len() + off);
            }
        }
    }
    None
}

#[no_mangle]
pub unsafe extern "C" fn Java_ai_antigem_data_pro_AntiproRustCore_nativeRedactSensitive(
    env: *mut JNIEnv,
    _class: *mut c_void,
    input: *mut c_void,
) -> *mut c_void {
    let s = jstring_to_string(env, input);
    let res = redact_sensitive(&s);
    string_to_jstring(env, &res)
}

#[no_mangle]
pub unsafe extern "C" fn Java_ai_antigem_data_pro_AntiproRustCore_nativeMemoryScore(
    env: *mut JNIEnv,
    _class: *mut c_void,
    query: *mut c_void,
    text: *mut c_void,
) -> c_int {
    let q = jstring_to_string(env, query);
    let t = jstring_to_string(env, text);
    memory_search_score(&q, &t) as c_int
}

#[no_mangle]
pub unsafe extern "C" fn Java_ai_antigem_data_pro_AntiproRustCore_nativeOutlineCode(
    env: *mut JNIEnv,
    _class: *mut c_void,
    content: *mut c_void,
    max_symbols: c_int,
) -> *mut c_void {
    let c = jstring_to_string(env, content);
    let max = if max_symbols <= 0 { 25 } else { max_symbols as usize };
    let res = outline_code(&c, max);
    string_to_jstring(env, &res)
}

/// Recursively walks `root_dir` natively in Rust and produces a compact symbol/line map.
pub fn outline_repo(root_dir: &str, filter: &str, max_files: usize, max_symbols: usize) -> String {
    use std::fs;
    use std::path::Path;

    let root = Path::new(root_dir);
    if !root.is_dir() {
        return format!("Not a directory: {}", root_dir);
    }
    let low_filter = filter.trim().to_ascii_lowercase();
    let mut files = Vec::new();

    fn is_skip_dir(name: &str) -> bool {
        matches!(name, ".git" | "build" | "node_modules" | ".gradle" | "dist" | "target" | "__pycache__" | ".venv")
    }
    fn is_allowed_ext(ext: &str) -> bool {
        matches!(ext, "kt" | "kts" | "java" | "py" | "ts" | "tsx" | "js" | "jsx" | "go" | "rs")
    }
    fn walk(dir: &Path, depth: usize, low_filter: &str, max_files: usize, files: &mut Vec<std::path::PathBuf>) {
        if depth > 8 || files.len() >= max_files {
            return;
        }
        let Ok(rd) = fs::read_dir(dir) else { return; };
        let mut entries: Vec<_> = rd.filter_map(Result::ok).collect();
        entries.sort_by_key(|e| e.file_name());
        for entry in entries {
            if files.len() >= max_files {
                return;
            }
            let path = entry.path();
            if path.is_dir() {
                if let Some(name) = path.file_name().and_then(|n| n.to_str()) {
                    if !is_skip_dir(name) {
                        walk(&path, depth + 1, low_filter, max_files, files);
                    }
                }
            } else if let Some(ext) = path.extension().and_then(|e| e.to_str()) {
                if is_allowed_ext(&ext.to_ascii_lowercase()) {
                    let s = path.to_string_lossy().to_ascii_lowercase();
                    if low_filter.is_empty() || s.contains(low_filter) {
                        files.push(path);
                    }
                }
            }
        }
    }

    walk(root, 0, &low_filter, max_files.max(1), &mut files);
    if files.is_empty() {
        return format!("No matching source files found under {}.", root_dir);
    }

    let mut out = format!("Repo Outline ({} file(s), rust):\n", files.len());
    for f in files {
        let rel = f.strip_prefix(root).unwrap_or(&f).to_string_lossy();
        out.push_str(&rel);
        out.push('\n');
        if let Ok(content) = fs::read_to_string(&f) {
            out.push_str(&outline_code(&content, max_symbols));
        }
    }
    out.trim_end().to_string()
}

#[no_mangle]
pub unsafe extern "C" fn Java_ai_antigem_data_pro_AntiproRustCore_nativeOutlineRepo(
    env: *mut JNIEnv,
    _class: *mut c_void,
    root_dir: *mut c_void,
    filter: *mut c_void,
    max_files: c_int,
    max_symbols: c_int,
) -> *mut c_void {
    let r = jstring_to_string(env, root_dir);
    let f = jstring_to_string(env, filter);
    let mf = if max_files <= 0 { 60 } else { max_files as usize };
    let ms = if max_symbols <= 0 { 25 } else { max_symbols as usize };
    let res = outline_repo(&r, &f, mf, ms);
    string_to_jstring(env, &res)
}

/// Token-diet tool output trimmer: preserves head, important error lines, and tail.
/// Protects prompt-cache budget when shell/build/search outputs exceed `max_chars`.
pub fn trim_tool_output(raw: &str, max_chars: usize) -> String {
    let limit = max_chars.max(256);
    if raw.len() <= limit {
        return raw.to_string();
    }
    let lines: Vec<&str> = raw.lines().collect();
    if lines.len() <= 12 {
        let mut end = limit;
        while end > 0 && !raw.is_char_boundary(end) {
            end -= 1;
        }
        return format!("{}\n…[trimmed {} bytes]", &raw[..end], raw.len() - end);
    }

    let head_count = (lines.len() / 6).clamp(4, 15);
    let tail_count = (lines.len() / 6).clamp(6, 20);
    let mut out = String::with_capacity(limit + 256);

    for line in &lines[..head_count] {
        out.push_str(line);
        out.push('\n');
    }

    let middle_end = lines.len().saturating_sub(tail_count);
    let mut error_hits = 0usize;
    let mut skipped = 0usize;
    let mut middle_buf = String::new();
    for line in &lines[head_count..middle_end] {
        if is_important_line(line) && error_hits < 40 && middle_buf.len() < limit / 2 {
            middle_buf.push_str(line);
            middle_buf.push('\n');
            error_hits += 1;
        } else {
            skipped += 1;
        }
    }
    if skipped > 0 {
        out.push_str(&format!("…[trimmed {} lines, kept {} error/status lines]…\n", skipped, error_hits));
    }
    out.push_str(&middle_buf);
    for line in &lines[middle_end..] {
        out.push_str(line);
        out.push('\n');
    }

    if out.len() > limit {
        let mut end = limit;
        while end > 0 && !out.is_char_boundary(end) {
            end -= 1;
        }
        out.truncate(end);
        out.push_str("\n…[capped]");
    }
    out.trim_end().to_string()
}

/// Outbound cloud-request privacy/secret scanner: extends `redact_sensitive` with
/// API-key prefixes (`sk-`, `ghp_`, `AIza`, `AKIA`), JWTs, and India Aadhaar 12-digit runs.
pub fn scan_and_redact_outbound(input: &str) -> String {
    let mut out = redact_sensitive(input);
    if out.is_empty() {
        return out;
    }

    // Mask well-known API key prefixes (length >= 16 token chars)
    for prefix in ["sk-", "ghp_", "gho_", "ghu_", "AIza", "AKIA", "xoxb-", "xoxp-", "eyJ"] {
        let mut from = 0usize;
        while from < out.len() {
            let Some(rel) = out[from..].find(prefix) else { break; };
            let start = from + rel;
            let end = out[start..]
                .find(|c: char| !(c.is_ascii_alphanumeric() || c == '_' || c == '-' || c == '.'))
                .map(|i| start + i)
                .unwrap_or(out.len());
            if end - start >= 16 {
                out.replace_range(start..end, "[KEY_REDACTED]");
                from = start + "[KEY_REDACTED]".len();
            } else {
                from = end.max(start + prefix.len());
            }
        }
    }

    // Mask standalone 12-digit Aadhaar-like numbers (with optional spaces: XXXX XXXX XXXX)
    let lower = out.to_ascii_lowercase();
    if lower.contains("aadhaar") || lower.contains("aadhar") || lower.contains("uid") {
        let chars: Vec<char> = out.chars().collect();
        let mut rebuilt = String::with_capacity(out.len());
        let mut i = 0usize;
        while i < chars.len() {
            if chars[i].is_ascii_digit() {
                let start = i;
                let mut dcount = 0usize;
                while i < chars.len() && (chars[i].is_ascii_digit() || chars[i] == ' ' || chars[i] == '-') {
                    if chars[i].is_ascii_digit() {
                        dcount += 1;
                    }
                    i += 1;
                }
                if dcount == 12 {
                    rebuilt.push_str("[AADHAAR_REDACTED]");
                } else {
                    for &c in &chars[start..i] {
                        rebuilt.push(c);
                    }
                }
            } else {
                rebuilt.push(chars[i]);
                i += 1;
            }
        }
        out = rebuilt;
    }

    out
}

/// Scores multiple `id\ttext` lines against `query` in ONE JNI call and returns
/// descending `id\tscore` pairs (top `max_results`, positive scores only).
pub fn batch_score_memory(query: &str, lines_tsv: &str, max_results: usize) -> String {
    if query.trim().is_empty() || lines_tsv.trim().is_empty() {
        return String::new();
    }
    let mut scored: Vec<(&str, i32)> = Vec::new();
    for line in lines_tsv.lines() {
        let Some((id, text)) = line.split_once('\t') else { continue; };
        let s = memory_search_score(query, text);
        if s > 0 {
            scored.push((id, s));
        }
    }
    scored.sort_by(|a, b| b.1.cmp(&a.1));
    scored.truncate(max_results.max(1));
    let mut out = String::with_capacity(scored.len() * 24);
    for (id, s) in scored {
        out.push_str(id);
        out.push('\t');
        out.push_str(&s.to_string());
        out.push('\n');
    }
    out.trim_end().to_string()
}

#[no_mangle]
pub unsafe extern "C" fn Java_ai_antigem_data_pro_AntiproRustCore_nativeTrimToolOutput(
    env: *mut JNIEnv,
    _class: *mut c_void,
    raw: *mut c_void,
    max_chars: c_int,
) -> *mut c_void {
    let r = jstring_to_string(env, raw);
    let max = if max_chars <= 0 { 24_000 } else { max_chars as usize };
    let res = trim_tool_output(&r, max);
    string_to_jstring(env, &res)
}

#[no_mangle]
pub unsafe extern "C" fn Java_ai_antigem_data_pro_AntiproRustCore_nativeScanAndRedactOutbound(
    env: *mut JNIEnv,
    _class: *mut c_void,
    input: *mut c_void,
) -> *mut c_void {
    let s = jstring_to_string(env, input);
    let res = scan_and_redact_outbound(&s);
    string_to_jstring(env, &res)
}

/// RTK-style command-aware CLI output compressor.
/// Strips repetitive noise, boilerplate hints, and progress bars for common dev commands
/// (`git status`, `git diff`, `git log`, `grep`/`rg`, `gradle`/`cargo`/`npm`/`pytest`, `ls`/`find`)
/// while preserving actionable errors, warnings, and summaries.
pub fn compress_command_output(command: &str, raw: &str, max_chars: usize) -> String {
    if raw.trim().is_empty() {
        return String::new();
    }
    let limit = max_chars.max(256);
    let cmd = command.trim().to_ascii_lowercase();

    let compressed = if cmd.starts_with("git status") {
        compress_git_status(raw)
    } else if cmd.starts_with("git diff") {
        compress_git_diff(raw, limit)
    } else if cmd.starts_with("git log") {
        compress_git_log(raw, 30)
    } else if cmd.starts_with("grep ")
        || cmd == "grep"
        || cmd.starts_with("rg ")
        || cmd == "rg"
    {
        compress_grep(raw, 4)
    } else if cmd.starts_with("ls ")
        || cmd == "ls"
        || cmd.starts_with("find ")
    {
        compress_listing(raw, 60)
    } else if cmd.contains("gradle")
        || cmd.starts_with("cargo ")
        || cmd.starts_with("npm ")
        || cmd.starts_with("pnpm ")
        || cmd.starts_with("pytest")
        || cmd.starts_with("tsc")
    {
        compress_build_output(raw, limit)
    } else {
        raw.to_string()
    };

    if compressed.len() <= limit {
        compressed
    } else {
        trim_tool_output(&compressed, limit)
    }
}

fn compress_git_status(raw: &str) -> String {
    let mut out = String::with_capacity(raw.len().min(1024));
    let mut count = 0usize;
    for line in raw.lines() {
        let t = line.trim();
        if t.is_empty()
            || t.starts_with("(use \"git ")
            || t.starts_with("no changes added to commit")
            || t.starts_with("Changes ")
            || t.starts_with("Untracked files:")
            || t.starts_with("Your branch is")
        {
            continue;
        }
        if count >= 80 {
            out.push_str("…[more status lines omitted]\n");
            break;
        }
        out.push_str(t);
        out.push('\n');
        count += 1;
    }
    if out.is_empty() {
        "clean".to_string()
    } else {
        out.trim_end().to_string()
    }
}

fn compress_git_diff(raw: &str, max_chars: usize) -> String {
    let mut out = String::with_capacity(raw.len().min(max_chars));
    let mut hunk_lines = 0usize;
    let mut omitted = 0usize;
    for line in raw.lines() {
        let is_header = line.starts_with("diff --git ")
            || line.starts_with("+++ ")
            || line.starts_with("--- ")
            || line.starts_with("@@ ")
            || line.starts_with("Binary files ");
        if is_header {
            hunk_lines = 0;
            out.push_str(line);
            out.push('\n');
            continue;
        }
        if line.starts_with('+') || line.starts_with('-') {
            if hunk_lines < 40 {
                out.push_str(line);
                out.push('\n');
                hunk_lines += 1;
            } else {
                omitted += 1;
            }
        }
        if out.len() >= max_chars {
            omitted += 1;
            break;
        }
    }
    if omitted > 0 {
        out.push_str(&format!("…[{} diff line(s) compressed]\n", omitted));
    }
    out.trim_end().to_string()
}

fn compress_git_log(raw: &str, max_entries: usize) -> String {
    let mut out = String::with_capacity(raw.len().min(2048));
    let mut entries = 0usize;
    for line in raw.lines() {
        let t = line.trim();
        if t.is_empty() {
            continue;
        }
        if entries >= max_entries {
            out.push_str("…[older commits omitted]\n");
            break;
        }
        out.push_str(t);
        out.push('\n');
        entries += 1;
    }
    out.trim_end().to_string()
}

fn compress_grep(raw: &str, max_per_file: usize) -> String {
    let mut counts: HashMap<&str, usize> = HashMap::new();
    let mut suppressed: HashMap<&str, usize> = HashMap::new();
    let mut out = String::with_capacity(raw.len().min(4096));
    for line in raw.lines() {
        let t = line.trim_end();
        if t.is_empty() {
            continue;
        }
        let file = t.split_once(':').map(|(f, _)| f).unwrap_or(t);
        let entry = counts.entry(file).or_insert(0);
        if *entry < max_per_file {
            *entry += 1;
            out.push_str(t);
            out.push('\n');
        } else {
            *suppressed.entry(file).or_insert(0) += 1;
        }
    }
    if !suppressed.is_empty() {
        let total_sup: usize = suppressed.values().sum();
        out.push_str(&format!(
            "…[{} extra match(es) collapsed across {} file(s)]\n",
            total_sup,
            suppressed.len()
        ));
    }
    out.trim_end().to_string()
}

fn compress_listing(raw: &str, max_lines: usize) -> String {
    let lines: Vec<&str> = raw.lines().filter(|l| !l.trim().is_empty()).collect();
    if lines.len() <= max_lines {
        return lines.join("\n");
    }
    let mut out = String::with_capacity(2048);
    for l in &lines[..max_lines] {
        out.push_str(l);
        out.push('\n');
    }
    out.push_str(&format!("…[{} more entries omitted]", lines.len() - max_lines));
    out
}

fn compress_build_output(raw: &str, max_chars: usize) -> String {
    let mut important: Vec<&str> = Vec::new();
    let mut skipped = 0usize;
    let all_lines: Vec<&str> = raw.lines().collect();
    for line in &all_lines {
        let t = line.trim();
        if t.is_empty() {
            continue;
        }
        let low = t.to_ascii_lowercase();
        let is_noise = low.starts_with("downloading ")
            || low.starts_with("downloaded ")
            || low.starts_with("> task ")
            || low.starts_with("compiling ")
            || low.starts_with("checking ")
            || low.contains("up-to-date")
            || low.contains("from-cache");
        if is_important_line(t) || low.contains("warning:") || low.contains("w: ") {
            important.push(line.trim_end());
        } else if is_noise {
            skipped += 1;
        } else if important.len() < 120 {
            skipped += 1;
        }
    }
    if important.is_empty() {
        return trim_tool_output(raw, max_chars);
    }
    let mut out = String::with_capacity(max_chars.min(4096));
    out.push_str(&format!(
        "[rtk: kept {} signal line(s), dropped {} noise line(s)]\n",
        important.len(),
        skipped
    ));
    for l in important {
        if out.len() + l.len() + 1 > max_chars {
            out.push_str("…[capped]\n");
            break;
        }
        out.push_str(l);
        out.push('\n');
    }
    out.trim_end().to_string()
}

#[no_mangle]
pub unsafe extern "C" fn Java_ai_antigem_data_pro_AntiproRustCore_nativeCompressCommandOutput(
    env: *mut JNIEnv,
    _class: *mut c_void,
    command: *mut c_void,
    raw: *mut c_void,
    max_chars: c_int,
) -> *mut c_void {
    let cmd = jstring_to_string(env, command);
    let r = jstring_to_string(env, raw);
    let max = if max_chars <= 0 { 16_000 } else { max_chars as usize };
    let res = compress_command_output(&cmd, &r, max);
    string_to_jstring(env, &res)
}

#[no_mangle]
pub unsafe extern "C" fn Java_ai_antigem_data_pro_AntiproRustCore_nativeBatchScoreMemory(
    env: *mut JNIEnv,
    _class: *mut c_void,
    query: *mut c_void,
    lines_tsv: *mut c_void,
    max_results: c_int,
) -> *mut c_void {
    let q = jstring_to_string(env, query);
    let lines = jstring_to_string(env, lines_tsv);
    let max = if max_results <= 0 { 12 } else { max_results as usize };
    let res = batch_score_memory(&q, &lines, max);
    string_to_jstring(env, &res)
}

/// Fast single-pass Devanagari script detector (Hindi/Marathi/Sanskrit/Nepali).
pub fn has_devanagari(text: &str) -> bool {
    text.chars().any(|c| {
        let code = c as u32;
        (0x0900..=0x097F).contains(&code) || (0xA8E0..=0xA8FF).contains(&code)
    })
}

/// Fast single-pass Markdown/HTML/URL/code-block stripper for Read Aloud / TTS.
/// Replaces 20+ JVM regex passes with minimal allocations for smooth 120 Hz scrolling.
pub fn clean_speech_text(raw: &str) -> String {
    if raw.trim().is_empty() {
        return String::new();
    }
    let mut out = String::with_capacity(raw.len());
    let mut in_fence_bt = false;
    let mut in_fence_tilde = false;

    for line in raw.lines() {
        let trimmed = line.trim();
        if trimmed.starts_with("```") {
            in_fence_bt = !in_fence_bt;
            if !out.ends_with('\n') && !out.is_empty() {
                out.push('\n');
            }
            continue;
        }
        if trimmed.starts_with("~~~") {
            in_fence_tilde = !in_fence_tilde;
            if !out.ends_with('\n') && !out.is_empty() {
                out.push('\n');
            }
            continue;
        }
        if in_fence_bt || in_fence_tilde || trimmed.is_empty() {
            continue;
        }
        // Skip markdown horizontal rules & table dividers
        if trimmed.len() >= 3
            && trimmed
                .chars()
                .all(|c| c == '-' || c == '*' || c == '_' || c == '|' || c == ':' || c.is_whitespace())
        {
            continue;
        }

        // Strip leading heading hashes, blockquotes, and bullet prefixes
        let mut s = trimmed;
        if s.starts_with('#') {
            let after = s.trim_start_matches('#');
            if after.starts_with(' ') || after.starts_with('\t') {
                s = after.trim_start();
            }
        }
        while let Some(rest) = s.strip_prefix('>') {
            s = rest.trim_start();
        }
        for prefix in ["- [ ] ", "- [x] ", "- [X] ", "* [ ] ", "* [x] ", "* [X] ", "+ [ ] ", "+ [x] ", "+ [X] "] {
            if let Some(rest) = s.strip_prefix(prefix) {
                s = rest.trim_start();
            }
        }
        for prefix in ["- ", "* ", "+ ", "• ", "◦ "] {
            if let Some(rest) = s.strip_prefix(prefix) {
                s = rest.trim_start();
                break;
            }
        }

        // Single-pass inline cleanup: skip HTML tags, bare URLs, inline code backticks,
        // emphasis markers, and LaTeX delimiters while keeping markdown link text.
        let bytes = s.as_bytes();
        let mut i = 0;
        let mut line_buf = String::with_capacity(s.len());
        let mut last_space = true;

        let push_space = |buf: &mut String, ls: &mut bool| {
            if !*ls && !buf.is_empty() {
                buf.push(' ');
                *ls = true;
            }
        };

        while i < bytes.len() {
            let rest = &s[i..];
            // Strip bare URLs
            if rest.starts_with("https://") || rest.starts_with("http://") || rest.starts_with("file://") {
                push_space(&mut line_buf, &mut last_space);
                while i < bytes.len() && !bytes[i].is_ascii_whitespace() {
                    i += 1;
                }
                continue;
            }
            // Strip markdown images ![alt](url)
            if rest.starts_with("![") {
                if let Some(close) = rest.find("](") {
                    if let Some(end_paren) = rest[close + 2..].find(')') {
                        i += close + 2 + end_paren + 1;
                        push_space(&mut line_buf, &mut last_space);
                        continue;
                    }
                }
            }
            // Unwrap markdown links [label](url) -> label
            if bytes[i] == b'[' {
                if let Some(mid) = rest.find("](") {
                    if let Some(end_paren) = rest[mid + 2..].find(')') {
                        let label = &rest[1..mid];
                        for ch in label.chars() {
                            if ch == '*' || ch == '`' || ch == '~' {
                                continue;
                            }
                            if ch.is_whitespace() {
                                push_space(&mut line_buf, &mut last_space);
                            } else {
                                line_buf.push(ch);
                                last_space = false;
                            }
                        }
                        i += mid + 2 + end_paren + 1;
                        continue;
                    }
                }
            }
            // Strip HTML tags <...>
            if bytes[i] == b'<' {
                if let Some(end_gt) = rest.find('>') {
                    if end_gt > 1 {
                        let next_b = bytes[i + 1];
                        if next_b.is_ascii_alphabetic() || next_b == b'/' {
                            i += end_gt + 1;
                            push_space(&mut line_buf, &mut last_space);
                            continue;
                        }
                    }
                }
            }
            // Strip LaTeX delimiters $$ \[ \] \( \)
            if rest.starts_with("$$") || rest.starts_with("\\[") || rest.starts_with("\\]") || rest.starts_with("\\(") || rest.starts_with("\\)") {
                i += 2;
                push_space(&mut line_buf, &mut last_space);
                continue;
            }
            // Expand common spoken operators/arrows for natural TTS pronunciation
            if rest.starts_with("->") || rest.starts_with("→") {
                push_space(&mut line_buf, &mut last_space);
                line_buf.push_str("to");
                last_space = false;
                push_space(&mut line_buf, &mut last_space);
                i += if rest.starts_with("->") { 2 } else { '→'.len_utf8() };
                continue;
            }
            if rest.starts_with("=>") {
                push_space(&mut line_buf, &mut last_space);
                line_buf.push_str("gives");
                last_space = false;
                push_space(&mut line_buf, &mut last_space);
                i += 2;
                continue;
            }
            if rest.starts_with("!=") {
                push_space(&mut line_buf, &mut last_space);
                line_buf.push_str("not equal");
                last_space = false;
                push_space(&mut line_buf, &mut last_space);
                i += 2;
                continue;
            }
            if rest.starts_with(">=") {
                push_space(&mut line_buf, &mut last_space);
                line_buf.push_str("greater or equal");
                last_space = false;
                push_space(&mut line_buf, &mut last_space);
                i += 2;
                continue;
            }
            if rest.starts_with("<=") {
                push_space(&mut line_buf, &mut last_space);
                line_buf.push_str("less or equal");
                last_space = false;
                push_space(&mut line_buf, &mut last_space);
                i += 2;
                continue;
            }
            let ch = rest.chars().next().unwrap();
            let ch_len = ch.len_utf8();
            match ch {
                '*' | '`' | '~' => {}
                '₹' => {
                    push_space(&mut line_buf, &mut last_space);
                    line_buf.push_str("rupees");
                    last_space = false;
                    push_space(&mut line_buf, &mut last_space);
                }
                '%' => {
                    push_space(&mut line_buf, &mut last_space);
                    line_buf.push_str("percent");
                    last_space = false;
                    push_space(&mut line_buf, &mut last_space);
                }
                '&' => {
                    push_space(&mut line_buf, &mut last_space);
                    line_buf.push_str("and");
                    last_space = false;
                    push_space(&mut line_buf, &mut last_space);
                }
                '|' => {
                    line_buf.push(',');
                    last_space = false;
                    push_space(&mut line_buf, &mut last_space);
                }
                c if c == '\t' || c == ' ' => push_space(&mut line_buf, &mut last_space),
                c => {
                    line_buf.push(c);
                    last_space = false;
                }
            }
            i += ch_len;
        }

        let cleaned_line = line_buf.trim();
        if !cleaned_line.is_empty() {
            if !out.is_empty() && !out.ends_with('\n') {
                out.push('\n');
            }
            out.push_str(cleaned_line);
        }
    }
    out.trim().to_string()
}

#[no_mangle]
pub unsafe extern "C" fn Java_ai_antigem_data_pro_AntiproRustCore_nativeHasDevanagari(
    env: *mut JNIEnv,
    _class: *mut c_void,
    text: *mut c_void,
) -> u8 {
    let t = jstring_to_string(env, text);
    if has_devanagari(&t) { 1 } else { 0 }
}

#[no_mangle]
pub unsafe extern "C" fn Java_ai_antigem_data_pro_AntiproRustCore_nativeCleanSpeechText(
    env: *mut JNIEnv,
    _class: *mut c_void,
    raw: *mut c_void,
) -> *mut c_void {
    let r = jstring_to_string(env, raw);
    let cleaned = clean_speech_text(&r);
    string_to_jstring(env, &cleaned)
}

/// Zero-allocation single-pass PCM16 RMS + DC-offset-hysteresis ZCR (±4 deadzone).
/// Matches `ContinuousMicSession.computeRms` and `FullDuplexBargeInMonitor.computeZcr`.
pub fn compute_pcm_rms_and_zcr(samples: &[i16]) -> (f64, f64) {
    let n = samples.len();
    if n == 0 {
        return (0.0, 0.0);
    }
    const ZCR_DEADZONE: i32 = 4;
    let mut sum_sq: f64 = 0.0;
    let mut crossings: usize = 0;
    let mut prev_sign: i32 = 0;

    for &raw in samples {
        let s = raw as i32;
        let sf = raw as f64;
        sum_sq += sf * sf;

        let cur_sign = if s > ZCR_DEADZONE {
            1
        } else if s < -ZCR_DEADZONE {
            -1
        } else {
            prev_sign
        };
        if prev_sign != 0 && cur_sign != prev_sign {
            crossings += 1;
        }
        prev_sign = cur_sign;
    }

    let rms = (sum_sq / (n as f64)).sqrt();
    let zcr = if n <= 1 {
        0.0
    } else {
        (crossings as f64) / ((n - 1) as f64)
    };
    (rms, zcr)
}

/// Packs `(rms_f32_bits, zcr_f32_bits)` into a single `jlong` (lower=rms, upper=zcr)
/// for zero-allocation calls on the 20 ms microphone thread.
#[no_mangle]
pub unsafe extern "C" fn Java_ai_antigem_data_pro_AntiproRustCore_nativeComputePcmRmsZcr(
    env: *mut JNIEnv,
    _class: *mut c_void,
    samples_arr: *mut c_void,
    count: c_int,
) -> i64 {
    if env.is_null() || samples_arr.is_null() || count <= 0 {
        return 0;
    }
    let funcs = (*env).functions;
    if funcs.is_null() {
        return 0;
    }
    let fn_ptr = funcs as *const *const c_void;
    let get_elems: extern "C" fn(*mut JNIEnv, *mut c_void, *mut u8) -> *mut i16 =
        std::mem::transmute(*fn_ptr.add(186));
    let rel_elems: extern "C" fn(*mut JNIEnv, *mut c_void, *mut i16, c_int) =
        std::mem::transmute(*fn_ptr.add(194));

    let ptr = get_elems(env, samples_arr, std::ptr::null_mut());
    if ptr.is_null() {
        return 0;
    }
    let slice = std::slice::from_raw_parts(ptr, count as usize);
    let (rms, zcr) = compute_pcm_rms_and_zcr(slice);
    // JNI_ABORT (2): read-only access, skip copying back to JVM heap.
    rel_elems(env, samples_arr, ptr, 2);

    let lo = (rms as f32).to_bits() as u64;
    let hi = (zcr as f32).to_bits() as u64;
    ((hi << 32) | lo) as i64
}

/// Finds the largest valid UTF-8 char boundary <= `idx`.
fn floor_char_boundary(s: &str, mut idx: usize) -> usize {
    if idx >= s.len() {
        return s.len();
    }
    while idx > 0 && !s.is_char_boundary(idx) {
        idx -= 1;
    }
    idx
}

/// Splits text into a short first chunk (`<= first_cap` chars) for instant TTS start,
/// followed by balanced chunks (`<= next_cap` chars). Safe on UTF-8 / Devanagari / emoji.
pub fn split_fast_start_chunks(text: &str, first_cap: usize, next_cap: usize) -> Vec<String> {
    let clean = text.trim();
    if clean.is_empty() {
        return Vec::new();
    }
    let fcap = first_cap.max(24);
    let ncap = next_cap.max(64);
    let total_chars = clean.chars().count();
    if total_chars <= fcap {
        return vec![clean.to_string()];
    }

    let char_byte = |char_idx: usize| -> usize {
        clean.char_indices().nth(char_idx).map(|(b, _)| b).unwrap_or(clean.len())
    };
    let mut out = Vec::new();
    let mut start_byte = 0usize;
    let mut is_first = true;

    while start_byte < clean.len() {
        while start_byte < clean.len() {
            let ch = clean[start_byte..].chars().next().unwrap();
            if ch.is_whitespace() {
                start_byte += ch.len_utf8();
            } else {
                break;
            }
        }
        if start_byte >= clean.len() {
            break;
        }
        let rest = &clean[start_byte..];
        let cap = if is_first { fcap } else { ncap };
        let rest_chars = rest.chars().count();
        if rest_chars <= cap {
            out.push(rest.trim().to_string());
            break;
        }
        let max_byte = char_byte(clean[..start_byte].chars().count() + cap) - start_byte;
        let window = &rest[..floor_char_boundary(rest, max_byte)];

        let mut split_at = None;
        let min_sentence = if is_first { 12 } else { cap / 3 };
        let min_clause = if is_first { 18 } else { cap / 3 };
        let min_space = if is_first { 12 } else { cap / 3 };

        if let Some((idx, ch)) = window
            .char_indices()
            .rev()
            .find(|(_, c)| matches!(c, '.' | '!' | '?' | '。' | '！' | '？' | '।'))
        {
            if window[..idx].chars().count() >= min_sentence {
                split_at = Some(idx + ch.len_utf8());
            }
        }
        if split_at.is_none() && is_first {
            if let Some((idx, ch)) = window
                .char_indices()
                .rev()
                .find(|(_, c)| matches!(c, ',' | ';' | ':' | '—' | '–'))
            {
                if window[..idx].chars().count() >= min_clause {
                    split_at = Some(idx + ch.len_utf8());
                }
            }
        }
        if split_at.is_none() {
            if let Some((idx, _)) = window.char_indices().rev().find(|(_, c)| *c == ' ') {
                if window[..idx].chars().count() >= min_space {
                    split_at = Some(idx);
                }
            }
        }
        let cut = split_at.unwrap_or(window.len()).max(
            rest.chars().next().map(|c| c.len_utf8()).unwrap_or(1),
        );
        let piece = rest[..cut].trim();
        if !piece.is_empty() {
            out.push(piece.to_string());
        }
        start_byte += cut;
        is_first = false;
    }
    out
}

fn is_supported_code_ext(ext: &str) -> bool {
    matches!(
        ext,
        "kt" | "kts" | "java" | "py" | "js" | "ts" | "tsx" | "jsx" | "rs" | "go"
    )
}

fn is_skip_dir_name(name: &str) -> bool {
    matches!(
        name,
        ".git" | "build" | "target" | "node_modules" | ".gradle" | ".idea" | "dist"
    )
}

fn extract_ident(rest: &str) -> Option<&str> {
    let trimmed = rest.trim_start();
    let mut chars = trimmed.char_indices();
    let (_, first) = chars.next()?;
    if !(first.is_ascii_alphabetic() || first == '_') {
        return None;
    }
    let mut end = first.len_utf8();
    for (idx, ch) in chars {
        if ch.is_ascii_alphanumeric() || ch == '_' {
            end = idx + ch.len_utf8();
        } else {
            break;
        }
    }
    Some(&trimmed[..end])
}

fn parse_symbol_decl(line: &str) -> Option<(&'static str, &str)> {
    let mut tokens = line.split_whitespace();
    while let Some(tok) = tokens.next() {
        match tok {
            "public" | "private" | "internal" | "protected" | "open" | "abstract"
            | "data" | "sealed" | "enum" | "export" | "default" | "pub" | "override"
            | "suspend" | "async" | "final" | "const" | "static" => continue,
            "class" | "interface" | "object" | "struct" | "trait" | "type" => {
                let name = tokens.next()?;
                let ident = extract_ident(name)?;
                return Some(("class", ident));
            }
            "fun" | "def" | "fn" | "function" => {
                let name = tokens.next()?;
                let ident = extract_ident(name)?;
                return Some(("fn", ident));
            }
            _ => return None,
        }
    }
    None
}

/// Fast recursive source symbol indexer returning TSV:
/// First line: `FILES\t<count>`
/// Subsequent lines: `<symbol>\t<kind>\t<rel_path>\t<line>`
pub fn index_code_dir_tsv(root_dir: &str, max_files: usize, max_file_bytes: u64) -> String {
    let root = std::path::Path::new(root_dir);
    if !root.is_dir() {
        return "FILES\t0\n".to_string();
    }
    let cap_files = max_files.clamp(1, 2_000);
    let mut stack = vec![root.to_path_buf()];
    let mut file_count = 0usize;
    let mut body = String::with_capacity(8192);
    let mut per_key_count: HashMap<String, usize> = HashMap::with_capacity(256);

    while let Some(dir) = stack.pop() {
        if file_count >= cap_files {
            break;
        }
        let Ok(entries) = std::fs::read_dir(&dir) else {
            continue;
        };
        for entry in entries.flatten() {
            let path = entry.path();
            let Ok(ft) = entry.file_type() else {
                continue;
            };
            if ft.is_dir() {
                if let Some(name) = path.file_name().and_then(|n| n.to_str()) {
                    if !is_skip_dir_name(name) {
                        stack.push(path);
                    }
                }
            } else if ft.is_file() {
                let ext = path
                    .extension()
                    .and_then(|e| e.to_str())
                    .map(|e| e.to_ascii_lowercase())
                    .unwrap_or_default();
                if !is_supported_code_ext(&ext) {
                    continue;
                }
                let Ok(meta) = entry.metadata() else {
                    continue;
                };
                if meta.len() == 0 || meta.len() > max_file_bytes {
                    continue;
                }
                let Ok(content) = std::fs::read_to_string(&path) else {
                    continue;
                };
                let rel = path
                    .strip_prefix(root)
                    .unwrap_or(&path)
                    .to_string_lossy()
                    .replace('\t', " ");
                for (i, line) in content.lines().enumerate() {
                    if line.len() > 400 {
                        continue;
                    }
                    if let Some((kind, name)) = parse_symbol_decl(line) {
                        let key = name.to_ascii_lowercase();
                        let cnt = per_key_count.entry(key).or_insert(0);
                        if *cnt < 16 {
                            *cnt += 1;
                            body.push_str(name);
                            body.push('\t');
                            body.push_str(kind);
                            body.push('\t');
                            body.push_str(&rel);
                            body.push('\t');
                            body.push_str(&(i + 1).to_string());
                            body.push('\n');
                        }
                    }
                }
                file_count += 1;
                if file_count >= cap_files {
                    break;
                }
            }
        }
    }

    let mut out = String::with_capacity(body.len() + 32);
    out.push_str("FILES\t");
    out.push_str(&file_count.to_string());
    out.push('\n');
    out.push_str(&body);
    out
}

#[no_mangle]
pub unsafe extern "C" fn Java_ai_antigem_data_pro_AntiproRustCore_nativeSplitFastStart(
    env: *mut JNIEnv,
    _class: *mut c_void,
    text_js: *mut c_void,
    first_cap: c_int,
    next_cap: c_int,
) -> *mut c_void {
    let text = jstring_to_string(env, text_js);
    let chunks = split_fast_start_chunks(&text, first_cap.max(24) as usize, next_cap.max(64) as usize);
    let joined = chunks.join("\u{1E}");
    string_to_jstring(env, &joined)
}

#[no_mangle]
pub unsafe extern "C" fn Java_ai_antigem_data_pro_AntiproRustCore_nativeIndexCodeDir(
    env: *mut JNIEnv,
    _class: *mut c_void,
    root_js: *mut c_void,
    max_files: c_int,
    max_file_bytes: i64,
) -> *mut c_void {
    let root = jstring_to_string(env, root_js);
    let safe_bytes = if max_file_bytes > 0 {
        max_file_bytes as u64
    } else {
        256_000
    };
    let tsv = index_code_dir_tsv(&root, max_files.max(1) as usize, safe_bytes);
    string_to_jstring(env, &tsv)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn ignores_volatile_ids() {
        let p = "[e1] btn \"Wi-Fi\" @100,200\n[e2] tog \"On\" @900,200 on";
        let c = "[e9] btn \"Wi-Fi\" @100,200\n[e10] tog \"On\" @900,200 on";
        assert_eq!(diff_ui_trees(p, c, 80), "(no UI changes)");
    }

    #[test]
    fn reports_added_and_removed() {
        let p = "[e1] btn \"Connect\" @500,500";
        let c = "[e1] btn \"Disconnect\" @500,500\n[e2] txt \"Connected\" @500,600";
        let d = diff_ui_trees(p, c, 80);
        assert!(d.contains("UI diff (+2 / -1)"));
        assert!(d.contains("- [e1] btn \"Connect\" @500,500"));
        assert!(d.contains("+ [e1] btn \"Disconnect\" @500,500"));
    }

    #[test]
    fn digests_only_errors() {
        let raw = "Compiling...\nReading cache\ne: file.kt:12 Unresolved reference foo\nBUILD FAILED in 3s\n";
        let d = digest_build_log(raw, 20);
        assert!(d.contains("Unresolved reference"));
        assert!(d.contains("BUILD FAILED"));
        assert!(!d.contains("Reading cache"));
    }

    #[test]
    fn redacts_otp_secret_and_card() {
        let s = redact_sensitive("Your OTP is 482910 and token=abcdefghijkl123456");
        assert!(s.contains("[OTP_REDACTED]"));
        assert!(!s.contains("482910"));
        assert!(s.contains("[SECRET_REDACTED]"));
        assert!(!s.contains("abcdefghijkl123456"));
    }

    #[test]
    fn scores_memory_relevance() {
        let high = memory_search_score("signing keystore", "ai.antipro signing keystore sha256");
        let low = memory_search_score("signing keystore", "dark theme font scale");
        assert!(high > low);
    }

    #[test]
    fn outlines_kotlin_declarations() {
        let code = "package demo\nclass AuthService {\n  suspend fun refreshToken() {}\n}\n";
        let out = outline_code(code, 10);
        assert!(out.contains("L2: class AuthService"));
        assert!(out.contains("L3: fun refreshToken"));
    }

    #[test]
    fn trims_large_tool_output_preserving_errors() {
        let mut raw = String::new();
        for i in 0..200 {
            if i == 100 {
                raw.push_str("e: MainActivity.kt:42 Unresolved reference boom\n");
            } else {
                raw.push_str(&format!("line {} normal compiler output padding text\n", i));
            }
        }
        let trimmed = trim_tool_output(&raw, 1200);
        assert!(trimmed.len() <= 1300);
        assert!(trimmed.contains("Unresolved reference boom"));
        assert!(trimmed.contains("trimmed"));
    }

    #[test]
    fn scans_outbound_keys_and_aadhaar() {
        let s = scan_and_redact_outbound(
            "key sk-ant1234567890abcdef token ghp_1234567890abcdefghij aadhaar 1234 5678 9012"
        );
        assert!(!s.contains("sk-ant1234567890abcdef"));
        assert!(!s.contains("ghp_1234567890abcdefghij"));
        assert!(!s.contains("1234 5678 9012"));
        assert!(s.contains("[KEY_REDACTED]"));
        assert!(s.contains("[AADHAAR_REDACTED]"));
    }

    #[test]
    fn batch_scores_and_sorts_memory() {
        let tsv = "m1\tdark theme color\nm2\tai.antipro signing keystore cert\nm3\tkeystore backup\n";
        let res = batch_score_memory("signing keystore", tsv, 2);
        let first_line = res.lines().next().unwrap_or("");
        assert!(first_line.starts_with("m2\t"));
        assert_eq!(res.lines().count(), 2);
    }

    #[test]
    fn rtk_compresses_git_status_and_strips_hints() {
        let raw = "On branch main\nYour branch is up to date with 'origin/main'.\nChanges not staged for commit:\n  (use \"git add <file>...\" to update what will be committed)\n\tmodified:   app/src/Main.kt\nno changes added to commit\n";
        let out = compress_command_output("git status", raw, 1000);
        assert!(out.contains("modified:   app/src/Main.kt"));
        assert!(!out.contains("use \"git add"));
        assert!(!out.contains("Your branch is"));
    }

    #[test]
    fn rtk_compresses_gradle_build_preserving_error() {
        let raw = "> Task :app:preBuild UP-TO-DATE\n> Task :app:compileDebugKotlin\nDownloading https://repo.example/a.jar\ne: Foo.kt:9 Unresolved reference bar\nBUILD FAILED in 4s\n";
        let out = compress_command_output("./gradlew assembleDebug", raw, 1000);
        assert!(out.contains("Unresolved reference bar"));
        assert!(out.contains("BUILD FAILED"));
        assert!(!out.contains("Downloading"));
        assert!(out.contains("[rtk:"));
    }

    #[test]
    fn rtk_collapses_grep_matches_per_file() {
        let mut raw = String::new();
        for i in 1..=10 {
            raw.push_str(&format!("src/a.kt:{}: val x = {}\n", i, i));
        }
        let out = compress_command_output("rg val", &raw, 1000);
        assert!(out.contains("src/a.kt:1:"));
        assert!(out.contains("src/a.kt:4:"));
        assert!(!out.contains("src/a.kt:9:"));
        assert!(out.contains("6 extra match(es) collapsed"));
    }

    #[test]
    fn detects_devanagari_and_cleans_speech_markdown() {
        assert!(!has_devanagari("Hello world"));
        assert!(!has_devanagari("Aaj mausam accha hai"));
        assert!(has_devanagari("नमस्ते दुनिया"));
        assert!(has_devanagari("Hello नमस्ते"));

        let md = "# Title\n\nCheck **bold** and [Docs](https://example.com) https://foo.bar/baz\n```kotlin\nval x = 1\n```\n- item <b>one</b>";
        let cleaned = clean_speech_text(md);
        assert!(cleaned.contains("Title"));
        assert!(cleaned.contains("Check bold and Docs"));
        assert!(cleaned.contains("item one"));
        assert!(!cleaned.contains("https://"));
        assert!(!cleaned.contains("val x = 1"));
        assert!(!cleaned.contains("<b>"));
    }

    #[test]
    fn computes_pcm_rms_and_zcr_with_deadzone() {
        assert_eq!(compute_pcm_rms_and_zcr(&[]), (0.0, 0.0));
        // Tiny DC jitter inside ±4 deadzone has 0 crossings
        let jitter = [2i16, -2, 3, -3, 1, -1];
        let (rms_j, zcr_j) = compute_pcm_rms_and_zcr(&jitter);
        assert!(rms_j > 0.0);
        assert_eq!(zcr_j, 0.0);
        // Alternating loud wave crosses every sample
        let wave = [1000i16, -1000, 1000, -1000, 1000];
        let (rms_w, zcr_w) = compute_pcm_rms_and_zcr(&wave);
        assert!((rms_w - 1000.0).abs() < 0.01);
        assert!((zcr_w - 1.0).abs() < 0.001);
    }

    #[test]
    fn splits_fast_start_short_first_then_tail() {
        let text = "Sure thing, I got it. Here is the full explanation of how the parallel audio pipeline removes dead air cleanly.";
        let parts = split_fast_start_chunks(text, 64, 80);
        assert!(parts.len() >= 2);
        assert_eq!(parts[0], "Sure thing, I got it.");
        assert!(parts.iter().skip(1).all(|p| p.chars().count() <= 80));
    }

    #[test]
    fn splits_fast_start_utf8_safe_and_long_words() {
        let hi = "नमस्ते दोस्त, आज मैं आपकी मदद करने के लिए तैयार हूँ। चलिए शुरू करते हैं!";
        let parts = split_fast_start_chunks(hi, 32, 64);
        assert!(!parts.is_empty());
        assert!(parts.join(" ").contains("नमस्ते"));
        let long = "A".repeat(120);
        let lp = split_fast_start_chunks(&long, 30, 64);
        assert_eq!(lp.join(""), long);
    }

    #[test]
    fn indexes_code_dir_symbols_and_skips_build() {
        let tmp = std::env::temp_dir().join(format!("antipro_idx_test_{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&tmp);
        std::fs::create_dir_all(tmp.join("src")).unwrap();
        std::fs::create_dir_all(tmp.join("build")).unwrap();
        std::fs::write(tmp.join("src/App.kt"), "class FastEngine {\n  suspend fun boot() {}\n}\n").unwrap();
        std::fs::write(tmp.join("build/Ignored.kt"), "class ShouldSkip {}\n").unwrap();
        let tsv = index_code_dir_tsv(tmp.to_str().unwrap(), 100, 128_000);
        let _ = std::fs::remove_dir_all(&tmp);
        assert!(tsv.starts_with("FILES\t1\n"));
        assert!(tsv.contains("FastEngine\tclass\tsrc/App.kt\t1"));
        assert!(tsv.contains("boot\tfn\tsrc/App.kt\t2"));
        assert!(!tsv.contains("ShouldSkip"));
    }

    #[test]
    fn expands_spoken_symbols_in_clean_speech_text() {
        let s = "Price ₹500 -> 20% off & speed >= 2x != 0";
        let out = clean_speech_text(s);
        assert!(out.contains("rupees 500"), "got: {out}");
        assert!(out.contains("to 20 percent"), "got: {out}");
        assert!(out.contains("and speed greater or equal 2x not equal 0"), "got: {out}");
    }

    #[test]
    fn pcm16_to_float_and_rms_matches_expected() {
        let src = [0i16, 16384i16, -16384i16, 0i16];
        let mut dst = [0.0f32; 4];
        let rms = pcm16_to_float_and_rms(&src, &mut dst);
        assert!((dst[1] - 0.5).abs() < 1e-4);
        assert!((dst[2] + 0.5).abs() < 1e-4);
        let expected_rms = ((0.25f32 + 0.25f32) / 4.0f32).sqrt();
        assert!((rms - expected_rms).abs() < 1e-4);
    }

    #[test]
    fn pcm16_gain_boosts_quiet_and_soft_clips_loud() {
        let quiet = [3277i16, -3277i16]; // ~0.1
        let mut dst = [0.0f32; 2];
        let rms_q = pcm16_to_float_gain_and_rms(&quiet, &mut dst, 2.0);
        assert!(dst[0] > 0.18 && dst[0] < 0.22, "got {}", dst[0]);
        assert!(rms_q > 0.18);

        let loud = [32000i16, -32000i16];
        let _ = pcm16_to_float_gain_and_rms(&loud, &mut dst, 4.0);
        assert!(dst[0] <= 1.0 && dst[0] > 0.9, "got {}", dst[0]);
        assert!(dst[1] >= -1.0 && dst[1] < -0.9, "got {}", dst[1]);
    }

    #[test]
    fn distills_html_strips_scripts_nav_and_preserves_content() {
        let html = "<html><head><title>Doc</title><script>var x=1;</script><style>.a{color:red}</style></head>\
            <body><nav>Home | Menu</nav><main><h1>Fast Search</h1><p>Hello &amp; welcome to <b>AntiGem</b>.</p>\
            <ul><li>One</li><li>Two</li></ul></main><footer>Copyright 2026</footer></body></html>";
        let md = distill_html_to_markdown(html, 4000);
        assert!(md.contains("# Fast Search"), "got: {md}");
        assert!(md.contains("Hello & welcome to AntiGem"), "got: {md}");
        assert!(md.contains("- One"), "got: {md}");
        assert!(!md.contains("var x=1"), "script leaked: {md}");
        assert!(!md.contains("color:red"), "style leaked: {md}");
        assert!(!md.contains("Copyright 2026"), "footer leaked: {md}");
        assert!(!md.contains("Home | Menu"), "nav leaked: {md}");
    }

    #[test]
    fn distill_html_respects_max_chars_and_utf8() {
        let html = format!("<p>{}</p>", "नमस्ते दुनिया ".repeat(40));
        let md = distill_html_to_markdown(&html, 60);
        assert!(md.chars().count() <= 60, "len={}", md.chars().count());
        assert!(!md.is_empty());
    }
}

/// Fast single-pass HTML-to-Markdown distiller for free LLM web fetching.
/// Strips `<script>`, `<style>`, `<noscript>`, `<svg>`, `<nav>`, `<footer>`, `<header>`,
/// HTML comments, and tags, decodes common entities, and truncates safely on UTF-8 boundaries.
pub fn distill_html_to_markdown(html: &str, max_chars: usize) -> String {
    if html.is_empty() || max_chars == 0 {
        return String::new();
    }
    let bytes = html.as_bytes();
    let len = bytes.len();
    let mut i = 0usize;
    let mut out = String::with_capacity(html.len().min(max_chars.saturating_mul(3)));
    let mut skip_tag: Option<&'static str> = None;
    let mut last_ws = true;
    let mut char_count = 0usize;

    let push_ws = |buf: &mut String, lws: &mut bool, cc: &mut usize, newline: bool| {
        if *cc >= max_chars {
            return;
        }
        if newline {
            while buf.ends_with(' ') {
                buf.pop();
                *cc = cc.saturating_sub(1);
            }
            if !buf.ends_with('\n') && !buf.is_empty() {
                buf.push('\n');
                *cc += 1;
            }
            *lws = true;
        } else if !*lws && !buf.is_empty() {
            buf.push(' ');
            *cc += 1;
            *lws = true;
        }
    };

    while i < len && char_count < max_chars {
        if let Some(target) = skip_tag {
            if bytes[i] == b'<' && i + 2 + target.len() < len && bytes[i + 1] == b'/' {
                let end_slice = &html[i + 2..];
                if end_slice.len() >= target.len()
                    && end_slice[..target.len()].eq_ignore_ascii_case(target)
                {
                    if let Some(gt) = end_slice.find('>') {
                        i += 2 + gt + 1;
                        skip_tag = None;
                        continue;
                    }
                }
            }
            i += html[i..].chars().next().map(|c| c.len_utf8()).unwrap_or(1);
            continue;
        }

        if bytes[i] == b'<' {
            // Skip HTML comments <!-- ... -->
            if html[i..].starts_with("<!--") {
                if let Some(end) = html[i + 4..].find("-->") {
                    i += 4 + end + 3;
                    continue;
                }
                break;
            }
            if let Some(rel_gt) = html[i..].find('>') {
                let tag_raw = &html[i + 1..i + rel_gt];
                let tag_trim = tag_raw.trim();
                let is_close = tag_trim.starts_with('/');
                let name_start = if is_close { tag_trim[1..].trim_start() } else { tag_trim };
                let tag_name: String = name_start
                    .chars()
                    .take_while(|c| c.is_ascii_alphanumeric())
                    .map(|c| c.to_ascii_lowercase())
                    .collect();
                i += rel_gt + 1;

                if !is_close {
                    match tag_name.as_str() {
                        "script" => { skip_tag = Some("script"); continue; }
                        "style" => { skip_tag = Some("style"); continue; }
                        "noscript" => { skip_tag = Some("noscript"); continue; }
                        "svg" => { skip_tag = Some("svg"); continue; }
                        "nav" => { skip_tag = Some("nav"); continue; }
                        "footer" => { skip_tag = Some("footer"); continue; }
                        "header" => { skip_tag = Some("header"); continue; }
                        "h1" => {
                            push_ws(&mut out, &mut last_ws, &mut char_count, true);
                            for ch in "# ".chars() { if char_count < max_chars { out.push(ch); char_count += 1; } }
                            last_ws = true;
                        }
                        "h2" => {
                            push_ws(&mut out, &mut last_ws, &mut char_count, true);
                            for ch in "## ".chars() { if char_count < max_chars { out.push(ch); char_count += 1; } }
                            last_ws = true;
                        }
                        "h3" => {
                            push_ws(&mut out, &mut last_ws, &mut char_count, true);
                            for ch in "### ".chars() { if char_count < max_chars { out.push(ch); char_count += 1; } }
                            last_ws = true;
                        }
                        "li" => {
                            push_ws(&mut out, &mut last_ws, &mut char_count, true);
                            for ch in "- ".chars() { if char_count < max_chars { out.push(ch); char_count += 1; } }
                            last_ws = true;
                        }
                        "p" | "div" | "br" | "tr" | "section" | "article" | "main" | "pre" | "blockquote" => {
                            push_ws(&mut out, &mut last_ws, &mut char_count, true);
                        }
                        "td" | "th" => push_ws(&mut out, &mut last_ws, &mut char_count, false),
                        _ => {}
                    }
                } else {
                    match tag_name.as_str() {
                        "h1" | "h2" | "h3" | "p" | "div" | "li" | "tr" | "section" | "article" | "pre" | "blockquote" => {
                            push_ws(&mut out, &mut last_ws, &mut char_count, true);
                        }
                        _ => {}
                    }
                }
                continue;
            }
        }

        // Decode common HTML entities inline
        if bytes[i] == b'&' {
            let rest = &html[i..];
            let decoded = if rest.starts_with("&amp;") { Some(('&', 5)) }
                else if rest.starts_with("&lt;") { Some(('<', 4)) }
                else if rest.starts_with("&gt;") { Some(('>', 4)) }
                else if rest.starts_with("&quot;") { Some(('"', 6)) }
                else if rest.starts_with("&#39;") || rest.starts_with("&apos;") {
                    Some(('\'', if rest.starts_with("&#39;") { 5 } else { 6 }))
                } else if rest.starts_with("&nbsp;") { Some((' ', 6)) }
                else { None };
            if let Some((ch, step)) = decoded {
                if ch == ' ' {
                    push_ws(&mut out, &mut last_ws, &mut char_count, false);
                } else {
                    out.push(ch);
                    char_count += 1;
                    last_ws = false;
                }
                i += step;
                continue;
            }
        }

        let ch = html[i..].chars().next().unwrap();
        i += ch.len_utf8();
        if ch.is_whitespace() {
            push_ws(&mut out, &mut last_ws, &mut char_count, false);
        } else {
            out.push(ch);
            char_count += 1;
            last_ws = false;
        }
    }
    out.trim().to_string()
}

#[no_mangle]
pub unsafe extern "C" fn Java_ai_antigem_data_pro_AntiproRustCore_nativeDistillHtml(
    env: *mut JNIEnv,
    _class: *mut c_void,
    html_js: *mut c_void,
    max_chars: c_int,
) -> *mut c_void {
    let html = jstring_to_string(env, html_js);
    let cap = if max_chars > 0 { max_chars as usize } else { 12_000 };
    let md = distill_html_to_markdown(&html, cap);
    string_to_jstring(env, &md)
}

/// Converts signed 16-bit PCM shorts to normalized floats in `[-1.0, 1.0]` with optional
/// gain (`0.5..=4.0`) and smooth `tanh` soft-clipping above ±0.85, returning RMS.
pub fn pcm16_to_float_gain_and_rms(src: &[i16], dst: &mut [f32], gain: f32) -> f32 {
    let n = src.len().min(dst.len());
    if n == 0 {
        return 0.0;
    }
    let g = if gain.is_finite() { gain.clamp(0.5, 4.0) } else { 1.0 };
    let mut sum_sq = 0.0f64;
    for i in 0..n {
        let raw = (src[i] as f32 / 32768.0) * g;
        let v = if raw.abs() <= 0.85 {
            raw
        } else {
            // Smooth soft-knee compression into [-1.0, 1.0] so boosted voice doesn't hard-clip.
            let sign = raw.signum();
            let over = (raw.abs() - 0.85) / 0.15;
            sign * (0.85 + 0.15 * over.tanh())
        }
        .clamp(-1.0, 1.0);
        dst[i] = v;
        sum_sq += (v as f64) * (v as f64);
    }
    (sum_sq / (n as f64)).sqrt() as f32
}

/// Converts signed 16-bit PCM shorts to normalized floats in `[-1.0, 1.0]` and returns RMS
/// in a single cache-friendly pass.
pub fn pcm16_to_float_and_rms(src: &[i16], dst: &mut [f32]) -> f32 {
    pcm16_to_float_gain_and_rms(src, dst, 1.0)
}

#[no_mangle]
pub unsafe extern "C" fn Java_ai_antigem_data_pro_AntiproRustCore_nativePcm16ToFloatAndRms(
    env: *mut JNIEnv,
    _class: *mut c_void,
    src_arr: *mut c_void,
    dst_arr: *mut c_void,
    count: c_int,
) -> f32 {
    Java_ai_antigem_data_pro_AntiproRustCore_nativePcm16ToFloatGainAndRms(
        env, _class, src_arr, dst_arr, count, 1.0,
    )
}

#[no_mangle]
pub unsafe extern "C" fn Java_ai_antigem_data_pro_AntiproRustCore_nativePcm16ToFloatGainAndRms(
    env: *mut JNIEnv,
    _class: *mut c_void,
    src_arr: *mut c_void,
    dst_arr: *mut c_void,
    count: c_int,
    gain: f32,
) -> f32 {
    if env.is_null() || src_arr.is_null() || dst_arr.is_null() || count <= 0 {
        return 0.0;
    }
    let funcs = (*env).functions;
    if funcs.is_null() {
        return 0.0;
    }
    let fn_ptr = funcs as *const *const c_void;
    let get_short_elems: extern "C" fn(*mut JNIEnv, *mut c_void, *mut u8) -> *mut i16 =
        std::mem::transmute(*fn_ptr.add(186));
    let rel_short_elems: extern "C" fn(*mut JNIEnv, *mut c_void, *mut i16, c_int) =
        std::mem::transmute(*fn_ptr.add(194));
    let get_float_elems: extern "C" fn(*mut JNIEnv, *mut c_void, *mut u8) -> *mut f32 =
        std::mem::transmute(*fn_ptr.add(189));
    let rel_float_elems: extern "C" fn(*mut JNIEnv, *mut c_void, *mut f32, c_int) =
        std::mem::transmute(*fn_ptr.add(197));

    let src_ptr = get_short_elems(env, src_arr, std::ptr::null_mut());
    if src_ptr.is_null() {
        return 0.0;
    }
    let dst_ptr = get_float_elems(env, dst_arr, std::ptr::null_mut());
    if dst_ptr.is_null() {
        rel_short_elems(env, src_arr, src_ptr, 2);
        return 0.0;
    }
    let n = count as usize;
    let src_slice = std::slice::from_raw_parts(src_ptr, n);
    let dst_slice = std::slice::from_raw_parts_mut(dst_ptr, n);
    let rms = pcm16_to_float_gain_and_rms(src_slice, dst_slice, gain);
    rel_short_elems(env, src_arr, src_ptr, 2);
    rel_float_elems(env, dst_arr, dst_ptr, 0);
    rms
}

pub mod guard;

#[no_mangle]
pub unsafe extern "C" fn Java_ai_antigem_data_pro_AntiproRustCore_nativeGuardEvalCommand(
    env: *mut JNIEnv,
    _class: *mut c_void,
    command: *mut c_void,
) -> *mut c_void {
    let cmd = jstring_to_string(env, command);
    let res = guard::eval_shell_command(&cmd);
    string_to_jstring(env, &res)
}

#[no_mangle]
pub unsafe extern "C" fn Java_ai_antigem_data_pro_AntiproRustCore_nativeGuardCheckPath(
    env: *mut JNIEnv,
    _class: *mut c_void,
    raw_path: *mut c_void,
    workspace_root: *mut c_void,
    is_write: u8,
    profile: *mut c_void,
) -> *mut c_void {
    let path = jstring_to_string(env, raw_path);
    let root = jstring_to_string(env, workspace_root);
    let prof = jstring_to_string(env, profile);
    let res = guard::check_path(&path, &root, is_write != 0, &prof);
    string_to_jstring(env, res)
}


