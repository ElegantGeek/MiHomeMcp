//! Writer sink abstraction.
//!
//! `Sink::Sync` is the original caller-thread writer. `Sink::Async` places
//! records on a bounded queue and lets one background thread own the writer,
//! so a slow disk or fsync never blocks the host's UI thread. Queue overflow
//! is counted instead of hidden.

use std::io;
use std::sync::atomic::{AtomicU64, AtomicU8, AtomicUsize, Ordering};
use std::sync::mpsc::{self, Receiver, SyncSender, TrySendError};
use std::sync::{Arc, Mutex};
use std::thread::JoinHandle;

use crate::record::Record;
use crate::writer::Writer;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
#[repr(u8)]
pub(crate) enum Failure {
    None = 0,
    QueueFull = 1,
    Io = 2,
    WorkerGone = 3,
    Rejected = 4,
}

impl Failure {
    fn label(self) -> &'static str {
        match self {
            Failure::None => "none",
            Failure::QueueFull => "queue_full",
            Failure::Io => "io_error",
            Failure::WorkerGone => "worker_gone",
            Failure::Rejected => "write_rejected",
        }
    }

    fn from_u8(v: u8) -> Failure {
        match v {
            1 => Failure::QueueFull,
            2 => Failure::Io,
            3 => Failure::WorkerGone,
            4 => Failure::Rejected,
            _ => Failure::None,
        }
    }
}

pub(crate) struct Counters {
    queued: AtomicUsize,
    dropped: AtomicU64,
    failed_writes: AtomicU64,
    last_failure: AtomicU8,
    last_failure_ns: AtomicU64,
}

impl Counters {
    pub(crate) fn new() -> Counters {
        Counters {
            queued: AtomicUsize::new(0),
            dropped: AtomicU64::new(0),
            failed_writes: AtomicU64::new(0),
            last_failure: AtomicU8::new(Failure::None as u8),
            last_failure_ns: AtomicU64::new(0),
        }
    }

    fn enqueued(&self) {
        self.queued.fetch_add(1, Ordering::Relaxed);
    }

    fn dequeued(&self) {
        self.queued.fetch_sub(1, Ordering::Relaxed);
    }

    fn fail(&self, failure: Failure) {
        self.last_failure.store(failure as u8, Ordering::Relaxed);
        self.last_failure_ns
            .store(crate::now_ns(), Ordering::Relaxed);
    }

    fn drop_record(&self, failure: Failure) {
        self.dropped.fetch_add(1, Ordering::Relaxed);
        self.fail(failure);
    }

    pub(crate) fn reject(&self, failure: Failure) {
        self.dropped.fetch_add(1, Ordering::Relaxed);
        self.failed_writes.fetch_add(1, Ordering::Relaxed);
        self.fail(failure);
    }

    pub(crate) fn queued(&self) -> usize {
        self.queued.load(Ordering::Relaxed)
    }

    pub(crate) fn dropped(&self) -> u64 {
        self.dropped.load(Ordering::Relaxed)
    }

    pub(crate) fn failed_writes(&self) -> u64 {
        self.failed_writes.load(Ordering::Relaxed)
    }

    pub(crate) fn last_failure(&self) -> &'static str {
        Failure::from_u8(self.last_failure.load(Ordering::Relaxed)).label()
    }

    pub(crate) fn last_failure_ns(&self) -> u64 {
        self.last_failure_ns.load(Ordering::Relaxed)
    }
}

enum Command {
    Write(Record),
    Flush(mpsc::Sender<io::Result<()>>),
    ClearBefore(u64, mpsc::Sender<io::Result<u64>>),
    ClearAll(mpsc::Sender<io::Result<u64>>),
    Shutdown(mpsc::Sender<io::Result<()>>),
}

pub(crate) struct AsyncSink {
    tx: SyncSender<Command>,
    counters: Arc<Counters>,
    join: Mutex<Option<JoinHandle<()>>>,
}

impl AsyncSink {
    fn new(writer: Writer, capacity: usize, counters: Arc<Counters>) -> io::Result<AsyncSink> {
        let (tx, rx) = mpsc::sync_channel(capacity.max(1));
        let worker_counters = Arc::clone(&counters);
        let join = std::thread::Builder::new()
            .name("eglc-writer".to_string())
            .spawn(move || worker(writer, rx, worker_counters))?;
        Ok(AsyncSink {
            tx,
            counters,
            join: Mutex::new(Some(join)),
        })
    }

    fn wait<T>(
        &self,
        command: impl FnOnce(mpsc::Sender<io::Result<T>>) -> Command,
    ) -> io::Result<T> {
        let (ack_tx, ack_rx) = mpsc::channel();
        if self.tx.send(command(ack_tx)).is_err() {
            self.counters.fail(Failure::WorkerGone);
            return Err(io::Error::new(
                io::ErrorKind::BrokenPipe,
                "EGLC writer thread is gone",
            ));
        }
        match ack_rx.recv() {
            Ok(result) => result,
            Err(_) => {
                self.counters.fail(Failure::WorkerGone);
                Err(io::Error::new(
                    io::ErrorKind::BrokenPipe,
                    "EGLC writer thread is gone",
                ))
            }
        }
    }
}

