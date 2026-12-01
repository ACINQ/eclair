# Eclair v0.14.7

This is a patch release that contains security hardening fixes.
We highly recommend upgrading, as some of these issues can be exploited by malicious nodes.

Many thanks to @erickcestari and @TheBlueMatt for their responsible disclosures.

### Miscellaneous improvements and bug fixes

- add missing JSON serializer in the websocket API (https://github.com/ACINQ/eclair/pull/3434)
- handle duplicate payment hashes in BOLT11 invoice creation (https://github.com/ACINQ/eclair/pull/3428)
- fix handling of `channel_update` for private channels (https://github.com/ACINQ/eclair/pull/3433)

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

- [c96c3d4](https://github.com/ACINQ/eclair/commit/c96c3d4483d5627fd1680fef4df7ac163b3b2046) Back to dev (#3424)
- [18a350d](https://github.com/ACINQ/eclair/commit/18a350db0aabb5965b012b9ee07f9617f5d2d8d1) Add JSON serializer for FiniteDuration (#3434)
- [a6c4e4c](https://github.com/ACINQ/eclair/commit/a6c4e4c459ee81c38d2a00eb5d8c4fbcd2f8ca54) Handle invoice creation errors in payment handler (#3428)
- [986e2b2](https://github.com/ACINQ/eclair/commit/986e2b2b0a392f18b2a5d4f1063d6077f11ee7d1) Map private channel real scid (#3433)
- [6d021ee](https://github.com/ACINQ/eclair/commit/6d021eee0cb1c843b262900045f07b413ca230ff) Use bitcoin-kmp 0.50 (#3435)
- [5367461](https://github.com/ACINQ/eclair/commit/53674614b1a16252ac87614b5ae344f11ad81a6b) Don't throw on unparseable signatures (#3437)
- [13f117d](https://github.com/ACINQ/eclair/commit/13f117d7c4daf7b595372e3b11d316c3ba97d356) Disconnect on `splice_init` when not quiescent (#3438)
- [49760bc](https://github.com/ACINQ/eclair/commit/49760bc42026bb222e9f3bbd21fda3af939b3b83) Fix reputation overflow on large outgoing expiry (#3440)
- [53cc151](https://github.com/ACINQ/eclair/commit/53cc151de24c34a19b2c5c9de72d9dcbb15d62ea) Reject negative fees in blinded paths we relay (#3441)
- [911c36f](https://github.com/ACINQ/eclair/commit/911c36fd165663b344bd08e22de793e7c9107989) Allow encoding failure messages larger than 256 bytes (#3442)
- [649204e](https://github.com/ACINQ/eclair/commit/649204e764f94fda69ee6c2c3305a6cc74dc4004) Only keep the last early announcement_signatures (#3443)
- [dc04a49](https://github.com/ACINQ/eclair/commit/dc04a49375b7d3a29cb409e3b1fc94b8420d622b) Keep HTLC data of the parent funding on splice (#3444)
