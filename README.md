# Device Monitor

A desktop app for lab technicians who supervise up to 20 measurement devices. It finds the devices over TCP, shows their live values and connection states, and records everything they send. Lost events are requested again, and any that cannot be recovered are recorded as missing.

## Build and run

You need JDK 21 and `device-sim.jar`. Start the simulator first and leave it running, then start the app from the project folder (on Windows, use `gradlew.bat`):

```bash
java -jar device-sim.jar --devices 20    # simulator, in its own terminal
./gradlew run                            # start the app
./gradlew test                           # run the tests
```

Click **Start** to connect to all devices and begin recording, click a device to open its details, and click **Stop** to end the session. Sessions are stored in `~/.device-monitor/sessions.db`.

## Project setup

| Module | Contains |
|---|---|
| `core` | Protocol parsing, sequence tracking, connection lifecycle and session logic |
| `data` | TCP discovery, device connections and SQLite storage |
| `desktopApp` | Compose screens, entry point and dependency wiring |

`core` does not depend on sockets, the database or the UI, so the logic that protects the data can be tested with fake connections and virtual time. `data` implements the interfaces that `core` defines. Separate modules let the compiler enforce this.

| Main dependency | Why |
|---|---|
| Kotlin Coroutines | Runs many device connections and timers at once, and can be tested with virtual time |
| SQLite JDBC | Transactions keep recorded data safe in a crash, with no database server to install |
| Compose Multiplatform | Required by the task; uses the default Material theme |
| JUnit 5, Kotlin Test | Tests for core logic, networking and storage |

The build uses the Gradle Kotlin DSL and a version catalog (`gradle/libs.versions.toml`).

## Known limitations

- **Testing:** the longest run with 20 devices was about 10.5 minutes, not a full shift. The screens have no automated tests.
- **Storage growth:** old sessions are never deleted. An eight-hour shift needs about 1 GB (estimated).
- **Clock changes:** timing uses the system clock, so adjusting it can briefly affect time-based behavior.
- **Fixed setup:** the app connects only to `localhost`, and devices that appear during a session are not added.
- **Full disk:** the session keeps running and shows a warning; if the problem lasts, device buffers can overflow and values are lost (recorded as missing).

## Next steps

1. Run 20 devices for eight hours and measure memory, database size and missing events. 
2. Use a monotonic clock for timeouts, so clock changes have no effect. 
3. Add Compose UI tests for the main flow: start, open a device, stop. 
4. Add a screen to search, export (CSV) and delete recorded sessions. 
5. Add and remove devices during a session.

**Time spent:** 6-8 hours
