# Inspire Tracker (v2)

Android-only field app for the Inspire Windoors sales team. Uploads call events + recordings
to the CRM, checks the salesperson in by SIM number, and reports live location. It does **not**
record call audio itself — it rides on the phone's own dialer recording and attaches that file.
(App package id remains `com.inspire.callrecorder`; the user-facing name is **Inspire Tracker**.)

Endpoints (base `https://crm.inspirewindoors.in`):
- `POST /api/services/tracker/call_event/` — call event + recording (incl. `saleperson_id`)
- `GET  /api/services/tracker/userexists/?number=<10 digits>` — login lookup
- `POST /api/services/tracker/update-live-gps/` — live location (`saleperson_id`, `latitude`, `longitude`)

## Flow

**On open:** all permissions granted → main page; anything missing → permission gate (phone/
call-log, all-files, **location kept on**, battery-unrestricted) with a **Start Working** button
that enables only once all four are green.

**Main page — "Select Company SIM For Login":** pick the SIM → `userexists`. Registered → confirm
modal (photo + name + role) → **This is me** → profile bar pins to the top; the number is
normalized to its last 10 digits. Re-confirmed once per day.

**Active / Inactive switch (master control):** a compact switch at the top-right, default **Inactive** — nothing runs. It only becomes enabled when the currently selected SIM is the registered, confirmed user, so a second (non-CRM) SIM can never activate it.
- Inactive → everything off (no call events, no location; the background service is stopped).
- Active → call events upload on every call, **plus** 5-minute live location **if** this user has
  it enabled (see below).

## Live GPS (only when Active)

Every **5 minutes**, best-effort **precise** fix: the app asks GPS for a fresh reading (~25s
timeout) and, if it can't get one, falls back to network/last-known so a ping still goes out.
Sent to `update-live-gps` with `saleperson_id`, `latitude`, `longitude`. Runs only if the login
response had **`fetch_live_location: true`** for this user; otherwise GPS never runs and only call
events are sent. On Android 12+, if location was granted as **Approximate**, the app prompts to
switch to **Precise**. No internet → banner on the main page; API errors ignored.

## Recording

**v2.6 (Samsung fix):** recording lookup scans any folder named "*call*" (Samsung `Call`, `Recordings/Call`), also matches by the timestamp in the file name, waits for the file to finish writing, retries for ~45 s, waits for a lagging call-log row, and falls back to Samsung's `simnum` column for dual-SIM slot detection.

Unchanged pipeline — the full mixed recording is uploaded to `call_event` with all fields incl.
`saleperson_id`. Salesperson/client voice separation is done **server-side**. Each phone needs
**Auto record calls** turned on once in its stock dialer (one-time per-phone setup).

## Login response expected

`{ exists, user_id, first_name, last_name, username, profile_url, mobile, role, role_to_display,
fetch_live_location }` (HTTP 200). `user_id` is used as `saleperson_id`; `fetch_live_location`
(bool) decides whether GPS runs for that user.

## Background reliability

Persistent foreground service (`START_STICKY`, `stopWithTask=false`), restart on boot/phone-state
(only while Active), guarded service starts, and the gate's battery-unrestricted requirement (lets
the app start its service from the background on Android 12+). Aggressive OEMs (Xiaomi, Oppo/Realme,
Vivo) still need **Autostart** enabled once per phone in system settings.

## Build (GitHub Actions)

Push to `main`/`master` → `.github/workflows/build.yml` builds `app-debug.apk`. Pinned: Gradle 8.7 ·
AGP 8.5.2 · Kotlin 1.9.24 · JDK 17 · compileSdk 34 · minSdk 26. `packages: ''` on setup-android
(Google removed the legacy `tools` package); Gradle provisioned directly, no wrapper jar committed.

## Notes

- Sideload / MDM only. iOS not possible (no third-party call-recording/call-log API).
- Brand colour placeholder `#17548F` (`colors.xml`, `ic_launcher_background.xml`) — swap when provided.
