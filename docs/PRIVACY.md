# Privacy and the GDPR

kpui-backend is built to be run in the EU under the General Data Protection Regulation
(GDPR, Regulation (EU) 2016/679). This page states the rules the code follows and what an
operator has to do. It is engineering guidance, not legal advice: the texts an operator
publishes (privacy policy, imprint, terms) must be checked by someone who knows the law.

## Who is responsible

- **A family's own server.** Processing by a person in the course of a purely personal or
  household activity is outside the GDPR (Art. 2(2)(c)). The rules below still apply, because
  the same code serves the other cases.
- **A server for others** (an association, a company, the project's hosted server B16). The
  operator is the controller (Art. 4(7)) and needs a privacy policy (Art. 13), a record of
  processing activities (Art. 30), a data processing agreement with the hoster (Art. 28), and
  a plan for reporting breaches within 72 hours (Art. 33). The deployment guide lists these.

## Rules for the code

These are checked in review (`security-reviewer`) and, where possible, by tests.

1. **Data minimisation (Art. 5(1)(c)).** A field is stored only if a feature needs it. No
   e-mail address, phone number or real name is required for an account. Devices are kept with
   the name the user gave and the day (not the time) they were last seen.
2. **Privacy by design and by default (Art. 25).** Sharing is off until the user shares; new
   spaces are private; link previews, read receipts and anything that tells others about the
   user are off by default where they exist.
3. **No third parties.** The server makes no outgoing request except to push endpoints that
   the user's own devices registered. No analytics, no crash reporting service, no CDN, no
   fonts or scripts from elsewhere. A test fails when the server opens any other connection.
4. **Logs.** No content, no payloads, no tokens, no passwords, no full IP addresses (the last
   octet of IPv4 and the last 80 bits of IPv6 are dropped if an address is logged at all).
   Logs are kept 14 days by default.
5. **Security (Art. 32).** TLS for every connection (the proxy refuses plain HTTP except for
   the ACME challenge); Argon2id for passwords; tokens stored only as hashes; rate limits;
   encryption at rest through the disk or volume (documented), and end-to-end encryption in
   phase 2 (B12) so that content is not readable on the server.
6. **Rights of the data subject.**
   - Access and portability (Art. 15, 20): `POST /api/v1/account/export` returns everything
     stored for the account in JSON and the original files (B5).
   - Rectification (Art. 16): every item can be edited from the apps.
   - Erasure (Art. 17): `DELETE /api/v1/account` deletes the account, its spaces' entities
     where it was the only member, its blobs and its sessions at once, not as tombstones.
     Backups age out within their retention (30 days by default); the privacy policy says so.
   - Every new kind of data is covered by export and erasure in the pull request that adds it.
7. **Retention.** Tombstones 180 days, remembered mutation results 30 days, expired sessions and
   invites 30 days after expiry, logs 14 days, backups 30 days. All configurable, all enforced
   by jobs, all listed in the privacy policy template.
8. **Location of data.** The deployment guide recommends hosting in the EU (or a country with
   an adequacy decision) and object storage in the same region; the hosted server (B16) runs
   at Hetzner in Germany.

## What the server can see

Until end-to-end encryption (B12): the content of notes, tasks, files and photos, and their
metadata. With it: who has an account, which devices it has, which spaces exist and who is in
them, when and how much each device syncs, and the size of items and files. The apps' privacy
pages say this in plain words.
