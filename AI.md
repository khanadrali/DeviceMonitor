# AI.md

## 1. Tools and how I used them

I used **Claude (Anthropic)** as my AI assistant for this task, from the first reading of the brief to the last code review. I used it in two ways:

- **Claude in the chat**, for the analysis, the design and the first version of the code. There it could not build or run anything. I copied the code into my project in Android Studio, and built, ran and tested it on my own machine against the simulator.
- **Claude Code**, a command-line tool that works directly in the project folder. It ran builds and tests, reviewed code, suggested commit messages and edited some files itself (point 5 below).

How I used them:

1. **Requirements and design** (prompts 1 to 3 below). I asked for analysis first and told it not to write code.
2. **First version of the code**, module by module (`core`, `data`, `desktopApp`), following that design. Claude wrote most of this first version.
3. **Understanding and review.** I went through the whole project one class at a time, with every rule compared to the brief, until i was satisfied with the result. The brief gives no time limits and no length limits, so every such number (silent after 1 s, dead after 5 s, HELLO timeout 3 s, maximum line length 1,000 characters) is written in `REQUIREMENTS.md` as an assumption with its reason. The review also led to changes of my own: clearer names (`OverviewState`, `DeviceConnector`, `DeviceMonitorDatabase`), merging two reconnect flags into one, and moving the database query helpers that only tests use into a test file.
4. **Documents.** The documents were drafted with Claude's help, and I checked them against the code. Claude Code wrote `DESIGN.md` and `UX.md`, edited `README.md` and this file, and made screenshots by running the real screens against the simulator.
5. **Code changes made by Claude Code.** It found and fixed a bug in `DeviceWorker`: if the connection broke while a `RESEND` was being sent, the event that revealed the gap was never stored. It wrote a test that failed first and passed after the fix. It also added the error window for a database that cannot be opened at startup.

## 2. Prompts that mattered

### Prompt 1: requirements first, no code

> I am working on a Kotlin Compose Desktop technical assignment called Device Monitor.
> I will provide you with the complete task description.
> Act as a Senior Software Engineer reviewing a new project.
> Your job is NOT to write code.
> First, analyze the task and extract:
>
> 1. All functional requirements.
> 2. All non-functional requirements.
> 3. All technical constraints.
> 4. All user-facing requirements.
> 5. All reliability and failure-handling requirements.
> 6. All data-integrity requirements.
> 7. Requirements that are explicitly optional or time-permitting.
>
> For every requirement:
>
> - Give it a unique ID, such as FR-01 or NFR-01.
> - Describe exactly what the application must do.
> - Explain how we can verify that it works.
>
> Do not invent requirements that are not supported by the brief.
> At the end, identify the 10 - 15 most important requirements for a six-hour implementation.
> Do not write any code.

**What it gave me:** a numbered list of requirements (FR-xx, NFR-xx) with a way to check each one. The line "Do not invent requirements" helped me keep what the brief says apart from what I assume.

### Prompt 2: the protocol, scenario by scenario

> Act as a Senior Backend/Distributed Systems Engineer.
>
> Do not write implementation code yet.
>
> Explain the protocol step by step:
>
> 1. Device discovery.
> 2. Initial HELLO handshake.
> 3. Data messages.
> 4. Status messages.
> 5. Sequence numbers.
> 6. ACK commands.
> 7. RESEND commands.
> 8. Duplicate messages.
> 9. Broken messages.
> 10. Missing sequence numbers.
> 11. Connection drops and reconnects.
> 12. Device restarts and boot ID changes.
> 13. BUFFER_OVERFLOW.
> 14. RESEND_UNAVAILABLE.
>
> For each scenario, explain:
>
> - What the device sends.
> - What the application should detect.
> - What the application should do.
> - What should be stored in SQLite.
> - Which counters should increase.
>
> Pay special attention to the requirement that no measured value may disappear without the application knowing.
>
> At the end, provide a sequence of realistic examples showing how the application should behave when events arrive out of order, are duplicated, or are permanently lost.
>
> Do not write code.

