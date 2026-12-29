# Releasing the server

For the maintainer. A release is an image at `ghcr.io/est2374/kpui-backend` for amd64 and arm64, signed,
and a GitHub Release with its notes; `.github/workflows/release.yml` makes both from a tag.

1. **The version.** Semantic versioning for whoever runs a server: a major version when they have to
   do something themselves (a setting that goes, for example), a minor one for new features, a patch
   for fixes alone. It is not the contract's version; the notes name both. Before 1.0.0, a minor
   version may ask for work too.
2. **The changelog.** On a branch, rename "Unreleased" in `CHANGELOG.md` to `## 1.2.0 (2027-01-15)`, put
   an empty "Unreleased" above it, and merge. `scripts/release-notes.sh 1.2.0` shows what the release
   will say.
3. **A rehearsal** (optional): Actions, "Release", "Run workflow", with the version. It builds the
   image and runs the smoke test on both processors, and publishes nothing.
4. **The tag**, on main:

   ```sh
   git switch main && git pull
   git tag -a server-v1.2.0 -m "kpui-backend 1.2.0"
   git push origin server-v1.2.0
   ```

`1.2.0-rc.1` is a release candidate: it gets its own name only, and neither `latest` nor `1.2`.

**Once, after the first release:** look at the package's settings on GitHub. While it is private, nobody
can fetch the image; make it public there.

**An app needs a new server?** The server's release comes first, then the app's (kpui's R9).

Anyone can check that an image came from this workflow, with [cosign](https://docs.sigstore.dev):

```sh
cosign verify ghcr.io/est2374/kpui-backend:1.2.0 \
  --certificate-oidc-issuer https://token.actions.githubusercontent.com \
  --certificate-identity https://github.com/EST2374/kpui-backend/.github/workflows/release.yml@refs/tags/server-v1.2.0
```
