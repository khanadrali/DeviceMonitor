# Design: Device Monitor

IDs such as FR-14 or A-05 refer to [REQUIREMENTS.md](REQUIREMENTS.md).

## 1. Architecture and module boundaries

```
desktopApp   main.kt, OverviewScreen, DeviceDetailScreen
      
   data        net:     TcpDeviceDiscovery, TcpDeviceConnector, LineReader
               storage: SessionWriteCoordinator, DeviceMonitorDatabase
        
   core        protocol: LineParser, Commands
               device:   DeviceWorker, SequenceTracker, ConnectionStateMachine, RollingWindow
               session:  SessionController, OverviewState
```

- **`core`** makes all decisions. It defines the interfaces it needs (`DeviceDiscovery`, `DeviceConnector`, `SessionStore`, `SessionRecordSink`, `Clock`) and knows nothing about sockets, SQL or Compose.
- **`data`** implements the network and storage interfaces.
- **`desktopApp`** creates the objects in `main.kt` and draws the state. The screens contain no business logic.

`SequenceTracker` and `ConnectionStateMachine` are pure logic: time is passed in, and they return what should be done. Retries, timeouts and restarts can therefore be tested without waiting.

## 2. The path of a value from the device to the screen

Example: the line `D;3;140;50.2`.

1. **`LineReader`** reads bytes up to the newline. Line length is limited, so an endless line cannot fill the memory.
2. **`LineParser`** checks the line strictly. A line that does not match becomes `Broken`, is counted and skipped.
3. **`SequenceTracker`** compares `seq` with the expected number. It accepts the event, ignores a duplicate, or opens a gap and asks for a `RESEND`.
4. **`DeviceWorker`** updates the counters and the 30 s window and gives the event to the storage queue. It stores first and sends `RESEND` afterward, so a broken connection cannot lose an accepted event.
5. The worker publishes an immutable **`DeviceState`** about every 200 ms.
6. **`SessionController`** combines all devices into one **`OverviewState`**, also every 200 ms.
7. **Compose** collects this state and redraws.

The way back to the device: when the event is committed to disk, the storage reports its ticket to the worker. On its next tick the worker sends `ACK` for the highest number that has no open gap before it.

The screen refreshes about 5 times per second, however many values arrive. Every value is still counted and stored.

## 3. Threading

| Work | Runs on |
|---|---|
| Screens | Compose UI thread |
| One coroutine per device (`DeviceWorker`), one publish timer | `Dispatchers.Default` |
| Socket reads and writes | `Dispatchers.IO` |
| Database writes during a session | One writer thread per session |

- **No shared state between devices.** Each worker owns its tracker, counters and window, so they need no locks, and a failing device cannot disturb the others.
- **Few crossing points.** Workers send items through a bounded channel to the writer. The writer sends tickets back through a channel. The UI only reads a `StateFlow`.
- **Backpressure.** The storage queue holds 10,000 items. If it is full, the workers wait and stop reading. Unconfirmed events stay in the device buffer meanwhile.
- **Start and Stop** change the phase with an atomic compare-and-set, so a double click cannot create two sessions. Stop cancels the workers, waits for them, and then lets the writer finish (at most 5 s).

## 4. Storage

One SQLite file with the tables `sessions`, `devices`, `data_events`, `status_events`, `disconnects`, `restarts` and `missing_ranges`.

- **Batches:** the writer collects items for 200 ms, or up to 500 items, and writes them in one transaction. This keeps up with 1,000 values/s without one disk sync per value.
- **Durability:** WAL mode with `synchronous=FULL`. A committed batch is meant to survive a crash or power failure.
- **No duplicates:** the primary key is (session, device, `boot`, `seq`) with `INSERT OR IGNORE`. This is a second safety net behind the tracker.
- **No silent holes:** what cannot be recovered is stored in `missing_ranges` with a reason. Stored plus missing events must form a continuous sequence, and a test query checks this.
- **Crash:** a session starts as `RUNNING` and becomes `COMPLETE` at Stop. A session still `RUNNING` at the next app start is marked `INCOMPLETE`, and its data is kept.

## 5. Error handling

| Problem | Reaction |
|---|---|
| Discovery fails or finds nothing | Message with a *Retry* or *Check again* button |
| Broken line | Count, skip, continue |
| Gap in the numbers | `RESEND` up to 3 times, 2 s apart, then record as missing |
| No data | *Silent* after 1 s; close and reconnect after 5 s |
| Connection refused or lost | Retry without end: 0.5 s, doubling up to 10 s, with jitter |
| Device restart (new `boot`) | Record restart and lost range, accept the new numbering |
| Database cannot be opened at startup | Show the reason in an error window instead of the overview |
| Database write fails | Keep the batch, retry every second, send no `ACK`, show a red banner |
| Writer cannot finish at Stop | Mark the session `INCOMPLETE` and tell the user |

An unexpected exception in a worker ends only its current connection; the worker then reconnects.

## 6. Decision records

### DR-1: Send `ACK` only after the database commit

- **Context:** the device deletes events once they are confirmed. After that, the app has the only copy.
- **Decision:** the storage reports each committed item, and only then may the worker confirm it. ACKs are cumulative and sent at most every 200 ms.
- **Alternative:** confirm on receipt. Simpler, but a crash between `ACK` and commit would lose values unnoticed.
- **Consequence:** events stay in the device a little longer, normally well under a second of its 60 s buffer. Events may arrive twice, so duplicates must be handled.

### DR-2: SQLite with one batching writer

- **Context:** up to 1,000 values/s from 20 devices, crash safety, and no server on the technician's computer.
- **Decision:** one SQLite file, one writer thread, and one transaction per batch.
- **Alternatives:** CSV files are easy to read, but transactions and duplicate checks would have to be built by hand. One writer per device would compete for SQLite's single write lock.
- **Consequence:** simple and safe, but all devices share one writer. If the disk stops, recording stops for all of them, which the banner shows.

### DR-3: Screens show snapshots on a timer

- **Context:** redrawing for each of 1,000 values/s would waste work, and nobody can read that fast.
- **Decision:** publish immutable snapshots every 200 ms.
- **Alternative:** push every value to the UI. More current, but the load grows with every device.
- **Consequence:** the UI load does not depend on the data rate. A value can appear up to about 0.4 s late, and short peaks are visible only in the 30 s min and max.
