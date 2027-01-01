# Passkeys Front End Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or
> superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Users sign in with a passkey from the browser's autofill list or a button, and manage their passkeys.

**Architecture:** `PasskeyService` wraps the API and the browser's WebAuthn calls. A `usePasskeySignIn` hook owns the
one WebAuthn request a page may have at a time, switching between autofill and the button. A settings page and a prompt
after login share one hook for adding passkeys.

**Tech Stack:** React 19, React Router 8, MUI 9, zod, axios, Vitest, Playwright. No new dependencies.

**Repository:** `/Users/ruchira/Development/video-downloader-front-end`. All paths below are relative to it.

**Spec:** `docs/superpowers/specs/2027-01-01-passkeys-design.md` in `video-downloader-back-end`. The JSON comes from
Task 5 of `2027-01-01-passkeys-back-end.md`, which must be deployed first.

## Global Constraints

- Passkey features show only when `PublicKeyCredential`, `parseRequestOptionsFromJSON` and
  `parseCreationOptionsFromJSON`
  exist, and the page's host equals `options.rpId` or ends with `.` followed by it. Otherwise nothing about passkeys
  appears.
- Password sign-in must behave as today whatever passkeys do. Background failures show nothing.
- Never store the token's `secret`. A passkey login never calls `enrolInFallback`.
- Ceremonies expire after 10 minutes. Renew the autofill request after 8.
- `npm run ci:checks` must pass with no lint errors. Follow `CLAUDE.md` in that repository.
- Work on a branch: a push to `main` deploys to production.

## Review Focus

1. Cancelling the browser's dialog (`NotAllowedError`, `AbortError`) shows no error, and autofill works again after.
   Pinned in Task 2.
2. Leaving the sign-in page must abort the autofill request, or the next page's request fails. Pinned in Task 2.
3. A double click on the button must start one request. Pinned in Task 2.
4. Adding a passkey the device already has (`InvalidStateError`) explains so, rather than showing a raw error. Pinned in
   Task 3.
5. API error text arrives as `errorMessages`, but `extractErrorMessages` reads `errors`, so messages must be mapped by
   status until that is fixed. Pinned in Task 3.

---

### Task 1: Passkey service

**Files:**
- Create: `app/models/Passkey.ts`, `app/services/passkeys/PasskeyService.ts`
- Modify: `app/services/authentication/AuthenticationService.ts`
- Test: `tests/services/PasskeyService.test.ts`, `tests/services/AuthenticationService.test.ts`

**Interfaces:**
- Produces:

```ts
// Passkey.ts: id, name, createdAt (ZodDateTime), lastUsedAt (ZodOptional of ZodDateTime)
export type Ceremony<Options> = { readonly ceremonyId: string; readonly options: Options }

// PasskeyService.ts
export const startPasskeyLogin: () => Promise<Option<Ceremony<PublicKeyCredentialRequestOptionsJSON>>>
export const finishPasskeyLogin: (ceremonyId: string, credential: PublicKeyCredential) => Promise<AuthenticationToken>
export const arePasskeysAvailable: () => Promise<boolean>
export const addPasskey: (name: string, password: Option<string>) => Promise<Passkey>
export const getPasskeys: () => Promise<Passkey[]>
export const renamePasskey: (id: string, name: string) => Promise<Passkey>
export const deletePasskey: (id: string) => Promise<Passkey>
export const suggestPasskeyName: (userAgent: string) => string

// AuthenticationService.ts
export const storeAuthenticationToken: (token: AuthenticationToken) => void // what login does today
export const takePasswordLogin: () => boolean // true once after each password login, kept in memory
```

- [ ] **Step 1: Write the failing tests:**
  - `startPasskeyLogin` is `None`, with no API call, when the browser lacks WebAuthn; and `None` for `rpId`
    `staging.videos.ruchij.com` on the host `feature.videos.ruchij.com`, and for `videos.ruchij.com` on
    `evilvideos.ruchij.com`. It is `Some` when the host is equal or a subdomain.
  - `finishPasskeyLogin` posts `{ceremonyId, credential: credential.toJSON()}` to `/authentication/passkeys/login`,
    stores the token without `secret`, and does not call `enrolInFallback`.
  - `addPasskey` sends `{}` without a password and `{password}` with one, passes the parsed options to
    `navigator.credentials.create`, then posts the name and credential.
  - IDs are passed through `encodeURIComponent`.
  - `suggestPasskeyName` gives `Chrome on macOS`, `Safari on iPhone`, `Edge on Windows`, and `Passkey` when unknown.
  - `takePasswordLogin` is true once after `login`, then false, and false after a passkey login.
