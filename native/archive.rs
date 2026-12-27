//! Decode into a fresh, app-private directory. Never let a codec choose output paths.
use flate2::read::MultiGzDecoder;
use jni::{
    objects::{JObject, JString},
    sys::jboolean,
    JNIEnv,
};
use std::{
    collections::HashSet,
    ffi::{c_char, c_void, CString},
    fs::{self, File},
    io::{self, Read, Seek, SeekFrom, Write},
    os::unix::ffi::OsStrExt,
    path::{Path, PathBuf},
    process::{Command, Stdio},
    thread,
    time::{Duration, Instant},
};

const COUNT: usize = 4096;
const ONE: u64 = 64 << 20;
const TOTAL: u64 = 256 << 20;
fn invalid() -> io::Error {
    io::Error::from(io::ErrorKind::InvalidData)
}
fn ensure(b: bool) -> io::Result<()> {
    if b {
        Ok(())
    } else {
        Err(invalid())
    }
}
fn name(raw: &str, dir: bool) -> io::Result<&str> {
    let s = if dir {
        raw.strip_suffix('/').unwrap_or(raw)
    } else {
        raw
    };
    ensure(
        s.len() <= 1024
            && !s.contains(['\\', ':'])
            && !s.chars().any(char::is_control)
            && s.split('/').count() <= 32
            && s.split('/')
                .all(|c| !matches!(c, "" | "." | "..") && c.len() <= 255),
    )?;
    Ok(s)
}
struct Output {
    root: PathBuf,
    left: u64,
    seen: HashSet<String>,
}
impl Output {
    fn put(&mut self, raw: &str, dir: bool, size: Option<u64>, input: impl Read) -> io::Result<()> {
        let s = name(raw, dir)?;
        ensure(self.seen.len() < COUNT && self.seen.insert(s.to_lowercase()))?;
        let dest = self.root.join(s);
        let max = self.left.min(ONE);
        ensure(size.unwrap_or(0) <= max)?;
        if dir {
            ensure(size.unwrap_or(0) == 0)?;
            return fs::create_dir_all(dest);
        }
        fs::create_dir_all(dest.parent().ok_or_else(invalid)?)?;
        let mut out = File::create_new(dest)?;
        let bytes = io::copy(&mut input.take(max + 1), &mut out)?;
        ensure(bytes <= max && size.unwrap_or(bytes) == bytes)?;
        self.left -= bytes;
        out.flush()
    }
}
fn unpack_tar(input: impl Read, out: &mut Output) -> io::Result<()> {
    let mut ar = tar::Archive::new(input.take(TOTAL + 8 * 1024 * 1024));
    for entry in ar.entries()?.raw(true) {
        let e = entry?;
        let kind = e.header().entry_type();
        ensure(kind.is_dir() || kind.is_file())?;
        let path = e.path_bytes().into_owned();
        out.put(
            std::str::from_utf8(&path).map_err(|_| invalid())?,
            kind.is_dir(),
            Some(e.size()),
            e,
        )?;
    }
    Ok(())
}
extern "C" {
    fn fm_read_seven(
        path: *const c_char,
        state: *mut c_void,
        sink: unsafe extern "C" fn(*mut c_void, *const u16, usize, i32, *const u8, usize) -> i32,
        limit: u64,
    ) -> i32;
}
// The C decoder owns the bounded slices and calls synchronously, once per entry.
unsafe extern "C" fn seven_sink(
    state: *mut c_void,
    key: *const u16,
    n: usize,
    dir: i32,
    data: *const u8,
    size: usize,
) -> i32 {
    let out = &mut *(state as *mut Output);
    let Ok(path) = String::from_utf16(std::slice::from_raw_parts(key, n)) else {
        return 0;
    };
    out.put(
        &path,
        dir != 0,
        Some(size as u64),
        std::slice::from_raw_parts(data, size),
    )
    .is_ok() as i32
}
// The A16 unrar tool can only print bytes. No shell, no filesystem extraction or password prompt.
fn rar_pipe<T>(
    src: &Path,
    entry: Option<&str>,
    deadline: Instant,
    read: impl FnOnce(std::process::ChildStdout) -> io::Result<T>,
) -> io::Result<T> {
    ensure(Instant::now() < deadline)?;
    let mut cmd = Command::new("/system_ext/bin/unrar");
    cmd.arg(if entry.is_some() { "p" } else { "lb" })
        .args(["-cfg-", "-p-", "-c-", "-idp", "-y", "--"])
        .arg(src);
    if let Some(s) = entry {
        cmd.arg(s);
    }
    let mut child = cmd
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::null())
        .spawn()?;
    let stream = child.stdout.take().ok_or_else(invalid)?;
    let (tx, rx) = std::sync::mpsc::channel();
    let watcher = thread::spawn(move || {
        while Instant::now() < deadline {
            if let Ok(Some(status)) = child.try_wait() {
                return status.success();
            }
            if rx.recv_timeout(Duration::from_millis(10)).is_ok() {
                break;
            }
        }
        let _ = child.kill();
        let _ = child.wait();
        false
    });
    let result = read(stream);
    if result.is_err() {
        let _ = tx.send(());
    }
    ensure(watcher.join().unwrap_or(false))?;
    result
}
fn unpack_rar(src: &Path, out: &mut Output) -> io::Result<()> {
    let end = Instant::now() + Duration::from_secs(45);
    let names = rar_pipe(src, None, end, |r| {
        let mut s = String::new();
        ensure(r.take(1048577).read_to_string(&mut s)? <= 1048576)?;
        Ok(s)
    })?;
    ensure(!names.is_empty() && names.lines().count() <= COUNT)?;
    for s in names.lines() {
        name(s, true)?;
        ensure(!s.contains(['*', '?', '@']) && !s.starts_with('-'))?;
    }
    for s in names.lines() {
        if s.ends_with('/')
            || names
                .lines()
                .any(|child| child.strip_prefix(s).is_some_and(|v| v.starts_with('/')))
        {
            out.put(s, true, None, io::empty())?;
        } else {
            rar_pipe(src, Some(s), end, |stream| out.put(s, false, None, stream))?;
        }
    }
    Ok(())
}
// Reject multi-disk/ZIP64 metadata and excessive central directories before
// the ZIP library allocates its file table. No supported input needs ZIP64.
fn zip_header(file: &mut File, len: u64) -> io::Result<usize> {
    ensure(len >= 22)?;
    let mut tail = vec![0; len.min(65557) as usize];
    file.seek(SeekFrom::End(-(tail.len() as i64)))?;
    file.read_exact(&mut tail)?;
    let pos = tail
        .windows(4)
        .rposition(|v| v == b"PK\x05\x06")
        .ok_or_else(invalid)?;
    let end = &tail[pos..];
    ensure(end.len() >= 22)?;
    let short = |i: usize| u16::from_le_bytes([end[i], end[i + 1]]) as usize;
    let word = |i: usize| (short(i) as u64) | ((short(i + 2) as u64) << 16);
    let count = short(10);
    ensure(
        short(4) == 0
            && short(6) == 0
            && short(8) == count
            && count <= COUNT
            && short(20) + 22 == end.len(),
    )?;
    ensure(word(12) <= 4 << 20 && word(16) + word(12) == len - end.len() as u64)?;
    file.seek(SeekFrom::Start(word(16)))?;
    for _ in 0..count {
        let mut h = [0u8; 46];
        file.read_exact(&mut h)?;
        let field = |i: usize| u16::from_le_bytes([h[i], h[i + 1]]) as i64;
        ensure(
            &h[..4] == b"PK\x01\x02" && field(28) <= 1024 && field(30) <= 16384 && field(34) == 0,
        )?;
        file.seek(SeekFrom::Current(field(28) + field(30) + field(32)))?;
    }
    ensure(file.stream_position()? == len - end.len() as u64)?;
    file.rewind()?;
    Ok(count)
}
fn unpack(src: &Path, root: &Path) -> io::Result<()> {
    let mut file = File::open(src)?;
    let len = file.metadata()?.len();
    ensure(len > 0 && len <= 96 << 20)?;
    let filename = src
        .file_name()
        .and_then(|v| v.to_str())
        .ok_or_else(invalid)?;
    let lower = filename.to_lowercase();
    let mut out = Output {
        root: root.to_owned(),
        left: TOTAL.min(len * 200),
        seen: HashSet::new(),
    };
    fs::create_dir(root)?;
    let result = (|| {
        if lower.ends_with(".zip") {
            let count = zip_header(&mut file, len)?;
            let mut ar = zip::ZipArchive::new(file).map_err(|_| invalid())?;
            ensure(ar.len() == count)?;
            for i in 0..ar.len() {
                let e = ar.by_index(i).map_err(|_| invalid())?;
                ensure(
                    matches!(
                        e.unix_mode().unwrap_or(0) & 0o170000,
                        0 | 0o040000 | 0o100000
                    ) && e.size() <= e.compressed_size().saturating_mul(200),
                )?;
                let path = e.name().to_owned();
                out.put(&path, e.is_dir(), Some(e.size()), e)?;
            }
        } else if lower.ends_with(".tar") {
            unpack_tar(file, &mut out)?;
        } else if lower.ends_with(".tgz") || lower.ends_with(".tar.gz") {
            unpack_tar(MultiGzDecoder::new(file), &mut out)?;
        } else if lower.ends_with(".gz") {
            out.put(
                &filename[..filename.len() - 3],
                false,
                None,
                MultiGzDecoder::new(file),
            )?;
        } else if lower.ends_with(".rar") {
            unpack_rar(src, &mut out)?;
        } else if lower.ends_with(".7z") {
            let path = CString::new(src.as_os_str().as_bytes()).map_err(|_| invalid())?;
            let budget = out.left;
            ensure(
                unsafe {
                    fm_read_seven(
                        path.as_ptr(),
                        (&mut out as *mut Output).cast(),
                        seven_sink,
                        budget,
                    )
                } == 1,
            )?;
        } else {
            return Err(invalid());
        }
        Ok(())
    })();
    if result.is_err() {
        let _ = fs::remove_dir_all(root);
    }
    result
}
#[no_mangle]
pub extern "system" fn Java_org_smartiscan_filemanager_Archive_unpack(
    mut env: JNIEnv,
    _: JObject,
    input: JString,
    dest: JString,
) -> jboolean {
    let Ok(a) = env.get_string(&input) else {
        return 0;
    };
    let src: String = a.into();
    let Ok(b) = env.get_string(&dest) else {
        return 0;
    };
    let dst: String = b.into();
    unpack(Path::new(&src), Path::new(&dst)).is_ok() as jboolean
}
#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn paths() {
        for s in [
            "/etc/x", "../evil", "a/../b", "a//x", "a\\x", "D:/x", "./x", "foo\0bar", "",
        ] {
            assert!(name(s, false).is_err());
        }
        assert!(name(&"a/".repeat(34), true).is_err());
        assert!(name("目录/文件.txt", false).is_ok());
    }
    fn fixture(tag: &str, path: &str, data: &[u8], ok: bool) {
        let root = std::env::temp_dir().join(format!("fm-{}-{tag}", std::process::id()));
        fs::create_dir(&root).unwrap();
        let src = root.join("demo.zip");
        let dst = root.join("out");
        let mut z = zip::ZipWriter::new(File::create(&src).unwrap());
        z.start_file(
            path,
            zip::write::FileOptions::default().compression_method(zip::CompressionMethod::Deflated),
        )
        .unwrap();
        z.write_all(data).unwrap();
        z.finish().unwrap();
        assert_eq!(unpack(&src, &dst).is_ok(), ok);
        assert_eq!(dst.exists(), ok);
        assert!(!root.join("evil").exists());
        if ok {
            assert_eq!(fs::read(dst.join(path)).unwrap(), data)
        }
        fs::remove_dir_all(root).unwrap();
    }
    #[test]
    fn traversal() {
        fixture("slip", "../evil", b"x", false)
    }
    #[test]
    fn bomb() {
        fixture("bomb", "big", &vec![0u8; 1 << 20], false)
    }
    #[test]
    fn excessive_count() {
        let src = std::env::temp_dir().join(format!("fm-{}-count.zip", std::process::id()));
        let mut bytes = [0u8; 22];
        bytes[..4].copy_from_slice(b"PK\x05\x06");
        bytes[8..12].fill(255);
        File::create_new(&src).unwrap().write_all(&bytes).unwrap();
        assert!(zip_header(&mut File::open(&src).unwrap(), 22).is_err());
        fs::remove_file(src).unwrap();
    }
    #[test]
    fn nested() {
        fixture("good", "docs/a.txt", b"good", true)
    }
}
