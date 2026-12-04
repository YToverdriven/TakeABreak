# Take a Break

**Version 1.0.2**

Take a Break is an offline Android accountability suite for people who want to spend less time on their phones.

Instead of relying on willpower alone or sending your usage data to a cloud account, Take a Break lets someone you trust set a PIN, lock distracting apps, enforce daily screen-time limits, and receive SMS alerts if limits are bypassed or the app is tampered with.

- **100% offline & private:** No internet permission, no accounts, no analytics, no Google Play services, and no Firebase. Screen content is never read or stored.
- **Built for GrapheneOS and stock Android:** Runs on Android 8.0 (API 26) and newer.
- **Two-app design:** Paired with **Take a Break Watcher**, a lightweight companion app that sends an SMS alert if Take a Break is ever disabled, force-stopped, cleared, turned off, or uninstalled.
- **Voluntary by design:** No Device Admin lockouts. If there is ever an emergency or critical issue, the app can still be removed (while notifying your accountability partner via SMS).

---

## Download

Download the latest signed release APKs from the **[GitHub Releases page](https://github.com/YToverdriven/TakeABreak/releases/latest)**.

Install **both** APKs (`Take a Break` and `Take a Break Watcher`) from the same release so they share the same signing certificate.

---

## Features

- **PIN-Locked Apps:** Choose any apps (such as browsers, social media, shopping apps, or VPNs) that can only be opened after entering a 4+ digit PIN. Essential apps like Phone and Settings can never be blocked.
- **Daily Time Limits:** Set per-app daily usage caps (from 1 minute up to 23h 59m) that reset automatically at midnight. When time runs out, active video/media playback pauses automatically and the user can either take a single 5-minute extension per app per day or have the PIN entered to unlock the app for the rest of the day.
- **Time Spent & Weekly Summary:** View both **Today** and a **Weekly Summary** tab inside **Time Spent on Apps** (no PIN required), showing daily averages, 7-day breakdown, and top apps. Daily usage history is stored offline in compact, compressed, Android Keystore AES-256-GCM encrypted storage and can be exported as **CSV** or **Text (.txt)**.
- **Text Message Alerts (Optional):** Send direct SIM SMS alerts to a verified accountability partner—with warm invite + 6-digit code verification (manual entry or automatic SMS reply verification, plus anti-spam cooldowns), airplane-mode/no-service queuing, and rate limits—when:
  - A new app is installed
  - Take a Break or Watcher is uninstalled, disabled, reset, or Accessibility Service is turned off
  - The PIN is entered to unlock a blocked or time-limited app
  - The device's date, time, or time zone is changed
  - A once-a-day status check runs (customizable time, default 8:00 PM)
  - A weekly screen-time summary runs (customizable day & time, default Sunday 9:00 AM, detailing daily average screen time and top 5 apps)
- **Companion Tamper Monitoring (`Take a Break Watcher`):** Watches Take a Break in the background without battery-draining loops and sends an SMS alert if Take a Break is removed or disabled.
- **Guided First-Time Setup:** Both apps include a step-by-step setup wizard covering Accessibility Service, Android 13+ / GrapheneOS Restricted Settings, SMS permissions & partner number verification, Watcher pairing, PIN creation, app blocking, time limits, and a final setup review screen.

---

## Getting Started

1. **Install both APKs** (`Take a Break` and `Take a Break Watcher`) signed with the same key.
2. **Open Take a Break** and follow the on-screen setup wizard:
   - Enable **Accessibility Service** (the Android shortcut toggle is not needed). On Android 13+ / GrapheneOS, follow the Restricted Settings prompt if blocked.
   - Grant **SMS Permissions** and optionally verify your accountability partner's phone number via invite code, plus configure alert toggles and schedules.
   - Tap **Continue Setup on Watcher App** when prompted, grant **SMS Permission** in Watcher, and tap **Return to Take a Break**.
   - Have your accountability partner set a **PIN** (4+ digits), choose any apps to **PIN-block** or give **daily time limits**, and confirm everything on the final **You're All Set!** review screen.
3. **Everyday use:** Once setup finishes, Take a Break opens directly to its home screen. View **Time Spent on Apps** anytime without a PIN, or expand **PIN Settings** to change the PIN, edit locked apps, adjust limits, or update SMS alert settings (all PIN-gated).

---

## Documentation

- **[Technical Architecture & How It Works (ARCHITECTURE.md)](ARCHITECTURE.md)** — Deep dive into the two-app trust model, multi-window/split-screen blocking, `AccessPolicy`, overlay window design, PIN session locking, inter-app broadcasts, durable SMS retry queue, permissions, and building/signing release APKs.
- **[Version Notes (VERSION_NOTES.md)](VERSION_NOTES.md)** — Full release history and changelog.
