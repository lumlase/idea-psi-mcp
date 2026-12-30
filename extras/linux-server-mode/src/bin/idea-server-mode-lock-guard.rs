//! Preserve live IDEA serverMode locks and quarantine unowned stale .pid/.port files.

use std::env;
use std::fs;
use std::io::{self, ErrorKind};
use std::os::unix::fs::FileTypeExt;
use std::path::Path;
use std::process::{Command, ExitCode};

use agent_idea_linux_server_mode::format_utc_compact;

fn path_exists(path: &Path) -> bool {
    fs::symlink_metadata(path).is_ok()
}

fn pid_matches_idea(pid_text: &str, idea_bin: &str) -> bool {
    let trimmed = pid_text.trim();
    if trimmed.is_empty() || !trimmed.bytes().all(|b| b.is_ascii_digit()) {
        return false;
    }
    let Ok(bytes) = fs::read(format!("/proc/{trimmed}/cmdline")) else {
        return false;
    };
    let joined = bytes
        .split(|&b| b == 0)
        .filter(|s| !s.is_empty())
        .map(|s| String::from_utf8_lossy(s))
        .collect::<Vec<_>>()
        .join(" ");
    joined.contains(idea_bin)
}

fn socket_is_active(socket_path: &Path) -> bool {
    let target = socket_path.to_string_lossy();
    let Ok(out) = Command::new("ss").args(["-lxH"]).output() else {
        eprintln!("idea lock guard: ss is unavailable; preserving {target}");
        return true;
    };
    if !out.status.success() {
        eprintln!("idea lock guard: ss is unavailable; preserving {target}");
        return true;
    }
    let text = String::from_utf8_lossy(&out.stdout);
    text.lines().any(|line| {
        line.split_whitespace()
            .any(|field| field == target.as_ref())
    })
}

fn move_path(source: &Path, destination: &Path) -> io::Result<()> {
    match fs::rename(source, destination) {
        Err(err) if err.kind() == ErrorKind::CrossesDevices => {
            let metadata = fs::symlink_metadata(source)?;
            let file_type = metadata.file_type();
            if file_type.is_file() {
                fs::copy(source, destination)?;
            } else if file_type.is_symlink() {
                std::os::unix::fs::symlink(fs::read_link(source)?, destination)?;
            } else if file_type.is_socket() {
                fs::write(destination, b"stale unix socket\n")?;
            } else {
                return Err(io::Error::new(
                    ErrorKind::InvalidInput,
                    "unsupported stale lock file type",
                ));
            }
            fs::remove_file(source)
        }
        result => result,
    }
}

fn guard(system_dir: &Path, state_dir: &Path, idea_bin: &str) -> i32 {
    let pid_file = system_dir.join(".pid");
    let port_socket = system_dir.join(".port");

    let recorded_pid = fs::read_to_string(&pid_file)
        .ok()
        .and_then(|s| s.lines().next().map(str::to_string))
        .unwrap_or_default();

    if !recorded_pid.is_empty() && pid_matches_idea(&recorded_pid, idea_bin) {
        eprintln!("idea lock guard: IDEA process {recorded_pid} still owns the system directory");
        return 10;
    }

    if path_exists(&port_socket) && socket_is_active(&port_socket) {
        eprintln!(
            "idea lock guard: active socket {} is preserved",
            port_socket.display()
        );
        return 10;
    }

    if !path_exists(&pid_file) && !path_exists(&port_socket) {
        return 0;
    }

    let quarantine_dir = state_dir.join(format!("{}-{}", format_utc_compact(), std::process::id()));
    if let Err(err) = fs::create_dir_all(&quarantine_dir) {
        eprintln!("idea lock guard: failed to create quarantine dir: {err}");
        return 1;
    }

    if path_exists(&pid_file)
        && let Err(err) = move_path(&pid_file, &quarantine_dir.join(".pid"))
    {
        eprintln!("idea lock guard: failed to quarantine .pid: {err}");
        return 1;
    }
    if path_exists(&port_socket)
        && let Err(err) = move_path(&port_socket, &quarantine_dir.join(".port"))
    {
        eprintln!("idea lock guard: failed to quarantine .port: {err}");
        return 1;
    }

    eprintln!(
        "idea lock guard: quarantined stale lock files in {}",
        quarantine_dir.display()
    );
    0
}

fn main() -> ExitCode {
    let args: Vec<String> = env::args().collect();
    if args.len() != 4 {
        eprintln!("usage: {} SYSTEM_DIR STATE_DIR IDEA_BIN", args[0]);
        return ExitCode::from(64);
    }
    let code = guard(Path::new(&args[1]), Path::new(&args[2]), &args[3]);
    ExitCode::from(code as u8)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::os::unix::net::UnixListener;
    use tempfile::TempDir;

    #[test]
    fn guard_quarantines_stale_pid_and_dead_socket() {
        let dir = TempDir::new().unwrap();
        let sys = dir.path().join("sys");
        let state = dir.path().join("state");
        fs::create_dir_all(&sys).unwrap();
        fs::write(sys.join(".pid"), "99999999\n").unwrap();
        fs::write(sys.join(".port"), "").unwrap();

        let code = guard(&sys, &state, "/nonexistent/idea");
        assert_eq!(code, 0);
        assert!(!sys.join(".pid").exists());
        assert!(!sys.join(".port").exists());
        assert_eq!(fs::read_dir(&state).unwrap().count(), 1);
    }

    #[test]
    fn guard_preserves_live_listening_socket() {
        let dir = TempDir::new().unwrap();
        let sys = dir.path().join("sys");
        let state = dir.path().join("state");
        fs::create_dir_all(&sys).unwrap();
        let sock_path = sys.join(".port");
        let _listener = UnixListener::bind(&sock_path).unwrap();

        let code = guard(&sys, &state, "/nonexistent/idea");
        assert_eq!(code, 10);
        assert!(sock_path.exists());
    }
}
