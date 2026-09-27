# Resource alerts and reminder drawer implementation plan

## Scope

Build the first real notification loop for CPU, memory, and every real disk already returned by the host probe. Replace the shell's mock badge and mock drawer content with persisted events. Non-resource producers remain out of scope, but the notification store and HTTP API must be reusable by them.

## Behavior baseline

- CPU uses the average of valid samples in the latest 60 seconds.
- Memory and disk use the latest valid values.
- Defaults: CPU 80/95, memory 80/95, disk 80/90 percent.
- One continuously abnormal resource maps to one event.
- Reminder-to-warning upgrades the event and makes it unread again when it was read.
- Warning-to-reminder updates the same event without creating new unread work.
- Falling below the reminder threshold resolves the event.
- A later breach creates a new event.
- Active events cannot be handled. Resolved events can be handled.
- Active events are retained indefinitely; resolved and handled events are retained for 180 days.

## Tasks

### 1. Notification domain and persistence

- Add notification event, timeline entry, severity and state models.
- Add an atomic JSON repository under `<work-dir>/notifications/events.json`.
- Add service operations for list, evaluate resource observations, mark read, mark all read and handle.
- Test lifecycle transitions, unread behavior, restart persistence and damaged-store isolation.

### 2. Resource sampling integration

- Add a resource alert observer boundary to the metrics service.
- Calculate CPU's latest one-minute average from persisted samples.
- Submit memory and per-disk observations without allowing one missing metric to hide the others.
- Refresh disk observations periodically without increasing the five-second CPU/memory host-probe cost.
- Test averaging, partial data and multi-disk delivery.

### 3. Authenticated HTTP API

- `GET /api/notifications`
- `POST /api/notifications/read-all`
- `POST /api/notifications/{id}/read`
- `POST /api/notifications/{id}/handle`
- Reads require login; mutations require CSRF.
- Test authentication, CSRF, state changes and absence of configuration secrets.

### 4. Real reminder drawer

- Load the unread count into the top bar.
- Refresh on startup, every 30 seconds and whenever the drawer opens.
- Add filters for all, warnings, reminders, unread and resolved.
- Show resource identity, value, threshold, state, first time, latest change and timeline.
- Support mark read, mark all read and handle for resolved events.
- Keep loading, empty and error states compact and actionable.
- Test badge, filtering, actions, empty state and API failure.

### 5. Verification and documentation

- Run focused tests after each red-green cycle.
- Run all frontend and backend tests, production build, Java 8 package and documentation verification.
- Start the final JAR and inspect the drawer at desktop and compact widths with no horizontal overflow or console errors.
- Update the development plan, implementation result and the unique project status document.
