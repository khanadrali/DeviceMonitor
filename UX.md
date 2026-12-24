# UX: Device Monitor

The user is a lab technician who looks after up to 20 devices and often sees the screen only at a glance. The app must answer three questions quickly: **Is it recording? Are all devices fine? If not, which one has a problem?**

## 1. Main user flows

1. **Start a session:** open the app, see the devices that were found, click **Start**. One click connects all devices and starts recording.
2. **Watch:** look at the summary line and the card colours. Nothing needs to be clicked; lost devices reconnect by themselves.
3. **Check one device:** click its card, read the details, go back. Recording continues.
4. **Stop:** click **Stop**. The app shows "Stopping, writing data…" until everything is saved.
5. **When something fails:** a message says what is wrong. If the user can act, there is a button, for example **Retry** when no discovery service answers.

## 2. Why the screens look as they do

<img src="docs/images/overview.png" width="560" alt="Overview with 20 devices, three of them reconnecting">

*Overview: 20 devices during a recording, three of them reconnecting.*

- **A grid of equal cards** shows all 20 devices without scrolling at the default window size. Each device keeps its place, so the user learns where it is.
- **The value is the largest text**, because it is read most often. A card shows only ID, type, status and value; everything else is on the detail screen.
- **The top bar** always shows the summary, the red **REC** timer and the buttons. Only the button that makes sense is enabled.
- **Card height is fixed**, so an error text on one card does not move the others.

<img src="docs/images/device-detail.png" width="410" alt="Detail screen of one device"> <img src="docs/images/inclomplete-session-error-handling.png" width="410" alt="Overview with session error after crash">

*Left: device detail. Right: error state, Session end after crash.*

- **The detail screen** goes from urgent to background information: status, current value, last 30 seconds, counters.
- **The storage error** is a banner above all cards, because it affects every device. It says what it means for the user ("data is NOT being saved right now") before the technical reason, and disappears when saving works again.

<img src="docs/images/windows-overview.png" width="410" alt="Overview on Windows"> <img src="docs/images/windows-device-detail.png" width="410" alt="Device detail on Windows">

*The same two screens on Windows 10, with 20 devices.*

## 3. How states and counters are shown

Every state has a **text label and a colour**, so it can be understood without seeing colours.

| State | Colour | Meaning | Value shown |
|---|---|---|---|
| Idle | Grey | No session is running | – |
| Connecting | Blue | First connection attempt in this session | – |
| Live | Green | Connected, data arrives | Current value |
| Silent | Orange | Connected, but no data for 1 s | Last value |
| Reconnecting | Red | Connection lost, the app tries again | – |

While a device is reconnecting, a dash replaces the value, so an old value is not mistaken for a live one.

**Counters** are only on the detail screen and count from the start of the session. They have plain names with a short explanation where needed: "Lost values (gap detected)" and "Missing values (lost and not recovered)". In the DEV-01 screenshot, 109 values were lost on the way, but none has been given up as missing.

## 4. Known UX limits

- A value outside the normal range is counted but not highlighted (DEV-13 in the overview). Whether it should raise an alert is an open question for the customer.
- The storage banner and the REC timer are not visible on the detail screen.
- Some connection errors show technical text, such as "ConnectException".
