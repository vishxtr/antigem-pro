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
    static VER: &[u8] = b"antipro_core 0.2.0 (rust)\0";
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
    string_to_jstring(env, "antipro_core 0.2.0 (rust/arm64-v8a/16kb)")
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
}