- [ ] **Step 2: Run them.** `npx vitest run tests/services`. Expected: FAIL.
- [ ] **Step 3: Implement**, then run them again. Expected: PASS.
- [ ] **Step 4: Commit:** `Add a service for passkeys.`

---

### Task 2: Signing in

**Files:**
- Create: `app/pages/unauthenticated/login/usePasskeySignIn.ts`
- Modify: `app/pages/unauthenticated/login/components/login-form/LoginForm.tsx` and its styles
- Test: `tests/pages/usePasskeySignIn.test.tsx`, `tests/components/LoginForm.test.tsx`

**Interfaces:**
- Consumes: Task 1's login functions
- Produces: `usePasskeySignIn(onAuthenticate: (token: AuthenticationToken) => void): { isAvailable: boolean;
  isSigningIn: boolean; errors: string[]; signIn: () => Promise<void> }`

- [ ] **Step 1: Write the failing tests** with a fake `navigator.credentials.get` and fake timers:
  - On mount, with conditional mediation supported, it calls `get` with `mediation: "conditional"` and a signal. A
    chosen
    passkey calls `onAuthenticate`.
  - Without conditional mediation, only the button is offered.
  - `signIn` aborts the autofill request before calling `get` again, and two calls in a row make one request.
  - After `NotAllowedError` from the button, `errors` is empty and autofill restarts.
  - After a 401, `errors` is `["This passkey wasn't accepted. Sign in with your password instead."]`, and autofill
    restarts.
  - After 8 minutes, the request is aborted and replaced by one with a new ceremony.
  - Unmounting aborts it, and nothing calls `onAuthenticate` afterwards.
  - If `startPasskeyLogin` rejects or is `None` on mount, `isAvailable` is false and `errors` is empty.
  - `LoginForm` shows `Sign in with a passkey` only when available, and its email field has
    `autocomplete="username webauthn"`. Every existing test still passes.
- [ ] **Step 2: Run them.** `npx vitest run tests/pages/usePasskeySignIn.test.tsx tests/components/LoginForm.test.tsx`.
  Expected: FAIL.
- [ ] **Step 3: Implement.** Keep the current `AbortController` in a ref. The button is an outlined, full-width button
  below `Login`, disabled while either kind of sign-in is running.
- [ ] **Step 4: Run them again.** Expected: PASS.
- [ ] **Step 5: Commit:** `Sign in with a passkey from autofill or a button.`

---

### Task 3: Settings page

**Files:**
- Create: `app/pages/authenticated/settings/SettingsPage.tsx`, `PasskeySettings.tsx`, `useAddPasskey.ts`,
  `PasswordDialog.tsx` in the same folder, and styles
- Modify: `app/routes.ts` (`/settings`), `app/components/navigator/Navigator.tsx` (`Settings`, before `Admin`, in the
  overflow menu on mobile)
- Test: `tests/pages/SettingsPage.test.tsx`, and the existing navigator tests

**Interfaces:**
- Produces: `useAddPasskey(onAdded: (passkey: Passkey) => void): { add: () => Promise<void>; isAdding: boolean;
  needsPassword: boolean; submitPassword: (password: string) => Promise<void>; cancelPassword: () => void;
  errors: string[] }`

