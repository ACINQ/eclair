# Eclair v0.14.8

This is a patch release that contains security hardening fixes.
We highly recommend upgrading, as some of these issues can be exploited by malicious nodes.

Many thanks to @erickcestari and @tcp-raw for their responsible disclosures.

## Major changes

### Update minimal version of Bitcoin Core

With this release, eclair requires using Bitcoin Core 32.x.
Newer versions of Bitcoin Core may be used, but have not been extensively tested.

## Verifying signatures

You will need `gpg` and our release signing key E04E48E72C205463. Note that you can get it:

- from our website: https://acinq.co/pgp/drouinf2.asc
- from github user @sstone, a committer on eclair: https://api.github.com/users/sstone/gpg_keys

To import our signing key:

```sh
$ gpg --import drouinf2.asc
```

To verify the release file checksums and signatures:

```sh
$ gpg -d SHA256SUMS.asc > SHA256SUMS.stripped
$ sha256sum -c SHA256SUMS.stripped
```

## Building

Eclair builds are deterministic. To reproduce our builds, please use the following environment (*):

- Ubuntu 26.04.1
- Adoptium OpenJDK 21.0.12.1

Then use the following command to generate the eclair-node packages:

```sh
./mvnw clean install -DskipTests
```

That should generate `eclair-node/target/eclair-node-<version>-XXXXXXX-bin.zip` with sha256 checksums that match the one we provide and sign in `SHA256SUMS.asc`

(*) You may be able to build the exact same artefacts with other operating systems or versions of JDK 21, we have not tried everything.

## Upgrading

This release is fully compatible with previous eclair versions. You don't need to close your channels, just stop eclair, upgrade and restart.

## Changelog

- [3984025](https://github.com/ACINQ/eclair/commit/398402540d4a6c914c61ed85a6fb269420bd2ec4) Back to dev (#3446)
- [18ed06e](https://github.com/ACINQ/eclair/commit/18ed06eb7884542f2056fdebd284dfc8953cc8d0) Upgrade to Bitcoin Core 32 (#3425)
- [18046d8](https://github.com/ACINQ/eclair/commit/18046d8e5260db60d672bd0ecce24d6177ed1b89) Fix post-restart cleaner crash on replayed fulfill (#3447)
- [148c6db](https://github.com/ACINQ/eclair/commit/148c6db5efe6d7f3c16bbafcf9a1dd471c553b82) Fix attribution decryption on long routes (#3448)
- [74b7d75](https://github.com/ACINQ/eclair/commit/74b7d7507615c04bf58aab18fd98b98d7a4b52e1) Eclair v0.14.8 release
