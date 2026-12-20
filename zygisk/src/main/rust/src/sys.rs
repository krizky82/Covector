//! Thin, bounded wrappers over the OS calls the companion needs. Everything here that waits takes an
//! absolute monotonic deadline (see [`mono_ms`]); nothing blocks without one.

use std::ffi::{CStr, CString};
use std::io;
use std::os::fd::{AsRawFd, FromRawFd, OwnedFd, RawFd};
use std::sync::OnceLock;
use std::time::Instant;

use crate::protocol::{HEADER_SIZE, MAX_MODULES, MAX_MSG};

/// Monotonic milliseconds since an arbitrary start (only differences matter).
pub fn mono_ms() -> i64 {
    static START: OnceLock<Instant> = OnceLock::new();
    START.get_or_init(Instant::now).elapsed().as_millis() as i64
}

/// Wall-clock milliseconds since the epoch.
pub fn wall_ms() -> i64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_millis() as i64)
        .unwrap_or(0)
}

fn errno() -> i32 {
    io::Error::last_os_error().raw_os_error().unwrap_or(0)
}

/// Waits until `fd` is ready for `events` (or hung up / errored). False on timeout or poll failure.
pub fn wait_fd(fd: RawFd, events: i16, deadline: i64) -> bool {
    loop {
        let left = deadline - mono_ms();
        if left <= 0 {
            return false;
        }
        let mut p = libc::pollfd { fd, events, revents: 0 };
        let r = unsafe { libc::poll(&mut p, 1, left.min(i32::MAX as i64) as i32) };
        if r > 0 {
            return true;
        }
        if r == 0 || errno() != libc::EINTR {
            return false;
        }
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Io {
    Ok,
    /// Clean EOF before any byte of this read.
    Eof,
    Fail,
}

/// Room for `MAX_MODULES` fds of ancillary data, suitably aligned.
const CBUF_WORDS: usize = 16;

/// Reads exactly `buf.len()` bytes before `deadline`. SCM_RIGHTS fds received on the way are appended
/// to `fds` (or closed if `fds` is `None`). More than `MAX_MODULES` fds, or truncated control data, is
/// a failure (fds already received stay in `fds`, so the owner closes them).
pub fn recv_exact(fd: RawFd, buf: &mut [u8], deadline: i64, mut fds: Option<&mut Vec<OwnedFd>>) -> Io {
    let n = buf.len();
    let mut got = 0;
    while got < n {
        if !wait_fd(fd, libc::POLLIN, deadline) {
            return Io::Fail;
        }
        let mut iov = libc::iovec { iov_base: buf[got..].as_mut_ptr().cast(), iov_len: n - got };
        let mut cbuf = [0u64; CBUF_WORDS];
        let mut m: libc::msghdr = unsafe { std::mem::zeroed() };
        m.msg_iov = &mut iov;
        m.msg_iovlen = 1;
        m.msg_control = cbuf.as_mut_ptr().cast();
        m.msg_controllen = std::mem::size_of_val(&cbuf) as _;
        let r = unsafe { libc::recvmsg(fd, &mut m, libc::MSG_DONTWAIT | libc::MSG_CMSG_CLOEXEC) };
        if r < 0 {
            match errno() {
                libc::EAGAIN | libc::EINTR => continue,
                _ => return Io::Fail,
            }
        }
        let mut overflow = false;
        unsafe {
            let mut c = libc::CMSG_FIRSTHDR(&m);
            while !c.is_null() {
                if (*c).cmsg_level == libc::SOL_SOCKET && (*c).cmsg_type == libc::SCM_RIGHTS {
                    let base = libc::CMSG_LEN(0) as usize;
                    let total = (*c).cmsg_len as usize;
                    if total < base {
                        overflow = true;
                        c = libc::CMSG_NXTHDR(&m, c);
                        continue;
                    }
                    let k = (total - base) / std::mem::size_of::<RawFd>();
                    let data = libc::CMSG_DATA(c) as *const RawFd;
                    for i in 0..k {
                        let f = std::ptr::read_unaligned(data.add(i));
                        // The kernel gave us ownership of every received fd, so each is wrapped at once.
                        let owned = OwnedFd::from_raw_fd(f);
                        match fds.as_deref_mut() {
                            Some(list) if list.len() < MAX_MODULES => list.push(owned),
                            Some(_) => overflow = true, // dropped (closed) below with `owned`
                            None => {}
                        }
                    }
                }
                c = libc::CMSG_NXTHDR(&m, c);
            }
        }
        if overflow || (m.msg_flags & libc::MSG_CTRUNC) != 0 {
            return Io::Fail;
        }
        if r == 0 {
            return if got == 0 { Io::Eof } else { Io::Fail };
        }
        got += r as usize;
    }
    Io::Ok
}

/// Reads one whole frame (header + payload, <= `MAX_MSG`). Magic and type are left to the decoders.
pub fn recv_frame(fd: RawFd, deadline: i64, fds: Option<&mut Vec<OwnedFd>>) -> (Io, Vec<u8>) {
    let mut head = vec![0u8; HEADER_SIZE];
    let mut fds = fds;
    let r = recv_exact(fd, &mut head, deadline, fds.as_deref_mut());
    if r != Io::Ok {
        return (r, head);
    }
    let plen = u32::from_le_bytes([head[8], head[9], head[10], head[11]]) as usize;
    if plen > MAX_MSG - HEADER_SIZE {
        return (Io::Fail, head);
    }
    if plen == 0 {
        return (Io::Ok, head);
    }
    head.resize(HEADER_SIZE + plen, 0);
    let r = recv_exact(fd, &mut head[HEADER_SIZE..], deadline, fds);
    (if r == Io::Ok { Io::Ok } else { Io::Fail }, head)
}

/// Sends all bytes before `deadline`; `fds` ride on the first chunk that is actually sent.
pub fn send_all(fd: RawFd, bytes: &[u8], fds: &[RawFd], deadline: i64) -> bool {
    if fds.len() > MAX_MODULES {
        return false;
    }
    let mut off = 0;
    let mut fds_sent = fds.is_empty();
    while off < bytes.len() {
        let mut iov = libc::iovec { iov_base: bytes[off..].as_ptr() as *mut _, iov_len: bytes.len() - off };
        let mut cbuf = [0u64; CBUF_WORDS];
        let mut m: libc::msghdr = unsafe { std::mem::zeroed() };
        m.msg_iov = &mut iov;
        m.msg_iovlen = 1;
        if !fds_sent {
            let payload = std::mem::size_of_val(fds);
            unsafe {
                m.msg_control = cbuf.as_mut_ptr().cast();
                m.msg_controllen = libc::CMSG_SPACE(payload as u32) as _;
                let c = libc::CMSG_FIRSTHDR(&m);
                (*c).cmsg_level = libc::SOL_SOCKET;
                (*c).cmsg_type = libc::SCM_RIGHTS;
                (*c).cmsg_len = libc::CMSG_LEN(payload as u32) as _;
                std::ptr::copy_nonoverlapping(fds.as_ptr().cast::<u8>(), libc::CMSG_DATA(c), payload);
            }
        }
        let r = unsafe { libc::sendmsg(fd, &m, libc::MSG_DONTWAIT | libc::MSG_NOSIGNAL) };
        if r < 0 {
            match errno() {
                libc::EINTR => continue,
                libc::EAGAIN => {
                    if !wait_fd(fd, libc::POLLOUT, deadline) {
                        return false;
                    }
                    continue;
                }
                _ => return false,
            }
        }
        if r > 0 {
            fds_sent = true;
        }
        off += r as usize;
    }
    true
}

/// Connects to a unix stream socket with a timeout. The returned fd is blocking.
pub fn connect_unix(path: &str, timeout_ms: i32) -> Option<OwnedFd> {
    let c = CString::new(path).ok()?;
    connect_unix_c(&c, timeout_ms)
}

/// Same as [`connect_unix`], for callers that keep the path as a `CString` across connections.
pub fn connect_unix_c(path: &CStr, timeout_ms: i32) -> Option<OwnedFd> {
    let mut addr: libc::sockaddr_un = unsafe { std::mem::zeroed() };
    addr.sun_family = libc::AF_UNIX as _;
    let bytes = path.to_bytes_with_nul();
    if bytes.len() > addr.sun_path.len() || bytes.len() <= 1 {
        return None;
    }
    for (i, b) in bytes.iter().enumerate() {
        addr.sun_path[i] = *b as _;
    }
    let raw = unsafe { libc::socket(libc::AF_UNIX, libc::SOCK_STREAM | libc::SOCK_CLOEXEC | libc::SOCK_NONBLOCK, 0) };
    if raw < 0 {
        return None;
    }
    let fd = unsafe { OwnedFd::from_raw_fd(raw) };
    let mut r;
    loop {
        r = unsafe {
            libc::connect(fd.as_raw_fd(), (&addr as *const libc::sockaddr_un).cast(), std::mem::size_of::<libc::sockaddr_un>() as libc::socklen_t)
        };
        if !(r != 0 && errno() == libc::EINTR) {
            break;
        }
    }
    if r != 0 {
        if errno() != libc::EINPROGRESS {
            return None; // including EAGAIN: backlog full
        }
        if !wait_fd(fd.as_raw_fd(), libc::POLLOUT, mono_ms() + timeout_ms as i64) {
            return None;
        }
        let mut err: i32 = 0;
        let mut len = std::mem::size_of::<i32>() as libc::socklen_t;
        let ok = unsafe { libc::getsockopt(fd.as_raw_fd(), libc::SOL_SOCKET, libc::SO_ERROR, (&mut err as *mut i32).cast(), &mut len) };
        if ok != 0 || err != 0 {
            return None;
        }
    }
    let fl = unsafe { libc::fcntl(fd.as_raw_fd(), libc::F_GETFL) };
    if fl < 0 || unsafe { libc::fcntl(fd.as_raw_fd(), libc::F_SETFL, fl & !libc::O_NONBLOCK) } != 0 {
        return None;
    }
    Some(fd)
}

/// (uid, pid) of the peer of a unix socket, from the kernel.
pub fn peer_cred(fd: RawFd) -> Option<(u32, i32)> {
    let mut cr: libc::ucred = unsafe { std::mem::zeroed() };
    let mut len = std::mem::size_of::<libc::ucred>() as libc::socklen_t;
    let r = unsafe { libc::getsockopt(fd, libc::SOL_SOCKET, libc::SO_PEERCRED, (&mut cr as *mut libc::ucred).cast(), &mut len) };
    (r == 0 && len as usize == std::mem::size_of::<libc::ucred>() && cr.pid > 0).then_some((cr.uid, cr.pid))
}

/// True while the peer has not closed its end (unread data does not count as closed).
pub fn peer_open(fd: RawFd) -> bool {
    let mut p = libc::pollfd { fd, events: libc::POLLIN, revents: 0 };
    let mut r;
    loop {
        r = unsafe { libc::poll(&mut p, 1, 0) };
        if !(r < 0 && errno() == libc::EINTR) {
            break;
        }
    }
    if r < 0 {
        return false;
    }
    if r == 0 {
        return true;
    }
    if p.revents & (libc::POLLHUP | libc::POLLERR | libc::POLLNVAL) != 0 {
        return false;
    }
    let mut c = 0u8;
    let n = unsafe { libc::recv(fd, (&mut c as *mut u8).cast(), 1, libc::MSG_PEEK | libc::MSG_DONTWAIT) };
    if n == 0 {
        return false;
    }
    n > 0 || matches!(errno(), libc::EAGAIN | libc::EINTR)
}

/// A live (not zombie, not dead) process, from /proc/<pid>/stat.
pub fn pid_alive(pid: i32) -> bool {
    let Ok(s) = std::fs::read(format!("/proc/{pid}/stat")) else { return false };
    let Some(rp) = s.iter().rposition(|&b| b == b')') else { return false };
    match s.get(rp + 2) {
        Some(&st) => !matches!(st, b'Z' | b'X' | b'x'),
        None => false,
    }
}

/// Real uid of `pid` from /proc/<pid>/status, or -1.
pub fn pid_uid(pid: i32) -> i64 {
    if pid <= 0 {
        return -1;
    }
    let Ok(s) = std::fs::read_to_string(format!("/proc/{pid}/status")) else { return -1 };
    s.lines()
        .find_map(|l| l.strip_prefix("Uid:"))
        .and_then(|r| r.split_whitespace().next())
        .and_then(|v| v.parse::<u32>().ok())
        .map(i64::from)
        .unwrap_or(-1)
}

/// Blocks until `pid` exits or `ms` elapsed: one pidfd poll instead of a poll loop. Without
/// pidfd_open (Linux < 5.3) it sleeps at most a second, so the caller re-checks about once a second.
/// The kernel makes pidfds close-on-exec; passing O_CLOEXEC here is rejected with EINVAL.
pub fn wait_exit(pid: i32, ms: i32) {
    let raw = unsafe { libc::syscall(libc::SYS_pidfd_open, pid, 0) } as i32;
    if raw < 0 {
        std::thread::sleep(std::time::Duration::from_millis(ms.clamp(0, 1000) as u64));
        return;
    }
    let pfd = unsafe { OwnedFd::from_raw_fd(raw) };
    let mut p = libc::pollfd { fd: pfd.as_raw_fd(), events: libc::POLLIN, revents: 0 };
    loop {
        let r = unsafe { libc::poll(&mut p, 1, ms) };
        if !(r < 0 && errno() == libc::EINTR) {
            break;
        }
    }
}

pub fn kill(pid: i32, sig: i32) -> i32 {
    unsafe { libc::kill(pid, sig) }
}

/// True when `fd` refers to a regular file (memfd copies and installed APKs are both regular).
pub fn is_regular_fd(fd: RawFd) -> bool {
    let mut st: libc::stat = unsafe { std::mem::zeroed() };
    (unsafe { libc::fstat(fd, &mut st) }) == 0 && (st.st_mode & libc::S_IFMT) == libc::S_IFREG
}

/// Kills `pid` through a pidfd pinned and uid-verified in one shot, so a recycled pid cannot be
/// signalled. `None` means pidfd is unavailable or the signal failed, so the caller can fall back
/// to a plain kill; `Some(false)` is reserved for a confirmed uid mismatch (do not kill).
pub fn kill_verified(pid: i32, expected_uid: u32) -> Option<bool> {
    if pid <= 1 {
        return None;
    }
    let raw = unsafe { libc::syscall(libc::SYS_pidfd_open, pid, 0) } as i32;
    if raw < 0 {
        return None;
    }
    let pfd = unsafe { OwnedFd::from_raw_fd(raw) };
    if pid_uid(pid) != i64::from(expected_uid) {
        return Some(false);
    }
    let sent = unsafe {
        libc::syscall(
            libc::SYS_pidfd_send_signal,
            pfd.as_raw_fd(),
            libc::SIGKILL,
            std::ptr::null::<libc::siginfo_t>(),
            0,
        )
    };
    if sent == 0 {
        Some(true)
    } else {
        None // signal failed: let the caller retry through kill_fn
    }
}

/// Relabels a memfd library fd so app domains may use it: the one type our policy (`sepolicy.rule`:
/// `allow * xposed_data {file dir} *`) opens to every domain. Failure only costs the app its module.
pub fn label_fd_for_apps(fd: RawFd) -> io::Result<()> {
    const CTX: &[u8] = b"u:object_r:xposed_data:s0\0";
    let name = CString::new("security.selinux").unwrap();
    let r = unsafe { libc::fsetxattr(fd, name.as_ptr(), CTX.as_ptr().cast(), CTX.len(), 0) };
    if r == 0 { Ok(()) } else { Err(io::Error::last_os_error()) }
}

/// Duplicates `fd` (close-on-exec, number >= 3) so the copy outlives the caller's close.
pub fn dup_cloexec(fd: RawFd) -> Option<OwnedFd> {
    let r = unsafe { libc::fcntl(fd, libc::F_DUPFD_CLOEXEC, 3) };
    (r >= 0).then(|| unsafe { OwnedFd::from_raw_fd(r) })
}