- [ ] **Step 1: Write the failing tests:**
  - It lists each passkey's name, when it was added, and when it was last used or `Never used`. With none, it says so
    and offers `Add a passkey`.
  - Adding uses the suggested name, and the new passkey appears in the list.
  - A 403 opens the password dialog, and submitting it adds the passkey. A 400 there shows `Incorrect password.`, keeps
    the dialog open, and stays on the page.
  - `NotAllowedError` shows nothing. `InvalidStateError` shows `This device already has a passkey for your account.`
  - Renaming updates the list. Removing asks first, with the text `You won't be able to sign in with this passkey. Your
    device may still list it until you remove it there.`, and cancelling makes no request.
  - Where passkeys are unavailable, existing ones can still be renamed and removed, and adding is replaced by `Passkeys
    can't be added from this browser or address.`
- [ ] **Step 2: Run them.** `npx vitest run tests/pages/SettingsPage.test.tsx`. Expected: FAIL.
- [ ] **Step 3: Implement**, then run `npx vitest run`. Expected: PASS.
- [ ] **Step 4: Commit:** `Add a settings page for managing passkeys.`

---

### Task 4: Prompt after login, and the reset page

**Files:**
- Create: `app/components/passkey-prompt/PasskeyPrompt.tsx`
- Modify: `app/pages/authenticated/AuthenticatedLayout.tsx` (between `Header` and `main`, once verified),
  `app/pages/unauthenticated/ResetPasswordPage.tsx`
- Test: `tests/components/PasskeyPrompt.test.tsx`, `tests/pages/ResetPasswordPage.test.tsx`

**Interfaces:**
- Consumes: `takePasswordLogin`, `arePasskeysAvailable`, `getPasskeys` (Task 1), `useAddPasskey` (Task 3)

- [ ] **Step 1: Write the failing tests.** The prompt reads `Sign in faster next time with a passkey`, with `Add a
  passkey` and `Not now`. It appears only after a password login, with passkeys available, none on the account, and not
  dismissed by this user in this browser. `Not now` stores that in a `LocalKeyValueStore` keyed by user ID. Another user
  still sees it. Adding a passkey closes it. A failed check shows nothing. The page's own content renders without
  waiting for it.

  The reset page's success text becomes `Password changed. Sign in with your new password. Your passkeys still work, and
  you can review them in Settings.`
- [ ] **Step 2: Run them.** `npx vitest run tests/components/PasskeyPrompt.test.tsx
  tests/pages/ResetPasswordPage.test.tsx`.
  Expected: FAIL.
- [ ] **Step 3: Implement**, then run `npm run ci:checks`. Expected: PASS.
- [ ] **Step 4: Commit:** `Offer to add a passkey after signing in with a password.`

---

### Task 5: End-to-end test and release

**Files:**
- Create: `e2e/passkeys.spec.ts`
- Modify: `e2e/accessibility.spec.ts` (add `/settings`), `README.md`, `CLAUDE.md` (the suite's description)

- [ ] **Step 1: Write the test.** Skip it unless `E2E_BASE_URL` is `https://staging.videos.ruchij.com`, as no other host
  matches the relying party ID. Start without the shared session. Add a virtual authenticator over CDP
  (`WebAuthn.enable`, then `WebAuthn.addVirtualAuthenticator` with `ctap2`, `internal`, `hasResidentKey`,
  `hasUserVerification` and `isUserVerified`). Then:
  1. Sign in with the password, add a passkey in `/settings`, and see it listed.
  2. Turn presence simulation off (`WebAuthn.setAutomaticPresenceSimulation`) and log out. Otherwise Chromium answers
     the
     autofill request as soon as the sign-in page opens.
  3. Turn it back on, click `Sign in with a passkey` if the page is still on `/sign-in`, and expect to be signed in
     without the password having been entered.
  4. In an `afterEach`, remove the passkey this test added, by the unique name it was given, so a failure leaves nothing
     on the shared account.
- [ ] **Step 2: Run** `npm run ci:checks`, and `npm run e2e` locally. Expected: PASS, with the passkey test skipped.
- [ ] **Step 3: Commit:** `Test signing in with a passkey on staging.`
- [ ] **Step 4: Release, with the owner's go-ahead.** Check that both APIs return the right relying party ID (Task 6 of
  the back-end plan), then merge to `main`. The passkey test runs on staging before production deploys.
- [ ] **Step 5: Ask the owner to confirm with a real device** on both sites: add a passkey, log out, sign in from
  autofill
  and from the button, and remove it from staging.
