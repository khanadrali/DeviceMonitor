# Requirements: Device Monitor

A desktop app for a lab technician who supervises up to 20 measurement devices during a shift. It shows live data on two screens and records everything the devices measure.

## 1. Functional requirements

| ID | The app must |
|-------|--------------------------------------------------------------------|
| FR-01 | Find all devices through the discovery service on port 7000 and list them, without values, before a session starts. |
| FR-02 | Connect to all found devices and start recording on one click of Start; stop on one click of Stop. |
| FR-03 | Read each device's description (`HELLO`) and its data and status lines exactly as the protocol defines them. |
| FR-04 | Show ID, type, current value with unit and connection status for every device on the overview, with the Start/Stop button. |
| FR-05 | Show each device as connecting, live, silent (connected, no data) or reconnecting (no connection). |
| FR-06 | Open a detail screen from the overview with the connection state and the min, max and average of the last 30 s. |
| FR-07 | Count per device since session start: values received, values outside range, INFO, WARN and ERROR messages, broken lines, lost lines, reconnects, restarts, missing values. |
| FR-08 | Count and skip every line that does not match the protocol exactly, and keep running. |
| FR-09 | Detect gaps in the sequence numbers, count the lost lines and request them again with `RESEND`. |
| FR-10 | Reconnect without user action, also while the device refuses connections. |
| FR-11 | Detect a device restart by its changed `boot` ID and accept the new numbering. |
| FR-12 | Store each session locally with start and end time and, per device, its description, values, status messages, disconnects, restarts, and missing values with the reason. |
| FR-13 | Store and count an event once, even if it arrives several times (key: session, device, `boot`, `seq`). |
| FR-14 | Send `ACK` only for events that are safely stored and have no open gap before them, because the device then deletes them. |
| FR-15 | Record an event as missing, with the reason, when it cannot be recovered: resend unavailable, buffer overflow, retries exhausted, device restart, session ended. |
| FR-16 | Keep sessions after an app restart, and mark a session cut short by a crash as incomplete. |

## 2. Non-functional requirements

| ID | The app must |
|--------|--------------------------------------------------------------------|
| NFR-01 | **Integrity:** lose no value unnoticed: per device and `boot`, stored plus missing events form a continuous sequence. |
| NFR-02 | **Robustness:** never crash on bad input; a fault on one device does not affect the others. |
| NFR-03 | **Throughput:** process 20 devices at 50 values/s (1,000 values/s) and confirm often enough that no device buffer (3,000 events, about 60 s) overflows. |
| NFR-04 | **Responsiveness:** stay usable under that load. |
| NFR-05 | **Endurance:** run a full shift with stable memory use. |
| NFR-06 | **Readability:** the overview is readable with 1 and with 20 devices, all 20 visible at once. |
| NFR-07 | **Testability:** parsing, connection handling and storage are covered by automated tests. |
| NFR-08 | **Platform:** JDK 21, Kotlin 2.x, Compose Multiplatform, Gradle Kotlin DSL; starts with `./gradlew run` on macOS, Windows and Linux. |

**Done if time allowed:** loading, empty and error states (discovery failed, no devices, storage failing, session cut short). **Out of scope:** charts, other screens, login, cloud sync, installer.

## 3. Assumptions

**Connection**

- **A-01** A device is *silent* after 1 s without a line; after 5 s the connection is closed and reopened.  
  *Reason:* The brief gives no number. Silence should show at once; a dead connection must be replaced long before the device buffer fills.
- **A-02** Reconnect forever: wait 0.5 s, doubling up to 10 s, each up to 20 % shorter at random.  
  *Reason:* Devices come back by themselves; the cap limits the delay, the jitter stops 20 devices reconnecting at once.
- **A-03** A connection counts only after a valid `HELLO` within 3 s.  
  *Reason:* Without `boot` and `next` no event can be placed in the sequence.
- **A-04** A device that refuses from the start is *connecting*, not a reconnect.  
  *Reason:* The reconnect counter should show real interruptions, not a device that was off at Start.
- **A-21** A line longer than 1,000 characters counts as broken.  
  *Reason:* The brief gives no limit. Without one, an endless line could fill the memory.

**Sequence numbers**

- **A-05** A gap is requested with `RESEND` up to 3 times, 2 s apart, then recorded missing (about 6 s).  
  *Reason:* Three tries cover a lost request or answer; 6 s is far inside the normal value arrival window which is 50/s.
- **A-06** After a reconnect with a higher `next`, the events in between are missing at once.  
  *Reason:* The device no longer has them.
- **A-07** The device's `BUFFER_OVERFLOW` and `RESEND_UNAVAILABLE` messages close the named range at once.  
  *Reason:* Asking again is pointless.
- **A-08** At a restart, open gaps are marked missing, plus one range of unknown size.  
  *Reason:* Unconfirmed events are gone and the protocol does not say how many.
- **A-09** "Lost" = did not arrive when expected; "missing" = never recovered.  
  *Reason:* The brief's sketch shows 451 lost lines but 0 missing values.
- **A-10** A broken line counts as broken, and its gap also as lost.  
  *Reason:* Its sequence number cannot be trusted.
- **A-11** An unrecovered event counts as a missing value, even if it was a status message.  
  *Reason:* Both share one sequence; reporting too many is safer than hiding a loss.
- **A-12** `ACK` is cumulative and sent at most every 200 ms.  
  *Reason:* One `ACK` per value is needless traffic; 200 ms keeps the buffer nearly empty.

**Screens**

- **A-13** The 30 s window uses the receive time, not the device timestamp.  
  *Reason:* Device and app clocks differ and resent events arrive out of order.
- **A-14** Before Start only the device ID is shown; type and unit appear after `HELLO`.  
  *Reason:* Discovery returns no type, and connecting early would start unrecorded measurements.
- **A-15** The device list is fixed at Start; discovery runs at app start and on *Retry*.  
  *Reason:* A session should have a stable set of devices.

**Storage**

- **A-16** Stop does not wait for resends: open gaps are recorded as *session ended*.  
  *Reason:* Stop must be quick; unconfirmed events stay in the device and arrive in the next session.
- **A-17** Unconfirmed events from before the session are recorded in the current one, with their original timestamps.  
  *Reason:* The brief asks to record everything the devices send.
- **A-18** If storage fails, the batch is retried every 1 s and nothing is confirmed; a full queue pauses reading.  
  *Reason:* The device keeps unconfirmed events for about 60 s, so pausing is safer than dropping data.
- **A-19** A crashed session is never resumed; it is marked *incomplete* at the next start.  
  *Reason:* A clean new session is easier to trust than a merged one.
- **A-20** One local SQLite file, no size limit; devices run on `localhost`.  
  *Reason:* The simulator runs locally; retention and network are open questions.

## 4. Questions for the customer

1. After how many seconds without data should a device count as silent? Should this depend on the device's `rate` (a device slower than 1 value/s would now flicker to *silent*)?
2. Is 3 resend requests, 2 s apart, acceptable before a value is declared missing?
3. Should devices that appear or disappear during a session be added or removed automatically? i mean realtime?
4. If the app crashes, should it resume the old session or start a new one? Where do leftover events belong?
5. How long is a shift, how long must sessions be kept, and what should happen when the disk is full?
6. Do devices always run on the same computer, or must the app reach them over the network?
7. Who uses the recordings afterwards, and in which format? Must missing values be reported separately from missing status messages?
8. Should a value outside the normal range alert the technician, or is counting it enough?