**What it gave me:** the behavior for each scenario. It became the rules of the sequence tracker (a gap leads to a resend, and ends as recovered or as missing with a reason) and the central rule that an ACK is sent only after the data is committed to SQLite (decision DR-1).

### Prompt 3: architecture, with a check for too much complexity

> Based on the Device Monitor requirements and TCP protocol analysis, propose a maintainable architecture for a Kotlin 2.x Compose Multiplatform Desktop application using JDK 21.
>
> Constraints:
>
> - Gradle Kotlin DSL.
> - Kotlin Coroutines and Flow.
> - Plain TCP sockets.
> - SQLite for local persistence.
> - Compose Desktop for UI.
> - Maximum implementation time: 6 hours.
> - Avoid unnecessary abstractions and overengineering.
>
> Propose:
>
> 1. Application layers and their responsibilities.
> 2. Package structure.
> 3. Important classes and interfaces.
> 4. Dependencies between components.
> 5. Data flow from TCP socket to UI.
> 6. Threading and coroutine strategy.
> 7. How multiple devices are managed concurrently.
> 8. How reconnection works.
> 9. How sequence tracking and missing values work.
> 10. When ACK should be sent.
> 11. How SQLite transactions should work.
> 12. How incomplete sessions are recovered after an application crash.
>
> For each important architectural decision, explain why it is appropriate for this assignment.
>
> Also identify the components that should be independently unit tested.
>
> Do not generate code.
>
> Finally, review the architecture for unnecessary complexity and suggest a smaller implementation if possible.

**What it gave me:** the base of the three-module design (`core` for logic, `data` for TCP and SQLite, `desktopApp` for the screens) and the list of components that get their own unit tests.

## 3. Where the AI was wrong, and how I noticed

**The first design had a blind spot: pressing Stop while a resend was still pending.** The scenario list in prompt 2 has 14 items, and none of them is "the user stops the session while a gap is still open". The first implementation followed the same list, so it had the same hole. When I checked a recorded simulator run, one device (DEV-02) had an unexplained hole just before the end: an event that was still waiting for a resend when I pressed Stop was neither stored nor recorded as missing. That breaks the rule that no value may go missing without the app knowing.

The fix: when a worker ends, every gap that is still open is written as a missing range with the reason `SESSION_ENDED`. This runs in a `finally` block, protected against cancellation and with a 2-second timeout so that Stop cannot hang.

The lesson: a list of scenarios written before running anything is incomplete. A check against real data found what reading the plan did not.

I also found smaller mistakes by reading Claude's explanations against the code:

- An early design draft said `synchronous=NORMAL` for SQLite. With "ACK only after commit", that setting could lose already acknowledged data in a power cut. The code and the final DESIGN.md use `synchronous=FULL`.
- An explanation said the reconnect jitter was "plus or minus 20 %". The code, and its unit test, make the delay 80 to 100 % of the base value.
- A table of timeouts and an explanation of which package holds `DeviceEndpoint` did not match the code. Both were corrected.

## 4. How I checked generated code

1. **Against the brief.** For every class I compared each rule with the brief and marked what comes from the brief and what is my own choice. My choices became assumptions.
2. **Line by line.** I reviewed every class and asked until I could explain it. This review also caught a mistake in my own edit: an inverted condition that would have saved the device info only on reconnects, not on the first connection.
3. **Unit tests** (`./gradlew test`) for the parser, sequence tracker, connection state machine, device worker, counters, rolling window, session controller, TCP transport, discovery, database, recorder and session store.
4. **Integrity check.** A query checks that for every device and every run, each sequence number between the first and the last is either stored or inside a recorded missing range. An empty result means no unexplained hole.
5. **Simulator runs.** First with 5 devices, then with 20 devices for about 10.5 minutes. The integrity check found no unexplained holes, although the run contained 97 disconnects and 11 device restarts. CPU use was 8 to 20 % of one core and memory 317 to 339 MB.
6. **Crash test.** I killed the app with `kill -9` during a session. After the restart, the session was kept and marked incomplete.
7. **Database inspection.** I never modified the live database file while the app ran. I copied it with `sqlite3 … ".backup"` and inspected the copy.

I can explain every part of the code I submit.
