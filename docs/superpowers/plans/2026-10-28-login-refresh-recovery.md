# Login Refresh And Login Password Recovery

Scope: integrate the user-reviewed standalone login design into V2 only. No remote deployment, service restart, database, Redis or application changes.

## Contract

- Retain compact light-blue layout, company original logo, authored square image and offline Chinese fonts. Scope CSS to login; do not restyle initialization or other pages.
- Real username/password login preserves existing bootstrap and routing behavior.
- Forgot login password uses the initialized security question and hashed answer, not the secondary password. Never ship the prototype's example question/answer or simulated success.
- Unauthenticated JSON routes: POST auth/recovery/question {username}; POST auth/recovery/verify {username,answer} returns short-lived resetToken; POST auth/recovery/reset {username,resetToken,newPassword,confirmation}.
- Answers verified server-side; retry cooldown cannot be bypassed with new browser sessions. Random reset grants are short-lived, single-use, bound to the selected account and security question configuration. No reset can occur from client-side step manipulation.
- Save using existing YAML persistence; keep current configuration format. Saving failure restores in-memory password and does not invalidate legitimate sessions. Success updates live login credentials, invalidates old sessions and reset grants, leaves secondary password and all HR settings unchanged.

## Steps

1. Add failing backend tests for Chinese answers, invalid/uninitialized/unknown account, cooldown, grant expiry/replay, mismatched passwords, persistence/restart and save failure.
2. Implement isolated LoginPasswordRecoveryService, safe live SessionService password replacement, and explicit unauthenticated HTTP routing before authenticated paths.
3. Add failing front-end tests, integrate LoginPage and separate recovery component/API methods, copy licensed local assets. Handle busy/error/success/return states with no mock answers.
4. Run targeted then full Java/front-end tests, build the offline Java8-compatible JAR.
5. Start isolated local instance with throwaway config and real hashed Chinese security answer. Browser test full login, logout, recovery wrong/correct answer, reset, old-password rejection/new-password login, session invalidation; restart isolated instance to verify persisted password. Inspect screenshots at 1440/1280/1024 and mobile.
6. Document real results, limitations and artifact; scan staged files for secrets, commit/push only scoped source changes to private origin, verify remote main equals HEAD. Do not deploy remotely.