impl Drop for AsyncSink {
    fn drop(&mut self) {
        let (ack_tx, ack_rx) = mpsc::channel();
        // The channel is FIFO: all queued records are drained before Shutdown.
        let _ = self.tx.send(Command::Shutdown(ack_tx));
        let _ = ack_rx.recv();
        if let Ok(mut join) = self.join.lock() {
            if let Some(handle) = join.take() {
                let _ = handle.join();
            }
        }
    }
}

fn worker(mut writer: Writer, rx: Receiver<Command>, counters: Arc<Counters>) {
    while let Ok(command) = rx.recv() {
        match command {
            Command::Write(record) => {
                counters.dequeued();
                if writer.write(&record).is_err() {
                    counters.reject(Failure::Io);
                }
            }
            Command::Flush(ack) => {
                let result = writer.flush_buffer().inspect_err(|_| {
                    counters.fail(Failure::Io);
                });
                let _ = ack.send(result);
            }
            Command::ClearBefore(ns, ack) => {
                let result = writer
                    .flush_buffer()
                    .and_then(|_| writer.clear_before(ns))
                    .inspect_err(|_| {
                        counters.fail(Failure::Io);
                    });
                let _ = ack.send(result);
            }
            Command::ClearAll(ack) => {
                let result = writer.clear_all().inspect_err(|_| {
                    counters.fail(Failure::Io);
                });
                let _ = ack.send(result);
            }
            Command::Shutdown(ack) => {
                let result = writer.flush_buffer();
                let _ = ack.send(result);
                break;
            }
        }
    }
    // Best effort: never leave buffered records behind if the sender disappears.
    let _ = writer.flush_buffer();
}

pub(crate) enum Sink {
    Sync(Mutex<Writer>),
    Async(AsyncSink),
}

impl Sink {
    pub(crate) fn new(
        writer: Writer,
        queue_capacity: usize,
        counters: Arc<Counters>,
    ) -> io::Result<Sink> {
        if queue_capacity == 0 {
            Ok(Sink::Sync(Mutex::new(writer)))
        } else {
            Ok(Sink::Async(AsyncSink::new(
                writer,
                queue_capacity,
                counters,
            )?))
        }
    }

    pub(crate) fn write(&self, record: &Record, counters: &Counters) -> io::Result<()> {
        match self {
            Sink::Sync(writer) => {
                let mut w = writer.lock().unwrap_or_else(|e| e.into_inner());
                let result = w.write(record);
                if result.is_err() {
                    counters.reject(Failure::Io);
                }
                result
            }
            Sink::Async(async_sink) => {
                // Count the record before handing it to the worker: the worker
                // may dequeue before this call returns, so increment-after-send
                // can underflow `queued`.
                async_sink.counters.enqueued();
                match async_sink.tx.try_send(Command::Write(record.clone())) {
                    Ok(()) => Ok(()),
                    Err(TrySendError::Full(_)) => {
                        async_sink.counters.dequeued();
                        async_sink.counters.drop_record(Failure::QueueFull);
                        Err(io::Error::new(
                            io::ErrorKind::WouldBlock,
                            "EGLC write queue is full",
                        ))
                    }
                    Err(TrySendError::Disconnected(_)) => {
                        async_sink.counters.dequeued();
                        async_sink.counters.fail(Failure::WorkerGone);
                        Err(io::Error::new(
                            io::ErrorKind::BrokenPipe,
                            "EGLC writer thread is gone",
                        ))
                    }
                }
            }
        }
    }

    pub(crate) fn flush(&self) -> io::Result<()> {
        match self {
            Sink::Sync(writer) => {
                let mut w = writer.lock().unwrap_or_else(|e| e.into_inner());
                w.flush_buffer()
            }
            Sink::Async(async_sink) => async_sink.wait(Command::Flush),
        }
    }

    pub(crate) fn clear_before(&self, before_ns: u64) -> io::Result<u64> {
        match self {
            Sink::Sync(writer) => {
                let mut w = writer.lock().unwrap_or_else(|e| e.into_inner());
                w.flush_buffer()?;
                w.clear_before(before_ns)
            }
            Sink::Async(async_sink) => async_sink.wait(|ack| Command::ClearBefore(before_ns, ack)),
        }
    }

    pub(crate) fn clear_all(&self) -> io::Result<u64> {
        match self {
            Sink::Sync(writer) => {
                let mut w = writer.lock().unwrap_or_else(|e| e.into_inner());
                w.clear_all()
            }
            Sink::Async(async_sink) => async_sink.wait(Command::ClearAll),
        }
    }

    pub(crate) fn is_async(&self) -> bool {
        matches!(self, Sink::Async(_))
    }
}
