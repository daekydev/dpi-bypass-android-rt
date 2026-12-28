//! AsyncRead/AsyncWrite wrapper around a TUN file descriptor (VpnService fd).

use std::io;
use std::os::fd::{AsRawFd, FromRawFd, OwnedFd, RawFd};
use std::pin::Pin;
use std::task::{ready, Context, Poll};
use tokio::io::unix::AsyncFd;
use tokio::io::{AsyncRead, AsyncWrite, ReadBuf};

pub struct TunDevice {
    inner: AsyncFd<OwnedFd>,
}

impl TunDevice {
    /// Duplicate `fd` (so the caller may close its copy independently), set it
    /// non-blocking and register it with Tokio.
    #[allow(deprecated)] // AsyncFd::new is still the simplest stable API here
    pub fn from_raw(fd: RawFd) -> io::Result<Self> {
        let dup = unsafe { libc::dup(fd) };
        if dup < 0 {
            return Err(io::Error::last_os_error());
        }
        let owned = unsafe { OwnedFd::from_raw_fd(dup) };
        unsafe {
            let flags = libc::fcntl(dup, libc::F_GETFL);
            if flags >= 0 {
                libc::fcntl(dup, libc::F_SETFL, flags | libc::O_NONBLOCK);
            }
        }
        Ok(TunDevice {
            inner: AsyncFd::new(owned)?,
        })
    }
}

impl AsyncRead for TunDevice {
    fn poll_read(
        self: Pin<&mut Self>,
        cx: &mut Context<'_>,
        buf: &mut ReadBuf<'_>,
    ) -> Poll<io::Result<()>> {
        loop {
            let mut guard = ready!(self.inner.poll_read_ready(cx))?;
            let res = guard.try_io(|inner| {
                let fd = inner.get_ref().as_raw_fd();
                let dst = buf.initialize_unfilled();
                let n = unsafe { libc::read(fd, dst.as_mut_ptr() as *mut libc::c_void, dst.len()) };
                if n < 0 {
                    Err(io::Error::last_os_error())
                } else {
                    buf.advance(n as usize);
                    Ok(())
                }
            });
            match res {
                Ok(r) => return Poll::Ready(r),
                Err(_would_block) => continue,
            }
        }
    }
}

impl AsyncWrite for TunDevice {
    fn poll_write(
        self: Pin<&mut Self>,
        cx: &mut Context<'_>,
        buf: &[u8],
    ) -> Poll<io::Result<usize>> {
        loop {
            let mut guard = ready!(self.inner.poll_write_ready(cx))?;
            let res = guard.try_io(|inner| {
                let fd = inner.get_ref().as_raw_fd();
                let n = unsafe { libc::write(fd, buf.as_ptr() as *const libc::c_void, buf.len()) };
                if n < 0 {
                    Err(io::Error::last_os_error())
                } else if (n as usize) != buf.len() {
                    Err(io::Error::new(
                        io::ErrorKind::WriteZero,
                        "tun kismi yazma (tek paket bekleniyordu)",
                    ))
                } else {
                    Ok(n as usize)
                }
            });
            match res {
                Ok(r) => return Poll::Ready(r),
                Err(_would_block) => continue,
            }
        }
    }

    fn poll_flush(self: Pin<&mut Self>, _cx: &mut Context<'_>) -> Poll<io::Result<()>> {
        Poll::Ready(Ok(()))
    }

    fn poll_shutdown(self: Pin<&mut Self>, _cx: &mut Context<'_>) -> Poll<io::Result<()>> {
        Poll::Ready(Ok(()))
    }
}
