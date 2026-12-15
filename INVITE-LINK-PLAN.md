# Group invite LINK — plan + status (15 Dec 2026, owner: "Ok done krro and start" / "Fully working bnana")

## Link shape
`https://gen-lang-client-0318050933.firebaseapp.com/join/CODE`
Firebase Hosting on the EXISTING project (domain already an autoVerify
App Link host in the manifest for verify-email). No new account, no
GitHub Pages (would expose DarkVeero), no cost (static page, Spark plan).

## Paths
1. **App installed, tap link** — Android App Link opens app ->
   MainActivity extracts code -> PendingInviteStore (survives sign-in /
   setup / process death) -> at Home, existing `onJoinGroupByCode`
   (exact manual-join logic: max 5 groups, cloud lookup, already-member
   restore) -> group detail opens. Signed-out tap also works: code
   waits until sign-in + setup finish. Sign-in/sign-up untouched.
2. **App installed, App Link not yet verified** — link opens landing
   page, which auto-fires `intent://join/CODE#Intent;scheme=onecrore;
   package=...` -> app opens -> same join. "Open in app & join" button
   is the manual retry.
3. **App not installed** — landing page: big code, Download button
   copies the invite link to clipboard BEFORE starting the Drive
   download. After install, first open at Home: clipboard holds exactly
   an invite link/bare code -> "Join group?" confirmation dialog ->
   Join. Dismissed/joined codes never prompt again. Random clipboard
   text never matches. (Play Install Referrer can replace clipboard
   once on Play Store; clipboard path stays as fallback.)
4. **Share** — WhatsApp invite message now: group name, `Join: <link>`,
   `Invite Code: CODE` (code fallback visible). Pasting the whole
   message or the link into manual join also extracts the code.

## Before public deploy (owner approval required)
- Deploy = `firebase deploy --only hosting` on project
  gen-lang-client-0318050933. URL becomes
  https://gen-lang-client-0318050933.firebaseapp.com/join/CODE
  (checked 15 Dec: currently 404 "Site Not Found" — nothing live yet).
- FIRST fill `public/.well-known/assetlinks.json`
  sha256_cert_fingerprints with the CURRENT release signing cert
  (extract from the next CI-built APK; local Nov APKs have 6 different
  historical keys, none confirmed current — none guessed). Without it
  path 2 still works; with it path 1 is one-tap with no browser flash.
  It also fixes verify-email App Link verification.
- APK build/send + version.json bump only on owner go (code 146 sent,
  version.json stays 139; Durood commits untouched).

## Verification done here
- InviteLinkTest written (parse/build/clipboard/share/reject auth links);
  old code-only assertions updated to link+code.
- Parse logic mirror-tested in Python: 6/6 cases pass.
- Landing page served locally: join.html + assetlinks.json 200;
  intent URL built and checked in Node.
- Gradle/Robolectric CANNOT run in this cell (Java TCP blocked) —
  Kotlin compile + on-phone join are NOT proven here. Only owner's
  phone proves done.
