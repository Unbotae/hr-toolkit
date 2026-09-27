# Secondary Password Unlock Implementation Plan

**Status:** Complete on 2026-09-24. Local unit, API, Java 8 package and browser checks passed; real HR3 deployment remains a later delivery step.

**Goal:** Replace the shell's local unlock flag with a backend-validated secondary-password grant scoped to the current login session and browser window.

**Architecture:** The backend owns an in-memory grant registry. A successful PBKDF2 password check creates a random unlock token bound to the login session token and a browser-window identifier. The frontend keeps the window identifier and unlock token in `sessionStorage`, verifies them after refresh, and removes them on active lock. All future risk-operation endpoints can reuse the same backend validator.

**Tech Stack:** Java 8, Netty HTTP, Jackson, React 18, TypeScript, Vitest, Testing Library.

---

## Task 1: Backend unlock state machine

- Add tests for correct password, wrong password, session/window binding, active revocation and failed-attempt backoff.
- Implement `SecondaryUnlockService` with high-entropy tokens and constant-time token comparison.
- Keep grants in memory so logout and process restart invalidate them.

## Task 2: Protected security APIs

- Add API tests for unlock, status and active lock.
- Require login and CSRF for mutations.
- Revoke all grants belonging to a login session during logout.
- Return stable, non-sensitive Chinese error messages.

## Task 3: Browser-window unlock lifecycle

- Add frontend tests for asynchronous unlock, incorrect-password feedback, refresh restoration and active lock.
- Store only the random window id and unlock token in `sessionStorage`.
- Replace the local boolean in `App` with server-confirmed state.
- Keep unavailable risk navigation disabled until status verification completes.

## Task 4: Verification and delivery

- Run frontend unit tests, type checking and production build.
- Run backend tests and package the Java 8 single JAR.
- Check actual rendering at 1440x900, 1280x720 and 1024x768, including dialog error/loading states and overflow.
- Update implementation notes and the single project progress document.
